# P01: Ghi nhiều dòng chậm

- Code: `problems/P01_BulkWrite.java` (`P01 methods [n] | clean`, ghi vào bảng nháp `p01_customers` nên không đụng dữ liệu đã seed); nạp dữ liệu mẫu: `SEED S|M|L` (`seed/Seeder.java`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, `shared_buffers` 256 MB), Java 25, pgjdbc 42.7.10, localhost

## Vấn đề
Ghi nhiều dòng bằng cách `INSERT` từng dòng với autocommit rất chậm: 20 000 dòng mất **6,4 s** (~3 100 dòng/s), vì mỗi dòng phải trả lại đủ mọi chi phí cố định của một câu lệnh và một lần commit.

## Triệu chứng và cách phát hiện
- Job import, đồng bộ, seed dữ liệu chạy lâu bất thường; CPU của DB thấp, app thì "bận".
- `pg_stat_statements`: câu `INSERT` có `calls` rất lớn, `rows / calls` ≈ 1.
- `pg_stat_database.xact_commit` tăng gần bằng số dòng ghi vào: mỗi dòng 1 commit.
- Code: `repository.save()` hoặc `executeUpdate()` trong vòng lặp, không bọc transaction, không dùng batch.

## Tái hiện
`P01 methods`: nạp 20 000 khách hàng, đo 4 lần, mỗi lần bắt đầu từ bảng trống.

## Nguyên nhân
Một câu `INSERT` đi qua các bước:

| Bước | Việc |
|---|---|
| ① | App gửi câu SQL và giá trị qua mạng |
| ② | PostgreSQL phân tích, lập plan |
| ③ | Thực thi một câu lệnh (chi phí cố định cho mỗi câu, dù chỉ 1 dòng) |
| ④ | Ghi dòng: a. kiểm tra ràng buộc · b. ghi vào trang dữ liệu trong RAM · c. thêm khoá vào từng index · d. ghi WAL vào bộ đệm |
| ⑤ | Trả kết quả; app đợi nhận được mới gửi câu tiếp |
| ⑥ | Commit: đẩy WAL xuống đĩa và **đợi đĩa ghi xong** (fsync) |

- Commit là bước **duy nhất** bắt buộc đợi đĩa; dữ liệu ở bước ④ chỉ nằm trong RAM.
- JDBC autocommit = commit sau **mỗi** câu → 20 000 dòng = 20 000 lần đợi đĩa + 20 000 lần đi về + 20 000 câu lệnh.

Mỗi giải pháp dưới đây bỏ bớt một loại chi phí lặp lại:

| Bước (20 000 dòng) | GP0 từng dòng, autocommit | GP1 1 transaction | GP2 batch | GP3 batch + rewrite | GP4 COPY |
|---|---|---|---|---|---|
| ①⑤ Đi về qua mạng | 20 000 | 20 000 | **20** | 20 | **1** (gửi liên tục) |
| ③ Thực thi câu lệnh | 20 000 | 20 000 | 20 000 | **~200** | **1** |
| ④b Ghi vào trang | từng dòng | từng dòng | từng dòng | từng dòng | **theo lô ~1 000 dòng** |
| ④d Bản ghi WAL dữ liệu | 20 000 | 20 000 | 20 000 | 20 000 | **~vài trăm** (theo trang) |
| ⑥ Commit đợi đĩa | **20 000** | **1** | 1 | 1 | 1 |

Bước ④a (ràng buộc, FK) và ④c (index) giải pháp nào cũng phải làm từng dòng → xem P02.

## Các giải pháp

### GP0: Từng dòng, autocommit (cách ngây thơ)
- Số đo: **~6 450 ms**, ~3 100 dòng/s.
- Mỗi commit tốn (6 450 − 800) / 20 000 ≈ **0,28 ms** = độ trễ fsync của ổ máy này; ổ mạng trên cloud còn chậm hơn.

