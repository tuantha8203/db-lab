# P10: Cập nhật đồng thời bị mất (lost update)

- Code: `problems/P10_LostUpdate.java` (`P10 all | naive | atomic | forupdate | optimistic | serializable [buyers] [stock] [workMs]`, `P10 observe`, `P10 clean`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), Java 25 virtual thread, mức cô lập mặc định `READ COMMITTED`
- Bài toán: flash sale, 1 sản phẩm còn **20** cái, **50** người bấm "Mua" cùng lúc (mỗi người 1 connection), giữa đọc và ghi "xử lý nghiệp vụ" 5 ms. Đúng phải là: 20 mua được, 30 hết hàng, tồn cuối 0

## Vấn đề
Nhiều người cùng **đọc** một giá trị, mỗi người **tính** giá trị mới trong app rồi **ghi đè**: lần ghi sau xoá mất lần ghi trước. 50 người mua thì cả 50 đều mua được nhưng tồn kho chỉ giảm 1 (còn 19): **bán lố 30, mất 49 lần trừ**, không có lỗi nào.

Đây là một dạng **race condition** (kết quả phụ thuộc thứ tự chạy của các luồng), xảy ra theo kiểu đọc → tính → ghi (read-modify-write).

## Triệu chứng và cách phát hiện
- Số liệu sai khi có tải đồng thời (tồn kho âm trên thực tế, số dư lệch, bộ đếm thiếu), chạy một mình thì đúng; không có lỗi nào trong log.
- Code có mẫu: `SELECT x` → tính trong app → `UPDATE ... SET x = <giá trị đã tính>` không có điều kiện, không khoá, không `version`.
- Khi đã dùng khoá: xem hàng chờ bằng
  ```sql
  SELECT state, wait_event_type, wait_event, count(*)
  FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()
  GROUP BY 1, 2, 3 ORDER BY 4 DESC;
  ```
  `P10 observe` (giữ khoá 300 ms): 1 `idle in transaction` / `ClientRead` (người **đang giữ khoá**), 1 `Lock` / `transactionid` (người đứng đầu hàng), 45 `Lock` / `tuple` (xếp hàng phía sau). Tìm người giữ: `pg_blocking_pids(pid)`, `xact_start`.

## Tái hiện
`P10 naive` (mỗi câu tự commit):
```sql
SELECT stock FROM p10_products WHERE id = 1;          -- app: if (stock > 0) ...
UPDATE p10_products SET stock = ? WHERE id = 1;       -- ? = stock - 1, tính trong app
INSERT INTO p10_sales (product_id, buyer) VALUES (1, ?);
```

| | Đúng | `workMs` 5 | `workMs` 0 |
|---|---|---|---|
| Mua được | 20 | **50** | **50** |
| Tồn cuối | 0 | **19** | **19** |
| Dòng bán | 20 | **50** | **50** |

## Nguyên nhân
```
Người A                       Người B
SELECT stock → 20
                              SELECT stock → 20
tính 20 - 1 = 19
                              tính 20 - 1 = 19
UPDATE stock = 19
                              UPDATE stock = 19   ← ghi đè, lần bán của A bị "mất"
```
- `SET stock = 19` chỉ nói "đặt bằng 19": DB không biết 19 được tính từ một lần đọc đã cũ.
- `READ COMMITTED`: mỗi câu thấy dữ liệu đã commit lúc câu đó bắt đầu → cả 50 `SELECT` đều thấy 20.
- `CHECK (stock >= 0)` không giúp: không ai ghi số âm.
- Bỏ 5 ms vẫn sai y hệt: khoảng hở giữa đọc và ghi luôn ≥ 1 lượt đi về.

Mọi cách sửa đều nhằm **không cho ai chen vào giữa lúc đọc và lúc ghi**.

## Các giải pháp

### GP0: Đọc rồi ghi đè (cách sai)
- Số đo: 66 ms, 50 mua được, tồn cuối 19.

### GP1: UPDATE nguyên tử (atomic)
```sql
BEGIN;
UPDATE p10_products SET stock = stock - 1 WHERE id = 1 AND stock > 0;   -- 0 dòng → hết hàng, ROLLBACK
INSERT INTO p10_sales ...;
COMMIT;
```
- Kiểm tra (`stock > 0`) và trừ nằm trong **một câu**. Người sau chờ người trước commit, rồi PostgreSQL **kiểm tra lại `WHERE` trên giá trị mới nhất**; từ người thứ 21, 0 dòng → hết hàng.
- Số đo: **47 ms**, 0 thử lại, đúng.
- Về bản chất cũng là khoá dòng (nhóm pessimistic), nhưng khoá chỉ giữ trong 1 câu; 5 ms xử lý nằm **trước** khi lấy khoá → mọi người xử lý song song.
- Hợp: tồn kho, số dư, bộ đếm, hạn mức. Không hợp: logic cần đọc nhiều thứ rồi quyết định trong app.

### GP2: Pessimistic — `SELECT ... FOR UPDATE`
```sql
BEGIN;
SELECT stock FROM p10_products WHERE id = 1 FOR UPDATE;   -- khoá dòng ngay khi đọc
-- xử lý nghiệp vụ (đang giữ khoá)
UPDATE p10_products SET stock = ? WHERE id = 1;
INSERT INTO p10_sales ...;
COMMIT;
```
- Giả định "thế nào cũng có người tranh": khoá ngay lúc đọc, ai muốn sửa phải chờ tới khi commit. JPA: `@Lock(LockModeType.PESSIMISTIC_WRITE)`.
- Số đo: **147 ms**, 0 thử lại, đúng. 20 người mua được đi **lần lượt**: 20 × 5 ms ≈ 100 ms + chờ + đi về. Giữ khoá 200 ms → 4 134 ms ≈ 20 × 200 ms.
- Hợp: logic phức tạp trong app, nhiều người tranh cùng dòng; transaction **ngắn**.
- Không hợp: giữ khoá lâu (gọi API ngoài, chờ người dùng) → cả hàng chờ theo; khoá nhiều dòng theo thứ tự khác nhau → deadlock (P11).

