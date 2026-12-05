# P16: Tạo index trên bảng đang chạy làm chặn ghi

- Code: `problems/P16_IndexOnline.java` (`P16 plain | concurrent | waiting | fail | clean`), dùng `core/LoadGenerator.java`
- Migration: `V010__products_sku_unique.sql` (schema version 010)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), mức L, bảng `orders` thật (~114 000 trang ≈ 891 MB), tải nền 2 đọc + 2 ghi
- Index thí nghiệm `p16_total ON orders (total_amount)`, xoá cuối mỗi lệnh; giai đoạn lấy từ `pg_stat_progress_create_index`

## Vấn đề
`CREATE INDEX` thường trên bảng đang có ghi chặn **mọi** `INSERT` / `UPDATE` / `DELETE` suốt lúc tạo (7,3 s, ghi = 0/s, câu chậm nhất 7 327 ms). `CONCURRENTLY` không chặn nhưng có bẫy riêng: phải chờ mọi transaction cũ, và thất bại thì để lại index `INVALID`.

## Triệu chứng và cách phát hiện
- Deploy có `CREATE INDEX` → lệnh ghi của app timeout, đọc vẫn chạy.
- Theo dõi tiến độ:
  ```sql
  SELECT phase, blocks_done, blocks_total, lockers_done, lockers_total
  FROM pg_stat_progress_create_index;
  ```
  Đứng lâu ở `waiting for old snapshots` / `waiting for ...` = có transaction cũ đang chặn.
- Index hỏng sau khi tạo:
  ```sql
  SELECT indexrelid::regclass, indisvalid, indisready FROM pg_index WHERE indrelid = 'orders'::regclass;
  ```
- Flyway báo `Failed` ở file `[non-transactional]`, các lần `migrate` sau bị chặn bởi `Validate failed ... Detected failed migration`.

## Tái hiện
`P16 plain`, `P16 concurrent`, `P16 waiting`, `P16 fail`; GP2: tạo dữ liệu trùng (`UPDATE products SET sku = 'SKU-0000001' WHERE id = 2;`) → `FLYWAY migrate 010` → `FLYWAY info` → sửa theo GP2.

## Nguyên nhân

| Cách tạo | Lock trên bảng | Đọc | Ghi |
|---|---|---|---|
| `CREATE INDEX` | `SHARE` | chạy | **bị chặn** |
| `CREATE INDEX CONCURRENTLY` | `SHARE UPDATE EXCLUSIVE` | chạy | chạy |

- `CONCURRENTLY` đổi lấy việc không chặn bằng: quét bảng **2 lượt** (lượt hai bổ sung các dòng thay đổi trong lúc lượt đầu dựng index), **chờ mọi transaction có snapshot cũ** kết thúc (kể cả transaction không đụng bảng này, vì PostgreSQL không biết nó sẽ đọc gì tiếp), **không chạy trong transaction**, thất bại thì **không rollback**.

## Các giải pháp

### GP0: `CREATE INDEX` thường
- Số đo: **7,3 s**, 218 MB; ghi **0/s** suốt quá trình, câu chậm nhất **7 327 ms**.
- Hợp: bảng nhỏ, bảng mới chưa có ai ghi (nhanh hơn `CONCURRENTLY`), nạp dữ liệu ban đầu (P02).

### GP1: `CREATE INDEX CONCURRENTLY`
```sql
CREATE INDEX CONCURRENTLY p16_total ON orders (total_amount);
```
- Số đo: **12,8 s** (~1,75×), 218 MB; ghi **vẫn chạy** (300–1 300/s), câu chậm nhất **241 ms**.
- Giai đoạn: scanning table → sorting live tuples → loading tuples in tree → **index validation**: scanning index → sorting tuples → scanning table (lượt 2).
- Nhược 1 — **chờ transaction cũ**: một phiên `REPEATABLE READ` mở trên bảng **khác** (`customers`) 17 s → index đứng ở `waiting for old snapshots (lockers 0/1)` tới khi phiên kia commit (tổng 15,0 s). Tải nền không bị ảnh hưởng. (Chạy `CONCURRENTLY` qua Flyway khi `transactional.lock = true` cũng treo vì lý do này: transaction giữ lock của Flyway là "transaction cũ".)
- Nhược 2 — **thất bại để lại `INVALID`**:
  - `CREATE UNIQUE INDEX CONCURRENTLY p16_uniq ON orders (customer_id)` → `23505` sau 0,8 s → index **vẫn còn**, `indisvalid=false, indisready=false`.
  - Thử lại bằng `IF NOT EXISTS` → `NOTICE: ... already exists, skipping`, **không lỗi**, vẫn `indisvalid=false`.
  - Lỗi muộn (giai đoạn validation) → `indisready=true`: mọi lệnh ghi vẫn phải cập nhật một index không dùng được (chưa thử).