### GP1: Gom vào 1 transaction
```java
conn.setAutoCommit(false);
for (...) { ps.executeUpdate(); }
conn.commit();
```
- Số đo: **~800 ms** (8× so với GP0), ~25 000 dòng/s.
- Ưu: sửa 1 dòng code; đúng cả về nghiệp vụ (hoặc nạp hết, hoặc không gì cả).
- Nhược: vẫn 20 000 lần đi về và 20 000 câu lệnh. DB ở máy khác (~0,5 ms / lượt) thì tốn thêm ~10 s chỉ để chờ mạng.

### GP2: JDBC batch
```java
for (...) { ps.set...; ps.addBatch(); if (++n % 1000 == 0) ps.executeBatch(); }
```
- Số đo: **~185 ms** (4× so với GP1), ~108 000 dòng/s.
- Ưu: gom 1 000 câu vào 1 lần đi về.
- Nhược: server vẫn thực thi 20 000 câu riêng lẻ.

### GP3: Batch + `reWriteBatchedInserts=true`
- Thêm `reWriteBatchedInserts=true` vào URL JDBC. Driver viết lại thành `INSERT ... VALUES (...), (...), ...`, tối đa 128 dòng / câu, chỉ dùng 8 cỡ câu cố định (lũy thừa của 2) → 20 000 câu thành ~200 câu.
- Số đo: **~105 ms** (1,8× so với GP2), ~190 000 dòng/s.
- Ưu: vẫn là `INSERT` → dùng được `ON CONFLICT`, `RETURNING`, mọi ORM, mọi pool.
- Nhược: `executeBatch()` trả `SUCCESS_NO_INFO` (-2) thay vì 1 cho mỗi phần tử. Hibernate: cần `hibernate.jdbc.batch_size`; entity dùng `GenerationType.IDENTITY` thì Hibernate **tắt** batch insert.

### GP4: COPY
```java
try (Writer w = new OutputStreamWriter(new PGCopyOutputStream(conn.unwrap(PGConnection.class),
        "COPY customers (email, name, city, country, created_at) FROM STDIN (FORMAT csv)"))) {
    for (...) w.write(csvLine);
}
```
- App gửi dữ liệu CSV **liên tục**, không chờ trả lời từng gói; PostgreSQL ghi vào bảng theo lô ~1 000 dòng và ghi WAL theo trang.
- Số đo: **~50 ms** (2× so với GP3, ~130× so với GP0), ~400 000 dòng/s. Seed mức L (40 triệu dòng, 4 bảng) bằng COPY: 476 s.
- Ưu: nhanh nhất, ít WAL nhất.
- Nhược:
  - Không có `ON CONFLICT`, không có `RETURNING`.
  - Một dòng sai → **hỏng cả lệnh**; PG 17+ có `ON_ERROR ignore` nhưng chỉ bỏ qua lỗi định dạng, không bỏ qua lỗi ràng buộc.
  - Phải tự escape CSV (dấu phẩy, ngoặc kép, xuống dòng).
  - API riêng của pgjdbc; qua pool phải `unwrap`; ORM không hỗ trợ.
  - Trigger `BEFORE ... FOR EACH ROW` làm mất khả năng ghi theo lô.

### GP5: COPY vào bảng tạm rồi `INSERT ... SELECT`
Dùng khi nạp lớn **nhưng** cần upsert, bỏ dòng trùng, hoặc dữ liệu đầu vào bẩn.
```sql
BEGIN;
CREATE TEMP TABLE stage (LIKE customers INCLUDING DEFAULTS) ON COMMIT DROP;
COPY stage (email, name, city, country, created_at) FROM STDIN (FORMAT csv);
INSERT INTO customers (email, name, city, country, created_at)
SELECT email, name, city, country, created_at FROM stage
ON CONFLICT (email) DO NOTHING;             -- hoặc DO UPDATE SET ...
COMMIT;
```
- Ưu: tốc độ của COPY (bảng tạm không ghi WAL, không có index) + tính năng của INSERT. Dữ liệu bẩn: cho mọi cột của `stage` kiểu `text`, kiểm tra bằng SQL, chỉ chép các dòng hợp lệ và liệt kê được dòng sai.
- Nhược: thêm một bước; cần chỗ cho bảng tạm.

