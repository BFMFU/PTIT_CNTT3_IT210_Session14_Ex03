package app.product.session14.service;

import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.Transaction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import app.product.session14.model.entity.Order;
import app.product.session14.model.entity.Product;

import lombok.extern.slf4j.Slf4j;

/**
 * OrderService - Xử lý hủy đơn hàng với Transaction Management
 * 
 * ✅ PHẦN 2: CODE CORRECTED VERSION
 * 
 * Yêu cầu Business:
 * 1. Cập nhật trạng thái đơn hàng thành "CANCELLED"
 * 2. Hoàn trả số lượng sản phẩm vào kho (Stock)
 * 3. Đảm bảo atomicity: Cả 2 thay đổi hoặc không thay đổi gì
 * 4. Xử lý error: Nếu mã đơn hàng không tồn tại → báo lỗi, không làm gì
 * 
 * Vấn đề Cũ (Auto-commit):
 * - Order UPDATE thực thi & commit NGAY
 * - Nếu Product không tồn tại → Exception
 * - Không rollback → Order vẫn CANCELLED
 * - Stock không hoàn → INCONSISTENT DATA
 * 
 * Giải Pháp (Explicit Transaction):
 * - beginTransaction() → Tắt AutoCommit
 * - Cả 2 operations buffer lại
 * - commit() → Cả 2 thực thi cùng lúc (atomic)
 * - rollback() → Cả 2 hoàn tác nếu lỗi
 */
@Service
@Slf4j
public class OrderService {

    @Autowired
    private SessionFactory sessionFactory;

    /**
     * ❌ CÁCH SAI - Hiện tượng giả
     * 
     * Vấn đề:
     * - Không gọi beginTransaction()
     * - Order update tự động commit
     * - Nếu Product null → Exception
     * - Stock không được hoàn
     * - Data inconsistent
     */
    public void cancelOrderWrong(Long orderId) {
        Session session = sessionFactory.openSession();
        // ❌ Thiếu: tx = session.beginTransaction();

        try {
            Order order = session.get(Order.class, orderId);
            if (order == null) {
                throw new Exception("Đơn hàng không tồn tại!");
            }

            // Bước 1: Hủy đơn hàng
            order.setStatus("CANCELLED");
            session.update(order);
            // ⚠️ SQL UPDATE thực thi NGAY & AUTO-COMMIT
            // Database: Order.status = 'CANCELLED' (VĨNH VIỄN)

            // Bước 2: Hoàn kho (Giả sử đơn hàng có 1 sản phẩm chính)
            Product product = session.get(Product.class, order.getProductId());
            // ❌ Nếu product == null → Exception bên dưới
            // ❌ Order vẫn CANCELLED ở database
            // ❌ Stock không được hoàn

            product.setStock(product.getStock() + order.getQuantity());
            session.update(product);

        } catch (Exception e) {
            // ❌ Thiếu: if (tx != null) tx.rollback();
            log.error("Lỗi hủy đơn hàng: " + e.getMessage(), e);
            System.out.println("Lỗi: " + e.getMessage());

        } finally {
            session.close();
            // ❌ Muộn rồi - Order đã commit
        }
    }

