# P04: Truy vấn chậm khi bảng lớn vì thiếu index

- Code: `problems/P04_MissingIndex.java` (`P04 run before|after | explain Qn | indexes | compare`), `core/Queries.java` (Q1–Q7), `core/Bench.java`
- Migration: `V002`–`V006` (5 index, mỗi file một câu `CREATE INDEX CONCURRENTLY`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU, `shared_buffers` 256 MB, `work_mem` 4 MB), mức L (1 triệu khách, 10 triệu đơn, 30 triệu dòng chi tiết)

## Vấn đề
Khi bảng lớn mà truy vấn không có index phù hợp, PostgreSQL phải đọc hết bảng để lấy vài dòng: tìm 1 khách theo email mất 66 ms, lấy 5 dòng của 1 đơn mất **1,5 s**, và thời gian tăng nhanh hơn tỉ lệ thuận khi dữ liệu vượt RAM.

## Triệu chứng và cách phát hiện
- Truy vấn nhanh lúc dữ liệu nhỏ, chậm dần khi bảng lớn lên.
- `EXPLAIN (ANALYZE, BUFFERS)`:

| Nhìn vào | Dấu hiệu |
|---|---|
| Tên node | `Seq Scan` / `Parallel Seq Scan` trên bảng lớn |
| `Rows Removed by Filter` | Lớn hơn rất nhiều so với `rows` → đọc nhiều, dùng ít |
| `Buffers: read` | Lớn → đọc nhiều trang, có thể phải lên đĩa |
| `I/O Timings` | Gần bằng `actual time` → chậm do chờ đọc; nhỏ → chậm do CPU |
| `Sort Method: external merge Disk` | Sort tràn đĩa |
| `rows` ước lượng vs thực tế lệch ≥ 10× | Planner đoán sai → P06 |

- `pg_stat_statements`: `shared_blks_hit + shared_blks_read` mỗi lần gọi ≈ số trang của cả bảng.
- `pg_stat_user_tables.seq_scan` tăng đều trên bảng lớn.

## Tái hiện
Database ở V001 (chỉ có khoá chính): `P04 run before` (đo ở mức S, M, L thì `SEED S|M|L` trước mỗi lần); `P04 explain Qn` để xem plan. Thêm index: `FLYWAY migrate 006` (V002–V006), rồi `P04 run after`, so sánh bằng `P04 compare`.

| Q | Truy vấn | S | M | L | Chậm do (mức L) |
|---|---|---|---|---|---|
| Q1 | Tìm khách theo email | 0,8 | 8,9 | 66 ms | Đọc 1 triệu dòng lấy 1, chủ yếu CPU |
| Q2 | 20 đơn mới nhất của 1 khách | 2,4 | 25 | **874** | Đọc 10 triệu đơn lấy 20; 86% thời gian chờ đọc |
| Q3 | Đơn PENDING 7 ngày | 3,3 | 25 | **849** | Đọc 10 triệu đơn lấy 19 172; đoán sai 30× |
| Q4 | Doanh thu theo tháng 2025 | 8,4 | 158 | 1 648 | Cần 1/3 bảng; sort tràn đĩa; đoán sai số nhóm |
| Q5 | Top 10 sản phẩm 1 tháng | 12,6 | 181 | **3 614** | Đọc 2 bảng lớn (2,6 GB) rồi nối 30 triệu dòng |
| Q6 | Tìm sản phẩm theo tên | 0,4 | 1,1 | 5,3 | Không chậm: bảng nhỏ, nằm sẵn trong cache |
| Q7 | Chi tiết 1 đơn | 6,0 | 76 | **1 525** | Đọc 30 triệu dòng `order_items` lấy 5 |

S → M (dữ liệu ×10–20): thời gian ×8–19. M → L (dữ liệu ×10): Q2, Q3 **×35**, Q5, Q7 ×20, vì L (3,7 GB) lớn hơn RAM 1 GB.

## Nguyên nhân
- Không có index thì cách duy nhất là đọc từng dòng rồi lọc → thời gian tỉ lệ với **kích thước bảng**, không phải với số dòng cần lấy.
- Dữ liệu vượt RAM → phải chờ đọc đĩa → thời gian tăng nhanh hơn tỉ lệ thuận.
- Full scan chỉ là vấn đề khi **đọc rất nhiều mà dùng rất ít** (Q1, Q2, Q3, Q7). Bảng nhỏ (Q6) hoặc cần phần lớn bảng (Q4) thì đọc tuần tự là hợp lý.
- Đọc tuần tự được hệ điều hành và PostgreSQL đọc trước (~1 µs/trang kể cả cache lạnh); đọc rải rác phải trả đủ độ trễ đĩa (~88 µs/trang trên máy này).

