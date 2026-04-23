# Flash Sale Concurrency Analysis & Design - Rikkei Store

## Phần 1: Phân Tích Vấn Đề Và Thiết Kế Giải Pháp

---

## 1. Phân Tích Bài Toán (Input/Output)

### Input (Dữ Liệu Đầu Vào)

```
Request 1:
├─ Customer ID: 101
├─ Product ID: 1 (iPhone 15)
├─ Quantity: 1
└─ Flash Sale Event: iPhone15_Sale_001

Request 2 (cùng lúc):
├─ Customer ID: 102
├─ Product ID: 1 (iPhone 15)
├─ Quantity: 1
└─ Flash Sale Event: iPhone15_Sale_001

Database State (Ban đầu):
├─ Product 1 (iPhone 15)
│  ├─ Stock: 5
│  ├─ Price: 25,000,000 VND
│  └─ Version: 1
└─ (Cùng lúc T1-T2, 2 luồng đọc dữ liệu)
```

### Expected Output (Kết Quả Mong Đợi)

```
✅ ĐÚNG:
├─ Order 1: Created successfully (Customer 101, qty=1)
├─ Order 2: Created successfully (Customer 102, qty=1)
├─ Final Stock: 3 (5 - 1 - 1)
├─ Revenue: 50,000,000 VND
└─ No Over-selling

❌ SAI (Current Bug):
├─ Order 1: Created successfully (Stock: 5 → 4)
├─ Order 2: Created successfully (Stock: 5 → 4) ← BUG: Đọc 5, không phải 4!
├─ Final Stock: 4 (Should be 3)
├─ Lost Sale: 1 unit
├─ Over-selling: +1 unit
└─ Kiếu nại từ khách hàng
```

---

## 2. Root Cause: Race Condition & Lost Update

### Timeline Của Lỗi

```
┌──────────────────────────────────────┐
│ Database (iPhone 15):                │
│ Stock = 5, Version = 1               │
└──────────────────────────────────────┘
           ↓
    ┌─────────────┬─────────────┐
    ↓             ↓             
T1: Thread 1   T2: Thread 2
    Read:        Read:
    Stock = 5    Stock = 5
    Version = 1  Version = 1
    ↓             ↓
T3: Both validate OK (5 >= 1 each)
    ↓             ↓
T4: Thread 1      Thread 2
    Update:       Update:
    Stock = 4     Stock = 4
    Version = 2   Version = 2
    
❌ PROBLEM:
├─ Cả 2 luồng đều thấy: Stock = 5
├─ Cả 2 luồng đều thực hiện: Stock -= 1
├─ Kết quả: Stock = 4 (should be 3)
├─ Lost update: -1 unit unaccounted
└─ Over-selling: Bán 2 cái nhưng kho chỉ giảm 1
```

### Dạng Anomaly: Lost Update

```
Timeline:

T1: Thread A reads Stock = 5
    ├─ Calculate: 5 - 1 = 4
    
    T2: Thread B reads Stock = 5
        ├─ Calculate: 5 - 1 = 4
    
    T3: Thread A writes Stock = 4 ✓
    
    T4: Thread B writes Stock = 4 ✓
    
Result:
├─ Should be: 5 - 1 - 1 = 3
├─ Actual: 4 (lost update)
└─ ❌ 1 unit "disappeared"
```

---

## 3. Root Cause Technical Analysis

### Vấn Đề: Lack of Isolation

```
Transaction 1 (Thread A):
┌────────────────────────────┐
│ BEGIN TRANSACTION          │
│ SELECT Stock FROM Product  │ ← Stock = 5
│ WHERE id = 1              │
├────────────────────────────┤
│ [DIRTY READ POSSIBLE]      │
│ → Thread B có thể read     │
│   value này lúc A chưa     │
│   write                    │
├────────────────────────────┤
│ UPDATE Stock = Stock - 1   │
│ COMMIT                     │
└────────────────────────────┘

Transaction 2 (Thread B):
┌────────────────────────────┐
│ BEGIN TRANSACTION          │
│ SELECT Stock FROM Product  │ ← Stock = 5 (SAI! A chưa commit)
│ WHERE id = 1              │
├────────────────────────────┤
│ UPDATE Stock = Stock - 1   │ ← Cùng từ giá trị cũ
│ COMMIT                     │
└────────────────────────────┘

❌ Kết quả: Stock = 4 (Lost -1)
```

