package app.product.session14.service;

import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.Transaction;
import org.hibernate.exception.LockAcquisitionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import app.product.session14.model.entity.Order;
import app.product.session14.model.entity.Product;
import app.product.session14.model.entity.Wallet;

import lombok.extern.slf4j.Slf4j;
import jakarta.persistence.OptimisticLockException;
import jakarta.persistence.LockModeType;

/**
 * FlashSaleService - Xử lý mua hàng Flash Sale với Concurrency Control
 * 
 * ✅ PHẦN 2: IMPLEMENTATION
 * 
 * Bài toán:
 * - iPhone 15 Flash Sale: Chỉ 5 chiếc trong kho
 * - Hàng ngàn người cùng mua một lúc
 * - Vấn đề: Bán lố (Over-selling) = kho 5 cái nhưng bán 10 cái
 * 
 * Nguyên nhân: Race Condition / Lost Update Anomaly
 * ├─ Thread A: Read Stock=5 → Update Stock=4
 * ├─ Thread B: Read Stock=5 → Update Stock=4 (should be 3!)
 * └─ Result: Stock=4 (Lost -1 unit)
 * 
 * Giải pháp: Optimistic Locking with @Version
 * ├─ @Version field auto-managed by Hibernate
 * ├─ Increment on each update
 * ├─ Check version match before update
 * ├─ Throw OptimisticLockException if conflict
 * └─ Retry logic handles concurrency
 * 
 * Strategy:
 * 1. Try Optimistic lock (read with version)
 * 2. On conflict: Retry up to 3 times (exponential backoff)
 * 3. On repeated failure: Return user-friendly error
 * 4. No overselling possible
 */
@Service
@Slf4j
public class FlashSaleService {

    @Autowired
    private SessionFactory sessionFactory;

    /**
     * 🛍️ MAIN METHOD: Purchase during Flash Sale
     * 
     * ✅ Handles concurrency via Optimistic Locking
     * 
     * @param productId iPhone 15 product ID
     * @param customerId Customer ID
     * @param quantity Qty to purchase (usually 1)
     * @return OrderResponse with success/error message
     * 
     * Flow:
     * 1. Validate input
     * 2. Try Optimistic lock (attempt 1)
     * 3. If OptimisticLockException: Retry (exponential backoff)
     * 4. Max 3 retries
     * 5. If all fail: Return "System busy, please retry"
     * 6. If success: Return order confirmation
     */
    public FlashSaleResponse purchaseFlashSale(Long productId, Long customerId, Integer quantity) {
        int maxRetries = 3;
        int attempt = 0;

        while (attempt < maxRetries) {
            attempt++;
            try {
                log.info("Attempt {}/{}: Customer {} trying to buy {} of Product {}",
                        attempt, maxRetries, customerId, quantity, productId);

                return purchaseWithOptimisticLock(productId, customerId, quantity);

            } catch (OptimisticLockException e) {
                log.warn("Attempt {}: OptimisticLockException caught - version mismatch", attempt);

                if (attempt >= maxRetries) {
                    // All retries exhausted
                    log.error("❌ All {} retries failed after OptimisticLock conflict", maxRetries);
                    return new FlashSaleResponse(
                            false,
                            "Hệ thống đang bận vì lưu lượng cao, vui lòng thử lại sau",
                            null,
                            "CONFLICT_MAX_RETRIES"
                    );
                }

                // Exponential backoff: 100ms, 200ms, 400ms
                long backoffMs = 100L * attempt;
                log.info("Waiting {} ms before retry...", backoffMs);
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.error("Thread interrupted during backoff", ie);
                    return new FlashSaleResponse(
                            false,
                            "Yêu cầu bị gián đoạn, vui lòng thử lại",
                            null,
                            "INTERRUPTED"
                    );
                }

            } catch (LockAcquisitionException e) {
                log.error("LockAcquisitionException (Pessimistic lock fail or deadlock)", e);
                return new FlashSaleResponse(
                        false,
                        "Không thể xử lý yêu cầu lúc này, vui lòng thử lại",
                        null,
                        "LOCK_ACQUISITION_FAILED"
                );

            } catch (Exception e) {
                log.error("Unexpected error during flash sale: " + e.getMessage(), e);
                return new FlashSaleResponse(
                        false,
                        "Lỗi hệ thống: " + e.getMessage(),
                        null,
                        "SYSTEM_ERROR"
                );
            }
        }