    /**
     * ✅ CÁCH ĐÚNG - Corrected Version
     * 
     * Đặc điểm:
     * - Sử dụng beginTransaction() → Explicit transaction scope
     * - Cả 2 operations được buffer
     * - commit() → Atomic execution
     * - rollback() → Complete undo
     * - Data luôn CONSISTENT
     */
    public void cancelOrder(Long orderId) {
        Session session = sessionFactory.openSession();
        Transaction tx = null;

        try {
            // 🔧 BƯỚC 1: Bắt đầu Transaction
            // - Tắt AutoCommit
            // - Mở atomic operation scope
            tx = session.beginTransaction();
            log.info("Transaction bắt đầu - Hủy Order ID: {}", orderId);

            // ─────────────────────────────────────────────────────────────
            // KIỂM TRA: Đơn hàng có tồn tại không?
            // ─────────────────────────────────────────────────────────────
            Order order = session.get(Order.class, orderId);
            if (order == null) {
                throw new RuntimeException("Đơn hàng không tồn tại! Order ID: " + orderId);
            }

            // ─────────────────────────────────────────────────────────────
            // KIỂM TRA: Đơn hàng đã bị hủy trước đó chưa?
            // ─────────────────────────────────────────────────────────────
            if ("CANCELLED".equals(order.getStatus())) {
                throw new RuntimeException("Đơn hàng đã bị hủy trước đó rồi! Order ID: " + orderId);
            }

            // ─────────────────────────────────────────────────────────────
            // OPERATION 1: Cập nhật trạng thái đơn hàng thành "CANCELLED"
            // ─────────────────────────────────────────────────────────────
            order.setStatus("CANCELLED");
            order.setUpdatedAt(System.currentTimeMillis());
            session.update(order);
            log.info("Order {} được đánh dấu CANCELLED (chưa commit)", orderId);

            // ─────────────────────────────────────────────────────────────
            // KIỂM TRA: Sản phẩm có tồn tại không?
            // ─────────────────────────────────────────────────────────────
            if (order.getProductId() == null) {
                throw new RuntimeException("Product ID không hợp lệ! Order ID: " + orderId);
            }

            Product product = session.get(Product.class, order.getProductId());
            if (product == null) {
                throw new RuntimeException(
                        "Sản phẩm không tồn tại! Product ID: " + order.getProductId());
            }

            // ─────────────────────────────────────────────────────────────
            // KIỂM TRA: Số lượng có hợp lệ không?
            // ─────────────────────────────────────────────────────────────
            if (order.getQuantity() == null || order.getQuantity() <= 0) {
                throw new RuntimeException("Số lượng sản phẩm không hợp lệ! Order ID: " + orderId);
            }

            // ─────────────────────────────────────────────────────────────
            // OPERATION 2: Hoàn trả số lượng sản phẩm vào kho
            // ─────────────────────────────────────────────────────────────
            Integer currentStock = product.getStock();
            Integer quantityToReturn = order.getQuantity();
            Integer newStock = currentStock + quantityToReturn;

            product.setStock(newStock);
            product.setUpdatedAt(System.currentTimeMillis());
            session.update(product);
            log.info("Product {} stock được cập nhật: {} → {} (chưa commit)",
                    order.getProductId(), currentStock, newStock);

            // ─────────────────────────────────────────────────────────────
            // 🔧 BƯỚC 2: COMMIT - Xác nhận tất cả thay đổi
            // ─────────────────────────────────────────────────────────────
            tx.commit();
            log.info("✅ Transaction commit thành công!");
            log.info("   • Order {} → Status = CANCELLED", orderId);
            log.info("   • Product {} → Stock = {} (hoàn trả {} cái)", 
                    order.getProductId(), newStock, quantityToReturn);

        } catch (Exception e) {
            // 🔧 BƯỚC 3: ROLLBACK - Hoàn tác tất cả khi lỗi
            // - Nếu bất cứ lỗi nào xảy ra
            // - Tất cả changes được hoàn tác
            // - Order vẫn status cũ (không CANCELLED)
            // - Product stock không thay đổi
            if (tx != null && tx.isActive()) {
                tx.rollback();
                log.warn("⚠️ Transaction rollback! Tất cả changes được hoàn tác.");
            }

            log.error("❌ Hủy đơn hàng thất bại: {}", e.getMessage());
            throw new RuntimeException("Hủy đơn hàng thất bại: " + e.getMessage(), e);

        } finally {
            // 🔧 BƯỚC 4: ĐÓNG SESSION
            // - Giải phóng resources
            // - Tất cả changes đã được xử lý (commit hoặc rollback)
            if (session != null && session.isOpen()) {
                session.close();
                log.debug("Session closed");
            }
        }
    }

    /**
     * 📋 TRANSACTION LIFECYCLE TÓMLƯU
     * 
     * ┌─────────────────────────────────────┐
     * │ beginTransaction()                  │ ← Mở transaction scope
     * │ (AutoCommit = FALSE)                │   Tắt auto-commit
     * ├─────────────────────────────────────┤
     * │ Operation 1: Update Order status    │
     * │ Operation 2: Update Product stock   │
     * │ (Chỉ trong Session buffer - chưa DB)│
     * ├─────────────────────────────────────┤
     * │ ✅ commit()  → Ghi cả 2 vào DB      │ ← Atomic: All-or-Nothing
     * │ ❌ rollback()→ Hủy cả 2, DB unchanged│
     * ├─────────────────────────────────────┤
     * │ session.close()                     │ ← Giải phóng resources
     * └─────────────────────────────────────┘
     * 
     * 🎯 ATOMICITY GUARANTEE:
     * - Hoặc: Order CANCELLED + Stock returned (commit)
     * - Hoặc: Order vẫn PENDING + Stock unchanged (rollback)
     * - KHÔNG bao giờ: Order CANCELLED + Stock NOT returned (inconsistent)
     */