---

## 4. Đề Xuất Giải Pháp

### Giải Pháp A: Optimistic Locking với @Version

**Ý tưởng**:
- Không khóa dòng dữ liệu
- Phát hiện tranh chấp khi update
- Retry nếu version mismatch

**Mô Tả**:
```java
@Entity
class Product {
    @Id Long id;
    Integer stock;
    
    @Version  // ← Key: Hibernate auto-manages version
    Long version;  // Tăng lên mỗi khi update
}
```

**Timeline Optimistic Lock**:
```
T1: Thread A
    SELECT Stock=5, Version=1
    Calculate: 5-1=4

T2: Thread B
    SELECT Stock=5, Version=1
    Calculate: 5-1=4

T3: Thread A
    UPDATE Stock=4 WHERE id=1 AND Version=1
    ✅ Success (Version matched)
    ├─ Stock = 4
    └─ Version = 2 (auto-increment)

T4: Thread B
    UPDATE Stock=4 WHERE id=1 AND Version=1
    ❌ FAIL! Version mismatch (DB has version=2)
    └─ OptimisticLockException thrown
    
T5: Thread B
    Retry logic:
    ├─ Re-read Stock = 4 (current)
    ├─ Calculate: 4 - 1 = 3
    └─ UPDATE Stock=3 WHERE id=1 AND Version=2
        ✅ Success

Result: Stock = 3 ✅ (Correct!)
```

**Ưu điểm**:
- Không khóa → Performance tốt
- Non-blocking
- Ideal cho read-heavy scenarios

**Nhược điểm**:
- Retry logic phức tạp
- Có thể fail multiple times
- Collision rate cao trong flash sale

---

### Giải Pháp B: Pessimistic Write Lock

**Ý tưởng**:
- Khóa dòng ngay khi đọc
- Ngăn chặn thread khác modify
- Guarantee success on first try

**Mô Tả**:
```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
Product product = session.get(Product.class, productId);
// ← Dòng này bị LOCK cho đến khi transaction ends
```

**Timeline Pessimistic Lock**:
```
T1: Thread A
    SELECT Stock=5, Version=1 FOR UPDATE
    ├─ Dòng này bị LOCK
    └─ Khóa độc quyền (exclusive lock)

T2: Thread B
    Tries: SELECT Stock=... FOR UPDATE
    ├─ ❌ BLOCKED!
    ├─ Phải chờ Thread A release lock
    └─ Waiting... waiting...

T3: Thread A
    UPDATE Stock=5-1=4
    COMMIT
    └─ Lock released

T4: Thread B
    ✅ Lock acquired
    SELECT Stock=4, Version=1
    ├─ Calculate: 4-1=3
    └─ UPDATE Stock=3, Version=2

T5: Thread B
    COMMIT

Result: Stock = 3 ✅ (Correct!)
```

**Ưu điểm**:
- Simple logic
- Guaranteed success
- No retry needed

**Nhược điểm**:
- Blocking → Performance hit
- Deadlock risk nếu không cẩn thận
- Contention cao (nhiều threads chờ)

---

## 5. Recommendation: Hybrid Strategy

### Recommended Approach: **Optimistic Lock + Retry + Fallback**

```
Flow:
1️⃣ Attempt Optimistic Lock
   ├─ Read with @Version
   ├─ Validate stock
   └─ Try update

2️⃣ If OptimisticLockException
   ├─ Retry up to 3 times (exponential backoff)
   ├─ Each retry: re-read + re-validate

3️⃣ If still failing after 3 retries
   ├─ Switch to Pessimistic Lock
   └─ Guarantee success

4️⃣ If Pessimistic also fails (deadlock)
   ├─ Queue order for later processing
   └─ Return "System busy, please retry"
```