### GP6: `INSERT INTO t SELECT ... FROM s` (chép trong cùng database)
- Dữ liệu không rời server, không qua app.
- Số đo (`P09 setup`): chép 10 triệu đơn trong **7,4 s** (~1,35 triệu dòng/s).
- Chỉ dùng được khi dữ liệu nguồn đã nằm trong DB.

## So sánh

| Giải pháp | 20 000 dòng | Dòng/s | `ON CONFLICT` / `RETURNING` | ORM | Dùng khi |
|---|---|---|---|---|---|
| GP0 từng dòng, autocommit | 6 450 ms | 3 100 | có | có | Không dùng cho nhiều dòng |
| GP1 1 transaction | 800 ms | 25 000 | có | có | Ít dòng, logic từng dòng phức tạp |
| GP2 batch | 185 ms | 108 000 | có | có | — (luôn bật thêm rewrite) |
| GP3 batch + rewrite | 105 ms | 190 000 | có | có | App ghi vài chục tới vài nghìn dòng mỗi lần |
| GP4 COPY | 50 ms | 400 000 | **không** | **không** | Nạp lượng lớn một lần |
| GP5 COPY + bảng tạm | ~COPY + 1 câu | — | có (ở bước 2) | không | Nạp lớn cần upsert / dữ liệu bẩn |
| GP6 `INSERT ... SELECT` | — | 1,35 triệu | có | — | Dữ liệu đã nằm trong DB |

## Chọn thế nào
- Người dùng thao tác 1 tới vài dòng → `INSERT` thường, trong 1 transaction.
- App ghi vài chục tới vài nghìn dòng mỗi lần → **GP3** (batch + rewrite).
- Nạp lượng lớn một lần (import file, chuyển hệ thống, seed, từ khoảng 100 nghìn dòng) → **GP4** (COPY).
- Nạp lớn mà cần upsert hoặc dữ liệu bẩn → **GP5**.
- Chép giữa các bảng trong cùng DB → **GP6**.
- Khoảng cách lớn thật sự là giữa GP0 và phần còn lại (~130×). GP3 và GP4 chỉ chênh ~2×: cần `ON CONFLICT`, `RETURNING` hay đang dùng ORM thì GP3 là đủ.

Khi app ghi chậm, hỏi 4 câu:
1. Mỗi dòng có bị commit riêng không? → GP1
2. Mỗi dòng có phải đi về qua mạng không? → GP2
3. Mỗi dòng có phải là một câu lệnh riêng không? → GP3
4. Có đang nạp lượng lớn mà không dùng COPY không? → GP4

## Bẫy và lỗi gặp phải
- **Import có sẵn id rồi quên đặt lại sequence**: COPY tự ghi `id` nên bộ đếm không nhảy theo → `INSERT` sau đó lỗi `duplicate key ... Key (id)=(1) already exists`. Sửa:
  ```sql
  SELECT setval(pg_get_serial_sequence('customers', 'id'), max(id)) FROM customers;
  ```
  Sequence không quay lại khi `INSERT` lỗi hay rollback → id nhảy cóc là bình thường.
- **Bảng có FK nạp chậm 4–7×** dù cùng dùng COPY (L: `customers` ~549 000 dòng/s, `orders` ~125 000, `order_items` ~79 000). Xem P02.
- **Dữ liệu vượt RAM thì chậm hơn tỉ lệ thuận**: M → L dữ liệu 10×, thời gian nạp 11,5×, `VACUUM ANALYZE` 21×.
- `COPY ... FROM '/path'` đọc file **trên máy DB**; `\copy` trong psql đọc file **trên máy mình**.
- Không đo trên bảng thật bằng `TRUNCATE customers ... CASCADE`: lệnh đó xoá luôn `orders`, `order_items` (lúc thực hành từng phải seed lại). Code ghi vào bảng nháp `p01_customers`.
