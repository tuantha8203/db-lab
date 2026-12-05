# P15: Đổi schema làm app đứng im

- Code: `core/LoadGenerator.java` (tải nền), `problems/P15_SchemaLock.java` (`P15 load | addcol | altertype | queue | timeout | clean`)
- Migration: `V009__orders_add_shipped_at.sql` (schema version 009)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), mức L, bảng `orders` thật (10 triệu dòng, 736 MB)
- Tải nền (`LoadGenerator`): 2 luồng đọc (20 đơn mới nhất của 1 khách) + 2 luồng ghi (`UPDATE` 1 đơn); mỗi giây in câu xong, câu chậm nhất, số câu **kẹt** (> 1 s). Mức bình thường: ~5 000–5 800 đọc/s, ~2 500–2 800 ghi/s

## Vấn đề
`ALTER TABLE` trên bảng đang chạy làm app đứng im theo hai cách:
- `ALTER` **ghi lại cả bảng** trong khi giữ `ACCESS EXCLUSIVE`: thêm cột default `gen_random_uuid()` chặn app **32,3 s**, đổi `integer → bigint` chặn **20,3 s**.
- `ALTER` chỉ cần vài ms nhưng phải **chờ lock** sau một câu đọc dài: trong lúc chờ, mọi câu đọc ghi mới xếp hàng sau nó → app bị chặn **18 s**.

## Triệu chứng và cách phát hiện
- Deploy có migration → app timeout hàng loạt, tải nền về 0 câu/s.
- Xem ai chặn ai:
  ```sql
  SELECT pid, state, wait_event_type, wait_event, pg_blocking_pids(pid) AS bi_chan_boi, left(query, 60)
  FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid();
  ```
  Trong `P15 queue`: `ALTER` chờ `Lock / relation`, bị chặn bởi `SELECT pg_sleep(20)`; các câu đọc / ghi của app chờ `Lock / relation`, bị chặn bởi `ALTER`.
- Biết trước `ALTER` có ghi lại bảng không: chạy trên bản sao, so `relfilenode` trước / sau (`SELECT relfilenode FROM pg_class WHERE relname = 'orders'`). Đổi = ghi lại cả bảng.

## Tái hiện
`P15 addcol`, `P15 altertype`, `P15 queue`, `P15 timeout` (đều có tải nền); GP3 chạy qua Flyway: trong console `SELECT pg_sleep(30) FROM orders WHERE id = 1;`, trong lúc đó `FLYWAY migrate 009` → `FLYWAY info` → chờ xong → `FLYWAY migrate 009`.

## Nguyên nhân

| Lock | Ai lấy | Xung đột với |
|---|---|---|
| `ACCESS SHARE` | `SELECT` | chỉ `ACCESS EXCLUSIVE` |
| `ROW EXCLUSIVE` | `INSERT`, `UPDATE`, `DELETE` | `SHARE` (`CREATE INDEX` thường), …, `ACCESS EXCLUSIVE` |
| `ACCESS EXCLUSIVE` | phần lớn `ALTER TABLE`, `DROP`, `TRUNCATE`, `VACUUM FULL` | **mọi** lock, kể cả `SELECT` |

- **Ghi lại bảng**:
  - Default hằng số (PG 11+): giá trị lưu một lần trong catalog → chỉ sửa metadata.
  - Default volatile (`gen_random_uuid()`, `clock_timestamp()`): mỗi dòng một giá trị → tính và **viết lại toàn bộ bảng** sang file mới + dựng lại mọi index.
  - Đổi kiểu làm đổi cách lưu (`integer` 4 byte → `bigint` 8 byte) → viết lại mọi dòng.
- **Hàng đợi lock**: PostgreSQL cấp lock theo thứ tự xếp hàng. Yêu cầu mới xung đột với yêu cầu **đang chờ** phía trước thì phải xếp sau, dù không xung đột với lock đang được giữ (để `ALTER` không bị bỏ đói). `ALTER` đứng chờ = chặn cả bảng.

## Các giải pháp

### GP0: `ALTER` thẳng
| | `ADD COLUMN ... DEFAULT false` | `ADD COLUMN ... DEFAULT gen_random_uuid()` | `ALTER COLUMN ... TYPE bigint` |
|---|---|---|---|
| Thời gian | **0,012 s** | **32,3 s** | **20,3 s** |
| `relfilenode` | giữ nguyên | **đổi** | **đổi** |
| Tải nền | không đổi | 0 câu/s, kẹt 31,8 s | 0 câu/s, kẹt 19,9 s |
| Bảng | 736 MB | 1 042 MB | 888 MB |