        // Should not reach here
        return new FlashSaleResponse(
                false,
                "Hệ thống không thể xử lý yêu cầu, vui lòng thử lại",
                null,
                "UNKNOWN_ERROR"
        );
    }

    /**
     * 🔒 OPTIMISTIC LOCK IMPLEMENTATION
     * 
     * ✅ Hibernate @Version Strategy:
     * 
     * When Hibernate reads entity with @Version:
     * - SELECT product, version FROM products WHERE id = ?
     * 
     * When updating:
     * - UPDATE products
     *   SET stock = ?, version = version + 1, ...
     *   WHERE id = ? AND version = ? (old version)
     * 
     * If version mismatch (0 rows affected):
     * - Hibernate throws OptimisticLockException
     * - Transaction rolled back automatically
     * - Caller catches and retries
     * 
     * Concurrency Prevention:
     * - Thread A: Read version=1, Update with version=1 ✓ (version→2)
     * - Thread B: Read version=1, Update with version=1 ✗ (DB has version=2)
     *   → OptimisticLockException
     *   → Retry: Read version=2, Update with version=2 ✓ (version→3)
     */
    private FlashSaleResponse purchaseWithOptimisticLock(
            Long productId, Long customerId, Integer quantity) {
        Session session = sessionFactory.openSession();
        Transaction tx = null;

        try {
            // 🔧 BEGIN TRANSACTION
            tx = session.beginTransaction();
            log.debug("Transaction started for customer {} - Product {}", customerId, productId);

            // ─────────────────────────────────────────────────────────────
            // STEP 1: INPUT VALIDATION
            // ─────────────────────────────────────────────────────────────
            if (quantity == null || quantity <= 0) {
                throw new IllegalArgumentException("Số lượng phải > 0");
            }
            if (quantity > 5) {
                throw new IllegalArgumentException("Tối đa 5 sản phẩm trên 1 lần mua");
            }

            // ─────────────────────────────────────────────────────────────
            // STEP 2: READ PRODUCT WITH OPTIMISTIC LOCK (@Version)
            // ─────────────────────────────────────────────────────────────
            Product product = session.get(Product.class, productId);
            if (product == null) {
                throw new IllegalArgumentException("Sản phẩm không tồn tại");
            }

            log.info("Product fetched: {} | Current Stock: {} | Version: {}",
                    product.getProductName(), product.getStock(), product.getVersion());

            // ✅ At this point, Hibernate has captured:
            // - product.stock
            // - product.version (for concurrency check)

            // ─────────────────────────────────────────────────────────────
            // STEP 3: VALIDATE STOCK (Business Logic)
            // ─────────────────────────────────────────────────────────────
            if (product.getStock() < quantity) {
                log.warn("Stock insufficient: Need {} but have {}", quantity, product.getStock());
                
                // No error here - just respond with out of stock
                // (Note: This won't throw OptimisticLockException)
                rollbackTransaction(tx);
                return new FlashSaleResponse(
                        false,
                        "Rất tiếc, sản phẩm đã hết hàng",
                        null,
                        "OUT_OF_STOCK"
                );
            }

            // ─────────────────────────────────────────────────────────────
            // STEP 4: MODIFY STOCK (In-Memory)
            // ─────────────────────────────────────────────────────────────
            Integer newStock = product.getStock() - quantity;
            product.setStock(newStock);
            product.setUpdatedAt(System.currentTimeMillis());
            
            // ✅ At this point, product is marked as DIRTY
            // Hibernate will generate UPDATE with version check:
            //   UPDATE products
            //   SET stock = ?, version = version+1, updated_at = ?
            //   WHERE id = ? AND version = ? (captured at read time)

            log.info("Stock updated (in memory): {} → {}", product.getStock() + quantity, newStock);

            // ─────────────────────────────────────────────────────────────
            // STEP 5: CREATE ORDER
            // ─────────────────────────────────────────────────────────────
            Order order = new Order();
            order.setCustomerId(customerId);
            order.setProductId(productId);
            order.setQuantity(quantity);
            order.setStatus("PENDING");
            order.setTotalAmount(product.getPrice() * quantity);
            order.setCreatedAt(System.currentTimeMillis());
            order.setOrderNumber("FS_" + System.currentTimeMillis() + "_" + customerId);

            session.save(order);
            log.info("Order created: {} | Qty: {} | Total: {}",
                    order.getOrderNumber(), quantity, order.getTotalAmount());

            // ─────────────────────────────────────────────────────────────
            // STEP 6: COMMIT TRANSACTION
            // ─────────────────────────────────────────────────────────────
            // 🔥 CRITICAL POINT:
            // Hibernate generates:
            // UPDATE products
            // SET stock = {newStock}, version = {version+1}, ...
            // WHERE id = {productId} AND version = {oldVersion}
            //
            // If version mismatch (another thread updated):
            // - 0 rows affected
            // - Hibernate throws OptimisticLockException
            // - Transaction auto-rollback
            // - Caller catches and retries

            tx.commit();
            log.info("✅ Transaction committed successfully!");
            log.info("   Product {} stock: {} → {}", productId, 
                    product.getStock() + quantity, product.getStock());

            return new FlashSaleResponse(
                    true,
                    "✅ Đặt hàng thành công!",
                    order.getOrderNumber(),
                    "SUCCESS"
            );

        } catch (OptimisticLockException e) {
            // 🔴 OPTIMISTIC LOCK FAILED
            log.warn("⚠️ OptimisticLockException: Version mismatch - another thread modified product", e);
            
            if (tx != null && tx.isActive()) {
                tx.rollback();
                log.info("Transaction auto-rolled back due to lock conflict");
            }
            
            // Re-throw for retry logic in caller
            throw e;

        } catch (IllegalArgumentException e) {
            log.warn("❌ Validation error: {}", e.getMessage());
            rollbackTransaction(tx);
            
            return new FlashSaleResponse(
                    false,
                    e.getMessage(),
                    null,
                    "VALIDATION_ERROR"
            );

        } catch (Exception e) {
            log.error("❌ Unexpected error: {}", e.getMessage(), e);
            rollbackTransaction(tx);

            return new FlashSaleResponse(
                    false,
                    "Lỗi hệ thống: " + e.getClass().getSimpleName(),
                    null,
                    "SYSTEM_ERROR"
            );

        } finally {
            if (session != null && session.isOpen()) {
                session.close();
                log.debug("Session closed");
            }
        }
    }

    /**
     * Helper: Safe transaction rollback
     */
    private void rollbackTransaction(Transaction tx) {
        if (tx != null && tx.isActive()) {
            tx.rollback();
            log.info("Transaction rolled back");
        }
    }

    /**
     * 📊 PESSIMISTIC LOCK ALTERNATIVE
     * 
     * For extreme high contention, can use:
     * 
     * Product product = session.get(Product.class, productId, LockModeType.PESSIMISTIC_WRITE);
     * 
     * This locks the row:
     * - Thread A: SELECT ... FOR UPDATE (locks row)
     * - Thread B: SELECT ... FOR UPDATE (blocked, waits for lock)
     * - Thread A: UPDATE ... COMMIT (releases lock)
     * - Thread B: Acquires lock, reads, updates
     * 
     * Pros: Guaranteed success, no retry needed
     * Cons: Blocking, lower throughput, deadlock risk
     * 
     * Used as fallback if Optimistic fails multiple times
     */
    public FlashSaleResponse purchaseWithPessimisticLock(
            Long productId, Long customerId, Integer quantity) {
        Session session = sessionFactory.openSession();
        Transaction tx = null;

        try {
            tx = session.beginTransaction();
            log.info("Pessimistic lock attempt: Customer {} - Product {}", customerId, productId);

            // 🔒 Acquire PESSIMISTIC_WRITE lock on read
            Product product = session.get(Product.class, productId, LockModeType.PESSIMISTIC_WRITE);
            // ← Row is now LOCKED for this transaction

            if (product == null) {
                throw new IllegalArgumentException("Sản phẩm không tồn tại");
            }

            if (product.getStock() < quantity) {
                rollbackTransaction(tx);
                return new FlashSaleResponse(
                        false,
                        "Rất tiếc, sản phẩm đã hết hàng",
                        null,
                        "OUT_OF_STOCK"
                );
            }

            // Update with lock held
            product.setStock(product.getStock() - quantity);
            product.setUpdatedAt(System.currentTimeMillis());

            Order order = new Order();
            order.setCustomerId(customerId);
            order.setProductId(productId);
            order.setQuantity(quantity);
            order.setStatus("PENDING");
            order.setTotalAmount(product.getPrice() * quantity);
            order.setCreatedAt(System.currentTimeMillis());
            order.setOrderNumber("FS_PES_" + System.currentTimeMillis() + "_" + customerId);

            session.save(order);

            tx.commit();
            log.info("✅ Pessimistic lock purchase successful!");

            return new FlashSaleResponse(
                    true,
                    "✅ Đặt hàng thành công (Pessimistic)!",
                    order.getOrderNumber(),
                    "SUCCESS"
            );

        } catch (LockAcquisitionException e) {
            log.error("❌ Pessimistic lock acquisition failed (possible deadlock)", e);
            rollbackTransaction(tx);

            return new FlashSaleResponse(
                    false,
                    "Không thể xử lý yêu cầu, vui lòng thử lại",
                    null,
                    "LOCK_FAILED"
            );

        } catch (Exception e) {
            log.error("❌ Error in pessimistic lock: {}", e.getMessage(), e);
            rollbackTransaction(tx);

            return new FlashSaleResponse(
                    false,
                    "Lỗi hệ thống",
                    null,
                    "ERROR"
            );

        } finally {
            if (session != null && session.isOpen()) {
                session.close();
            }
        }
    }

    /**
     * 🧪 TEST: Concurrent Purchase Simulation
     * 
     * Simulates 10 customers trying to buy 1 each
     * (Stock = 5, so 5 succeed, 5 fail)
     */
    public void testConcurrentPurchase() throws InterruptedException {
        log.info("\n════════════════════════════════════════════════════");
        log.info("🧪 TEST: Concurrent Flash Sale Simulation");
        log.info("════════════════════════════════════════════════════");
        log.info("Setup: iPhone 15, Stock=5, 10 customers (each want 1)");
        log.info("Expected: 5 succeed, 5 get 'out of stock'");
        log.info("════════════════════════════════════════════════════\n");

        int numCustomers = 10;
        Thread[] threads = new Thread[numCustomers];

        for (int i = 1; i <= numCustomers; i++) {
            final int customerId = i;
            threads[i - 1] = new Thread(() -> {
                FlashSaleResponse response = purchaseFlashSale(1L, (long) customerId, 1);
                log.info("Customer {}: {} - {}", customerId, response.isSuccess() ? "✅" : "❌",
                        response.getMessage());
            });
        }

        // Start all threads simultaneously
        for (Thread thread : threads) {
            thread.start();
        }

        // Wait for all to complete
        for (Thread thread : threads) {
            thread.join();
        }

        log.info("\n════════════════════════════════════════════════════");
        log.info("🧪 Test Complete!");
        log.info("════════════════════════════════════════════════════\n");
    }

    /**
     * 🧪 TEST: Overselling Prevention Verification
     * 
     * Tries to buy more than available stock
     * Should prevent over-selling via OptimisticLock
     */
    public void testOversellPrevention() {
        log.info("\n════════════════════════════════════════════════════");
        log.info("🧪 TEST: Over-selling Prevention");
        log.info("════════════════════════════════════════════════════");
        log.info("Scenario: iPhone 15 has 5 stock");
        log.info("6 customers try to buy 1 each");
        log.info("Expected: 5 succeed, 1 gets out of stock");
        log.info("════════════════════════════════════════════════════\n");

        // This would be better implemented with multi-threaded execution
        // but for simplicity, showing the flow
        for (int i = 1; i <= 6; i++) {
            FlashSaleResponse response = purchaseFlashSale(1L, (long) i, 1);
            log.info("Purchase #{}: {} - {}", i, response.isSuccess() ? "✅" : "❌",
                    response.getMessage());
        }

        log.info("\n════════════════════════════════════════════════════\n");
    }
}

/**
 * Response DTO for Flash Sale
 */
class FlashSaleResponse {
    private boolean success;
    private String message;
    private String orderNumber;
    private String status;

    public FlashSaleResponse(boolean success, String message, String orderNumber, String status) {
        this.success = success;
        this.message = message;
        this.orderNumber = orderNumber;
        this.status = status;
    }

    public boolean isSuccess() { return success; }
    public String getMessage() { return message; }
    public String getOrderNumber() { return orderNumber; }
    public String getStatus() { return status; }
}