### GP3: Optimistic — cột `version`
```sql
SELECT stock, version FROM p10_products WHERE id = 1;      -- không khoá
-- xử lý nghiệp vụ
UPDATE p10_products SET stock = ?, version = version + 1 WHERE id = 1 AND version = ?;
-- 1 dòng → INSERT sale, COMMIT; 0 dòng → có người sửa trước → ROLLBACK, chờ ngẫu nhiên, đọc lại từ đầu
```
- Giả định "hiếm khi có người tranh": không khoá, lúc ghi mới kiểm tra. JPA: `@Version`.
- Số đo: **154 ms**, **609 lần thử lại** (~12 lần / người, mỗi lần trượt phí 5 ms xử lý), đúng.
- Hợp: ít khi đụng nhau; người dùng mở form sửa vài phút rồi mới Lưu (không thể giữ khoá suốt 5 phút) → lúc Lưu kiểm tra `version`, đã có người sửa thì báo "dữ liệu đã thay đổi, tải lại".
- Không hợp: nhiều người tranh 1 dòng (flash sale) → thử lại liên tục.

### GP4: `SERIALIZABLE` + thử lại
```java
for (int attempt = 1; ; attempt++) {
    try {
        conn.setAutoCommit(false);
        // SET TRANSACTION ISOLATION LEVEL SERIALIZABLE; code giống hệt cách sai
        conn.commit();
        break;
    } catch (SQLException e) {
        conn.rollback();
        if (!"40001".equals(e.getSQLState()) || attempt >= MAX) throw e;
        Thread.sleep(ThreadLocalRandom.current().nextInt(1, 6));
    }
}
```
- Số đo: **174 ms**, **652 lần thử lại**, đúng.
- Cách hoạt động:
  - Transaction nhìn thấy một **ảnh chụp (snapshot)** cố định từ câu đầu tiên; người khác vẫn sửa và commit bình thường, **đọc lại không lỗi** (vẫn ra giá trị cũ).
  - Lỗi `40001` xảy ra **lúc ghi** (`UPDATE` dòng mà người khác đã sửa và commit sau khi mình bắt đầu: `could not serialize access due to concurrent update`) hoặc **lúc commit** (DB phát hiện đọc / ghi đan chéo).
  - **PostgreSQL không tự retry**: chỉ báo lỗi và huỷ transaction; **app** phải bắt `40001` và chạy lại cả transaction (vì chỉ app biết đã làm gì với dữ liệu đọc được).
- Trường hợp 1 dòng như ở đây thì `REPEATABLE READ` cũng bắt được. `SERIALIZABLE` bắt thêm **write skew**: quy tắc trải trên nhiều dòng (ca trực phải còn ít nhất 1 bác sĩ; A và B cùng thấy còn 2 người, mỗi người tự xin nghỉ ở dòng của mình → không ai trực).
- Hợp: quy tắc trải trên nhiều dòng, khó tự khoá đúng. Không hợp: phải có vòng thử lại ở **mọi** chỗ gọi; tranh nhiều thì chậm; DB tốn thêm chi phí theo dõi những gì đã đọc.

## So sánh

| Giải pháp | Mua được | Tồn cuối | Thử lại | ms | Khoá khi đọc | Khi có tranh chấp |
|---|---|---|---|---|---|---|
| GP0 đọc rồi ghi đè | 50 | 19 | 0 | 66 | không | **sai** |
| GP1 atomic | 20 | 0 | 0 | **47** | trong 1 câu | chờ rất ngắn |
| GP2 pessimistic `FOR UPDATE` | 20 | 0 | 0 | 147 | có | xếp hàng |
| GP3 optimistic `version` | 20 | 0 | **609** | 154 | không | thất bại → thử lại |
| GP4 `SERIALIZABLE` | 20 | 0 | **652** | 174 | không | lỗi `40001` → thử lại |

## Chọn thế nào
1. Viết được thành **1 câu `UPDATE` có điều kiện** → GP1 (nhanh nhất, không thử lại).
2. Logic phức tạp trong app, nhiều người tranh cùng dòng, transaction ngắn → GP2.
3. Ít khi đụng nhau, hoặc giữa đọc và ghi có khoảng dài (người dùng) → GP3.
4. Quy tắc trải trên nhiều dòng → GP4.
- Thử lại (GP3, GP4): **giới hạn số lần**, **chờ ngẫu nhiên**, chỉ thử lại `40001` (và `40P01` deadlock).

## Bẫy và lỗi gặp phải
- Phiên `idle in transaction` đang giữ khoá làm cả hàng chờ theo; transaction mở mà không làm gì vẫn giữ khoá (P13).
- 50 người chứ không phải 100: mỗi người giữ 1 connection, `max_connections` = 100 (P14).
- Lỗi khi thực hành: chạy câu `pg_stat_activity` bằng tay ra 0 dòng (chạy sau khi chương trình xong) → thêm lệnh `P10 observe` tự chụp mỗi giây.