## Các giải pháp
Quy trình chung: **thử trong console** (tạo `p04_...` → `EXPLAIN` → xoá) → **chốt bằng migration** `CREATE INDEX CONCURRENTLY` → kiểm tra `indisvalid` → đo lại.

### GP0: Không có index (Seq Scan)
- Số đo: như bảng trên.
- Hợp lý cho bảng nhỏ (Q6: 4,8 MB trong cache, 5 ms) và truy vấn cần phần lớn bảng.

### GP1: Index một cột (Q1)
```sql
CREATE UNIQUE INDEX customers_email_key ON customers (email);
```
- Số đo: 54 ms, 13 507 trang → **0,044 ms, 4 trang**. Index 39 MB.
- `UNIQUE` vừa giúp tìm nhanh vừa chặn trùng email.

### GP2: Index nhiều cột, đúng thứ tự (Q2)
`WHERE customer_id = ? ORDER BY created_at DESC LIMIT 20`:

| Index | Node | Còn Sort | Trang | Thời gian |
|---|---|---|---|---|
| (chưa có) | Parallel Seq Scan | có | 94 004 | 757 ms |
| `(customer_id)` | Index Scan + Sort | có | 500 | 0,58 ms |
| `(created_at, customer_id)` | Index Scan Backward | không | 2 239 | 9,4 ms |
| **`(customer_id, created_at)`** | Index Scan Backward | **không** | **23** | **0,066 ms** |

- Quy tắc: **cột so sánh bằng trước, cột khoảng / sắp xếp sau**. Index đúng thứ tự thay được `Sort`; có `LIMIT` thì dừng ngay khi đủ dòng. B-tree đọc ngược được, không cần index `DESC`.
- Index 301 MB; cũng là index cho FK `orders.customer_id`.
- Không thay được index cho truy vấn chỉ lọc theo **cột thứ hai**.

### GP3: Covering index `INCLUDE` (Q2) — thử và không dùng
```sql
CREATE INDEX ... ON orders (customer_id, created_at) INCLUDE (id, status, total_amount);
```
- Số đo: Index **Only** Scan, 23 → 5 trang, 0,066 → 0,043 ms; nhưng index **301 → 563 MB** (+87%).
- Cần VACUUM để giữ `Heap Fetches` ≈ 0: sau `UPDATE` 496 dòng → 39 heap fetches, 44 trang; sau `VACUUM` (48 ms) → 0.
- Kết luận: không đáng; chỉ dùng khi truy vấn rất nóng và cột thêm vào nhỏ.

### GP4: Partial index (Q3)
```sql
CREATE INDEX orders_pending_created_at_idx ON orders (created_at) WHERE status = 'PENDING';
```

| Index | Trang | Thời gian | Kích thước |
|---|---|---|---|
| (chưa có) | 94 009 | 756 ms | — |
| `(created_at, status)` | 1 009 | 5,2 ms | 299 MB |
| `(status, created_at)` | 835 | 3,3 ms | 300 MB |
| **partial** | **814** | 4,4 ms | **1,8 MB** |

- Nhỏ hơn ~170× mà gần nhanh bằng.
- Chỉ dùng được khi điều kiện truy vấn **khớp** điều kiện index (`status = 'PAID'` → không dùng; truyền status qua `?` có thể không dùng). Lọc nhiều status khác nhau → dùng `(status, created_at)`.

### GP5: Index cho cột foreign key ở bảng con (Q7)
```sql
CREATE INDEX order_items_order_id_idx ON order_items (order_id);
```
- PostgreSQL tự tạo index cho khoá chính nhưng **không tự tạo cho cột FK**.
- Số đo: Q7 1 566 → **0,084 ms** (250 011 → 23 trang). Xoá 1 đơn ở bảng cha: kiểm tra FK 1 540,6 → 0,105 ms (tổng 1 541 → 0,156 ms).
- Index 419 MB. Hầu như luôn nên có.

### GP6: BRIN cho cột tăng theo thứ tự lưu (Q4, Q5)
```sql
SELECT attname, correlation FROM pg_stats WHERE tablename = 'orders';   -- created_at = 1
CREATE INDEX orders_created_at_brin ON orders USING brin (created_at);
```