**Lý Do**:
- Flash sale: High contention expected
- Optimistic: Work well for low conflicts
- Pessimistic: Backup for high conflicts
- Queue: Handle extreme traffic

---

## 6. Thiết Kế Các Bước (Flowchart)

### High-Level Flow

```
┌─────────────────────────────┐
│ Customer clicks "Mua Ngay"  │
└────────────┬────────────────┘
             ↓
┌─────────────────────────────┐
│ Validate Input              │
│ • Quantity > 0?             │
│ • Product exists?           │
│ • Customer valid?           │
└────────────┬────────────────┘
             ↓ ❌ Error
        Return Error
             ↓ ✅ Valid
┌─────────────────────────────┐
│ BEGIN TRANSACTION           │
└────────────┬────────────────┘
             ↓
┌─────────────────────────────┐
│ SELECT Product (with @Ver)  │
│ Optimistic Lock             │
└────────────┬────────────────┘
             ↓
┌─────────────────────────────┐
│ Validate Stock              │
│ Stock >= Quantity?          │
└────────────┬────────────────┘
        ❌ No           ✅ Yes
         ↓              ↓
      Return         ┌─────────────────────────────┐
      "Out of        │ CREATE Order                │
      Stock"         │ UPDATE Product Stock -= qty │
                     │ UPDATE Wallet Balance       │
                     └────────────┬────────────────┘
                                  ↓
                     ┌─────────────────────────────┐
                     │ COMMIT TRANSACTION          │
                     └────────────┬────────────────┘
                                  ↓ ✅ Success
                          Return Success
                                  ↑
                                  │ ❌ OptimisticLockException
                          ┌───────┴────────┐
                          │ Retry Count < 3?
                          │ (max 3 retries) │
                          └───────┬────────┘
                             ✅ Yes│  ❌ No
                                  ↓   ↓
                            Backoff  Try
                            & Retry  Pessimistic
                                  │   Lock
                                  ↓   ↓
                                 (loop)
```

### Detailed Transaction Flow

```
┌────────────────────────────────────────────┐
│ Transaction Start                          │
│ Isolation Level: READ_COMMITTED            │
│ LockMode: OPTIMISTIC (with @Version)       │
└─────────────────┬──────────────────────────┘
                  ↓
        ┌─────────────────────────┐
        │ Step 1: Lock Acquisition │
        │                         │
        │ Query: SELECT *         │
        │   FROM Product          │
        │   WHERE id = ?          │
        │ Result: Product + Ver   │
        └─────────────┬───────────┘
                      ↓
        ┌─────────────────────────┐
        │ Step 2: Validation      │
        │ if (stock < qty)        │
        │   throw OutOfStock      │
        └─────────────┬───────────┘
                      ↓ ✅ Pass
        ┌─────────────────────────┐
        │ Step 3: Modification    │
        │ stock -= qty            │
        │ (in memory only)        │
        └─────────────┬───────────┘
                      ↓
        ┌─────────────────────────┐
        │ Step 4: Version Check   │
        │ UPDATE Product          │
        │ SET stock = ?,          │
        │     version = ?         │
        │ WHERE id = ? AND        │
        │   version = ? (old)     │
        └─────────────┬───────────┘
             ✅ Match    ❌ Mismatch
             (1 row)    (0 rows)
              ↓         ↓
           Commit   OptimisticLock
            ✅         Exception
                       ↓
                    Retry or
                   Pessimistic
```

---

## 7. Locking Strategy Comparison Table

| Aspect | Optimistic | Pessimistic |
|--------|-----------|------------|
| **Lock Type** | @Version | FOR UPDATE |
| **When Locked** | At commit | At read |
| **Blocking** | No | Yes |
| **Performance** | ✅ High (no wait) | ⚠️ Medium (blocking) |
| **Contention** | ❌ High → retries | ✅ Low (no race) |
| **Deadlock Risk** | Low | ⚠️ Medium |
| **Complexity** | Medium (retry logic) | Low (simple) |
| **Ideal For** | Low conflict scenarios | High conflict (flash sale) |
| **Flash Sale** | With retry | Direct use |