- Sửa index hỏng: `DROP INDEX CONCURRENTLY ...` rồi tạo lại.

### GP2: `CONCURRENTLY` qua Flyway
```sql
-- V010__products_sku_unique.sql: file riêng, chỉ 1 câu
CREATE UNIQUE INDEX CONCURRENTLY products_sku_key ON products (sku);
```
- Flyway tự chạy file này **ngoài transaction** (`[non-transactional]`); cần `postgresql.transactional.lock = false` (đặt trong `core/Migrate.java`), nếu không transaction giữ lock của Flyway làm `CONCURRENTLY` chờ mãi.
- Có dữ liệu trùng → `failed! Please restore backups...` (không có "rolled back"), `23505 Key (sku)=(SKU-0000001) is duplicated`, `FLYWAY info`: **`Failed`**, `migrate` sau bị chặn.
- Sửa:
  ```sql
  SELECT sku, count(*) FROM products GROUP BY sku HAVING count(*) > 1;   -- tìm dữ liệu trùng
  UPDATE products SET sku = 'SKU-0000002' WHERE id = 2;                  -- sửa dữ liệu
  DROP INDEX CONCURRENTLY products_sku_key;                              -- dọn index INVALID
  ```
  → `FLYWAY repair` → `FLYWAY migrate 010` → `Successfully applied ... v010 (00:00.151s)`, `products_sku_key` hợp lệ.

| | File trong transaction (P15 V009) | File `CONCURRENTLY` (V010) |
|---|---|---|
| Lỗi | rollback cả file | **không** rollback |
| Lịch sử | không ghi gì → `Pending` | ghi **`Failed`** |
| Còn sót | không | index `INVALID` |
| Chạy lại | `migrate` | dọn → `repair` → `migrate` |

## So sánh

| | `CREATE INDEX` | `CREATE INDEX CONCURRENTLY` |
|---|---|---|
| Thời gian | **7,3 s** | 12,8 s (~1,75×) |
| Ghi trong lúc tạo | **0/s** | vẫn chạy |
| Câu chậm nhất | **7 327 ms** | 241 ms |
| Chạy trong transaction | được | **không** |
| Bị transaction cũ chặn | không | **có** (kể cả bảng khác) |
| Thất bại | rollback sạch | để lại `INVALID` |

## Chọn thế nào
- Bảng đang có ghi → **`CONCURRENTLY`**, mỗi câu một file migration, Flyway `transactional.lock = false`.
- Trước khi chạy: kiểm tra transaction mở lâu (`pg_stat_activity`, `xact_start`), đặt `idle_in_transaction_session_timeout` / `transaction_timeout` (P13). Thêm `UNIQUE` → tìm và dọn dữ liệu trùng **trước**.
- Sau khi chạy: kiểm tra `indisvalid`. `false` → `DROP INDEX CONCURRENTLY` → (Flyway: `repair`) → tạo lại.
- Bảng nhỏ / mới → `CREATE INDEX` thường.

## Bẫy và lỗi gặp phải
- Huỷ `CONCURRENTLY` đang chờ (Ctrl+C, `lock_timeout`, `statement_timeout`) → index `INVALID` nằm lại.
- Không dùng `IF NOT EXISTS` để "thử lại cho chắc"; không sửa file V010 thành `IF NOT EXISTS` để vượt qua lỗi (index INVALID được bỏ qua, Flyway báo thành công).
- `repair` trước khi dọn index → lần `migrate` sau lỗi `already exists`.
- Tốc độ ghi của tải nền dao động giữa các lần chạy (~500–2 500/s); chỉ so trong cùng một lần chạy (giả thuyết: checkpoint + FPI, P03).
- Không có lỗi khi thực hành.