| | Trước | B-tree `created_at` | BRIN `created_at` |
|---|---|---|---|
| Q4 (1/3 bảng) | 1 649 ms | 1 887 ms (**chậm hơn**: 1 tiến trình) | **1 256 ms** |
| Q5 (2,7% đơn) | 3 944 ms | 3 068 ms | 3 239 ms |
| Kích thước | — | 212 MB | **40 kB** |

- BRIN lưu min/max mỗi nhóm 128 trang → rất nhỏ; chỉ hiệu quả khi `correlation` gần 1.
- B-tree làm Q4 chậm hơn: Index Scan 1 tiến trình đọc 3,16 triệu dòng, chậm hơn Seq Scan song song.
- Q5 vẫn chậm vì phải đọc 2 GB `order_items`: index không giải quyết được truy vấn tổng hợp nhiều dữ liệu → bảng tổng hợp sẵn, hoặc partition (P09).

### GP7: Không phải index — bảng tổng hợp / thống kê đúng (Q4, Q5)
- Q4 cần 1/3 bảng: sửa thống kê để planner chọn `HashAggregate` (P06: 1 251 → 727 ms); ngoài thực tế dùng bảng tổng hợp theo tháng.
- Q5: bảng tổng hợp doanh số theo sản phẩm / tháng.

## So sánh (mức L, trung vị từ app)

| Q | Trước | Sau | Nhanh hơn | Giải pháp | Index |
|---|---|---|---|---|---|
| Q1 | 82,3 ms | 0,3 ms | **274×** | GP1 `UNIQUE (email)` | 39 MB |
| Q2 | 795,8 ms | 0,5 ms | **1 592×** | GP2 `(customer_id, created_at)` | 301 MB |
| Q3 | 779,6 ms | 11,1 ms | **70×** | GP4 partial PENDING | 1,8 MB |
| Q4 | 1 591,8 ms | 963,9 ms | 1,7× | GP6 BRIN | 40 kB |
| Q5 | 3 216,2 ms | 2 652,7 ms | 1,2× | GP6 BRIN (phần `orders`) | — |
| Q6 | 4,9 ms | 4,8 ms | 1,0× | GP0 không cần | — |
| Q7 | 1 527,5 ms | 0,3 ms | **5 092×** | GP5 `order_items (order_id)` | 419 MB |

5 index mới ≈ **760 MB**, migration V002–V006 chạy `CONCURRENTLY` mất 24,2 s.

## Chọn thế nào
- Đọc rất nhiều mà dùng rất ít → index. Tìm chính xác 1 cột → GP1; lọc bằng + sắp xếp → GP2 (bằng trước, khoảng sau); chỉ một tập nhỏ hay truy vấn → GP4.
- **Luôn index cột FK ở bảng con** (GP5).
- Cần phần lớn bảng → đừng trông chờ B-tree (có thể chậm hơn). Cột tăng theo thời gian → BRIN (GP6); tổng hợp nhiều → bảng tổng hợp / partition (GP7, P09).
- Bảng nhỏ → không cần index.
- Covering (`INCLUDE`) chỉ khi rất nóng và cột nhỏ.
- Mỗi index có giá khi ghi → P02.

## Bẫy và lỗi gặp phải
- `cost` trong plan không phải ms; `Buffers: read` không nhất thiết là đọc đĩa (có thể từ cache của Linux) → xem `I/O Timings`.
- Sau khi có index, thời gian **ngoài DB** (mạng, JDBC, số dòng trả về) thành phần lớn: Q1 trong DB 0,07 ms, từ app 0,3 ms → gọi nhiều lần thì nút thắt là số lần đi về (P08).
- JIT có thể tốn hàng trăm ms (Q4 184 ms, Q5 519 ms) và bật theo ngưỡng `cost` (> 500 000) → thời gian dao động theo ước lượng.
- Planner bỏ qua index khi phải tra quá nhiều lần (Q5: 269 nghìn đơn) → đọc tuần tự rẻ hơn.
- Cache lạnh sau restart: đọc tuần tự gần như không ảnh hưởng (Q4 mức M 201 → 191 ms), đọc rải rác thì có; làm nóng bằng `pg_prewarm` (chưa thử). Không prewarm bảng lớn hơn `shared_buffers`.
- Không tạo index trên production bằng `CREATE INDEX` thường (khoá ghi) → P16.
- Lỗi khi thực hành: `pg_stat_statements` ra 0 dòng vì comment `/* Qn */` đặt trước `SELECT` bị PG 18 bỏ → đặt comment sau `SELECT`. số đo "before" mức L bị mất → phải tạm `DROP` 5 index, đo lại `P04 run before`, rồi tạo lại (schema lệch khỏi lịch sử Flyway trong lúc đó).
