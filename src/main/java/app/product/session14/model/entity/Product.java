package app.product.session14.model.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "products")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Product {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "product_name", nullable = false)
    private String productName;

    @Column(name = "sku", unique = true, nullable = false)
    private String sku; // Mã sản phẩm

    @Column(name = "price", nullable = false)
    private Double price;

    @Column(name = "stock", nullable = false)
    private Integer stock; // Số lượng tồn kho

    @Column(name = "reserved_stock")
    private Integer reservedStock; // Số lượng đã đặt

    @Column(name = "description")
    private String description;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "updated_at")
    private Long updatedAt;

    /**
     * ✅ OPTIMISTIC LOCK
     * 
     * @Version annotation tells Hibernate to:
     * 1. Auto-increment this field on each update
     * 2. Check version match before updating
     * 3. Throw OptimisticLockException if mismatch
     * 
     * Timeline:
     * T1: Thread A reads version = 1
     * T2: Thread B reads version = 1
     * T3: Thread A updates → version = 2 ✓
     * T4: Thread B tries to update with version=1 ✗ (mismatch!)
     *     → OptimisticLockException thrown
     *     → Can retry
     * 
     * Prevents: Lost Update anomaly, Over-selling
     */
    @Version
    @Column(name = "version")
    private Long version;
}