### GP1: Tránh ghi lại bảng — thêm cột trước, default sau, điền dần
```sql
ALTER TABLE orders ADD COLUMN token uuid;                               -- metadata, ~ms
ALTER TABLE orders ALTER COLUMN token SET DEFAULT gen_random_uuid();    -- chỉ áp cho dòng MỚI, metadata
-- điền dòng cũ theo lô (P18); cần NOT NULL thì thêm theo cách không khoá lâu (P17)
```
- Mỗi bước `ALTER` chỉ sửa metadata (~0,01 s, tải nền không đổi).
- Một số đổi kiểu **không** ghi lại bảng: tăng `varchar(50)` → `varchar(100)`, `varchar` → `text`, tăng độ chính xác `numeric` giữ nguyên số chữ số thập phân (chưa thử; kiểm tra bằng `relfilenode` trên bản sao).
- Đổi kiểu thật sự (`int → bigint`) → expand / contract (P19).

### GP2: `lock_timeout` + thử lại
```sql
SET lock_timeout = '2s';
ALTER TABLE orders ADD COLUMN p15_note text;   -- chờ lock > 2 s → ERROR 55P03, rời hàng đợi
-- script deploy: bắt 55P03 → nghỉ → thử lại (có giới hạn)
```

| | Không `lock_timeout` | `lock_timeout = 2s` + thử lại |
|---|---|---|
| Chặn liên tục lâu nhất | **18 s** | **~2 s** |
| Câu chậm nhất | 18 029 ms | **2 005 ms** |
| Tổng câu đọc / ghi | 16 797 / 8 018 | **60 346 / 28 516** |
| `ALTER` xong sau | 18,0 s | 20,2 s (lần thứ 5) |

- Nhược: chỉ giới hạn thời gian **chờ** lock, không giúp `ALTER` đã lấy lock mà chạy lâu (GP0 ghi lại bảng). Quá ngắn trên bảng bận → thử mãi không qua; thường 1–5 s.

### GP3: `SET LOCAL lock_timeout` trong file Flyway
```sql
-- V009__orders_add_shipped_at.sql
SET LOCAL lock_timeout = '2s';
ALTER TABLE orders ADD COLUMN shipped_at timestamptz;
```
- Flyway không tự đặt `lock_timeout` và không tự thử lại.
- Số đo: có `pg_sleep(30)` đang chạy → lỗi `55P03` đúng sau 2 s, `Changes successfully rolled back`, `FLYWAY info`: V009 **`Pending`** (không phải `Failed`, không cần `repair`) → chạy lại sau khi câu dài xong: **7 ms**.
- `SET LOCAL` (chỉ trong transaction của file), không dùng `SET` (Flyway dùng chung connection cho file sau). File `CONCURRENTLY` chạy ngoài transaction → `SET LOCAL` không có tác dụng (P16).
- Deploy phải có bước chạy lại `migrate` vài lần khi lỗi `55P03`.

## So sánh

| Giải pháp | Giải quyết | App bị chặn | Ghi chú |
|---|---|---|---|
| GP0 `ALTER` ghi lại bảng | — | 20–32 s | 10 triệu dòng |
| GP0 `ALTER` metadata, có câu dài phía trước | — | 18 s | lock queue |
| GP1 thêm cột / default sau / điền dần | ghi lại bảng | ~0 | nhiều bước |
| GP2 `lock_timeout` + thử lại | lock queue | ≤ 2 s mỗi lần | cần vòng thử lại |
| GP3 `SET LOCAL` trong Flyway | lock queue khi deploy | ≤ 2 s | V009 `Pending` → chạy lại |

## Chọn thế nào
1. Trước khi chạy `ALTER` trên bảng lớn: biết nó **chỉ sửa metadata** hay **ghi lại cả bảng** (thử trên bản sao, xem `relfilenode`).
2. Ghi lại cả bảng → tách bước (GP1), đổi kiểu → expand / contract (P19).
3. Mọi migration lấy `ACCESS EXCLUSIVE` trên bảng đang chạy → `SET LOCAL lock_timeout` ở đầu file + deploy tự thử lại (GP3).
4. Không đặt `lock_timeout` cho toàn hệ thống: câu bình thường chờ lock ngắn là chuyện thường (P10).

## Bẫy và lỗi gặp phải
- Bảng nhỏ (vài nghìn dòng): ghi lại cả bảng mất vài ms, làm một bước cho gọn.
- `DROP COLUMN` chỉ đánh dấu cột đã xoá; dữ liệu vẫn nằm trong file tới lần ghi lại bảng tiếp theo. Sau bài này, `orders` còn ~888 MB (ban đầu 736 MB) → `VACUUM (FULL, ANALYZE) orders` nếu cần.
- Sau `ALTER TYPE`, ghi chỉ còn ~300–500 câu/s (trước ~1 850–2 700); giả thuyết: bảng mới xếp kín trang nên `UPDATE` mất HOT (chưa kiểm chứng).
- Câu chặn ngoài thực tế: báo cáo chạy lâu, export, transaction quên commit (P13).
- Không có lỗi khi thực hành.