    /**
     * 🧪 TEST: Hủy đơn hàng thành công
     * 
     * Expected Result:
     * - Order status = CANCELLED
     * - Product stock += order quantity
     * - No exception
     */
    public void testSuccessfulCancellation() {
        // Giả sử Order id=1 (status=PENDING, qty=2, productId=1)
        // Giả sử Product id=1 (stock=50)
        try {
            cancelOrder(1L);
            log.info("✅ Test passed: Order cancelled successfully");
            log.info("   Expected: Order.status=CANCELLED, Product.stock=52");
        } catch (Exception e) {
            log.error("❌ Test failed: " + e.getMessage());
        }
    }

    /**
     * 🧪 TEST: Hủy đơn hàng - Product không tồn tại (Rollback Scenario)
     * 
     * Expected Result:
     * - Order status vẫn = PENDING (không CANCELLED)
     * - Product stock không thay đổi
     * - Exception thrown and caught
     */
    public void testCancellationWithMissingProduct() {
        // Giả sử Order id=2 (status=PENDING, qty=3, productId=999 - NOT EXIST)
        try {
            cancelOrder(2L);
            log.error("❌ Test failed: Exception should be thrown");
        } catch (RuntimeException e) {
            log.info("✅ Test passed: Rollback triggered");
            log.info("   Exception caught: {}", e.getMessage());
            log.info("   Expected: Order.status=PENDING, Product.stock unchanged");
        }
    }

    /**
     * 🧪 TEST: Hủy đơn hàng - Order không tồn tại
     * 
     * Expected Result:
     * - Exception: "Đơn hàng không tồn tại"
     * - No database changes
     */
    public void testCancellationWithInvalidOrder() {
        // Giả sử Order id=999 - NOT EXIST
        try {
            cancelOrder(999L);
            log.error("❌ Test failed: Exception should be thrown");
        } catch (RuntimeException e) {
            log.info("✅ Test passed: Exception caught for invalid order");
            log.info("   Message: {}", e.getMessage());
        }
    }

    /**
     * 🧪 TEST: Hủy đơn hàng đã bị hủy trước đó
     * 
     * Expected Result:
     * - Exception: "Đơn hàng đã bị hủy trước đó"
     * - No database changes
     */
    public void testCancellationOfAlreadyCancelledOrder() {
        // Giả sử Order id=3 đã CANCELLED
        try {
            cancelOrder(3L);
            log.error("❌ Test failed: Exception should be thrown");
        } catch (RuntimeException e) {
            log.info("✅ Test passed: Cannot cancel already cancelled order");
            log.info("   Message: {}", e.getMessage());
        }
    }

    /**
     * 📊 COMPARISON: ❌ SAI vs ✅ ĐÚNG
     * 
     * ┌──────────────────┬──────────────────────────┬──────────────────────────┐
     * │ Scenario         │ ❌ SAI (Auto-commit)     │ ✅ ĐÚNG (Transaction)     │
     * ├──────────────────┼──────────────────────────┼──────────────────────────┤
     * │ Order CANCELLED  │ ✓ Updated                │ ✓ Updated                │
     * │ Product found    │ ✓ Stock returned         │ ✓ Stock returned         │
     * │ Result           │ ✅ CONSISTENT            │ ✅ CONSISTENT            │
     * ├──────────────────┼──────────────────────────┼──────────────────────────┤
     * │ Product not found│ ✓ Updated (BUG!)         │ ✗ Rolled back            │
     * │ Result           │ ❌ INCONSISTENT          │ ✅ CONSISTENT            │
     * │ (Order CANCELLED │ (hàng mất dấu)           │ (nothing changed)        │
     * │  but stock NO!)  │                          │                          │
     * └──────────────────┴──────────────────────────┴──────────────────────────┘
     */
}