---

## 8. Exception Handling Strategy

### Exception Hierarchy

```
Exception Thrown
     ↓
┌────────────────────────────────────────┐
│ OptimisticLockException                │
│ (Version mismatch at update)           │
├────────────────────────────────────────┤
│ Action: Retry (up to 3 times)          │
│ Message: "Processing... please wait"   │
└────────────────────────────────────────┘
     ↓
     │ (Still failing after 3 retries)
     ↓
┌────────────────────────────────────────┐
│ PessimisticLockException               │
│ (Cannot acquire lock)                  │
├────────────────────────────────────────┤
│ Action: Queue for later                │
│ Message: "System busy, retry later"    │
└────────────────────────────────────────┘
     ↓
     │ (Deadlock detected)
     ↓
┌────────────────────────────────────────┐
│ LockAcquisitionException / Deadlock    │
├────────────────────────────────────────┤
│ Action: Immediate retry or queue       │
│ Message: "Conflict detected, retrying" │
└────────────────────────────────────────┘
```

---

## 9. Scenarios Tested

### Scenario 1: No Conflict (Ideal)

```
Stock = 5, Two customers, Qty = 1 each

Timeline:
T1: Thread A reads Stock=5, Version=1
T2: Thread B reads Stock=5, Version=1
T3: Thread A updates Stock=4, Version=2 ✅
T4: Thread B updates Stock=4, Version=2 ❌ OptimisticLock
T5: Thread B retries, reads Stock=4, Version=2
T6: Thread B updates Stock=3, Version=3 ✅

Result: Stock = 3 ✅ (Correct!)
```

### Scenario 2: High Contention (Flash Sale)

```
Stock = 5, Ten customers, Qty = 1 each

Expected: 5 success, 5 "Out of Stock"

With Optimistic Lock + Retry:
├─ Some succeed immediately
├─ Some retry once or twice
├─ All either succeed or get "Out of Stock"
└─ Final Stock = 0 ✅

With Pessimistic Lock:
├─ Thread 1 locks row
├─ Thread 2-10 wait sequentially
├─ Each gets chance once
├─ 5 success, 5 get "Out of Stock" immediately
└─ Final Stock = 0 ✅
```

### Scenario 3: Concurrent Overselling Attempt

```
Stock = 2, Four customers want 1 each

Optimistic (without retry):
├─ All 4 read Stock=2
├─ All 4 try to update
├─ 1st succeeds (Stock=1, Version=2)
├─ 2nd retries & succeeds (Stock=0, Version=3)
├─ 3rd retries multiple times → Out of Stock
├─ 4th retries multiple times → Out of Stock
└─ Final Stock = 0 ✅ (No oversell!)

Pessimistic:
├─ Customer 1 locks & buys (Stock=1)
├─ Customer 2 locks & buys (Stock=0)
├─ Customer 3 waits, then Out of Stock
├─ Customer 4 waits, then Out of Stock
└─ Final Stock = 0 ✅ (No oversell!)
```

---

## 10. Implementation Strategy Summary

### Choose: Optimistic Lock with Retry

**Why**:
1. Flash Sale = High contention but not extreme
2. Optimistic = Better performance for most
3. Retry = Handle occasional collisions
4. Fallback = Pessimistic for extreme cases

**Steps**:
```
1. Add @Version to Product entity
2. Try Optimistic lock (read with version)
3. On OptimisticLockException:
   ├─ Retry up to 3 times
   ├─ Exponential backoff (100ms, 200ms, 400ms)
4. On repeated failure:
   ├─ Switch to Pessimistic lock
   ├─ OR return friendly error message
```

**Result**:
- ✅ Prevents over-selling
- ✅ Handles concurrency
- ✅ User-friendly errors
- ✅ Performance optimized

---

## Phần 2: Implementation (Next Section)

See: `FlashSaleService.java` for complete implementation with:
- Optimistic locking with @Version
- Retry logic with exponential backoff
- Exception handling
- User-friendly error messages
