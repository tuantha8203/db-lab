# P17: Thêm ràng buộc trên bảng lớn làm app đứng

- Code: `problems/P17_Constraints.java` (`P17 check | fk | notnull | clean`), dùng `core/LoadGenerator.java`
- Migration: `V011__orders_total_nonneg_not_valid.sql`, `V012__orders_total_nonneg_validate.sql` (schema version 012)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), mức L, bảng `orders` thật (10 triệu dòng, ~891 MB), tải nền 2 đọc + 2 ghi
- `pg_constraint.convalidated`: `true` = đã kiểm tra mọi dòng cũ

## Vấn đề
Thêm `CHECK`, `NOT NULL`, `FOREIGN KEY` thẳng trên bảng lớn thì PostgreSQL **quét cả bảng trong khi giữ lock mạnh**: `CHECK` / `NOT NULL` chặn cả đọc lẫn ghi (~1,1–1,3 s trên 10 triệu dòng), FK chặn ghi trên **cả bảng con và bảng cha** (4,5 s). Bảng lớn hơn hay nằm trên đĩa thì bị chặn lâu hơn tương ứng.

## Triệu chứng và cách phát hiện
- Migration thêm ràng buộc → app timeout trong lúc chạy; `pg_stat_activity` thấy các câu chờ `Lock / relation` bị chặn bởi `ALTER TABLE ... ADD CONSTRAINT`.
- Ràng buộc đang ở trạng thái nào:
  ```sql
  SELECT conname, contype, convalidated FROM pg_constraint WHERE conrelid = 'orders'::regclass;
  ```

## Tái hiện
`P17 check`, `P17 fk`, `P17 notnull` (có tải nền); GP4: tạo 1 dòng âm (`UPDATE orders SET total_amount = -total_amount WHERE id = 1;`) → `FLYWAY migrate 012` → `FLYWAY info` → sửa theo GP4 → `FLYWAY migrate 012`.

## Nguyên nhân

| Cách | Lock | Quét dòng cũ | Đọc | Ghi |
|---|---|---|---|---|
| `ADD CONSTRAINT ... CHECK` / `SET NOT NULL` thẳng | `ACCESS EXCLUSIVE` | có, trong lúc giữ lock | **chặn** | **chặn** |
| `ADD CONSTRAINT ... FOREIGN KEY` thẳng | `SHARE ROW EXCLUSIVE` trên **cả 2 bảng** | có | chạy | **chặn** |
| `ADD CONSTRAINT ... NOT VALID` | như trên nhưng **vài ms** | **không** | chạy | chạy |
| `VALIDATE CONSTRAINT` | `SHARE UPDATE EXCLUSIVE` | có | chạy | chạy |

`NOT VALID`: dòng **mới / vừa sửa** bị kiểm tra ngay; dòng **cũ** chỉ được kiểm tra khi `VALIDATE`.

## Các giải pháp

### GP0: Thêm thẳng
| Ràng buộc | Thời gian | Tải nền |
|---|---|---|
| `CHECK (total_amount >= 0)` | **1,27 s** | giây đó 285 đọc / 171 ghi (bình thường ~4 700 / 2 800), chậm nhất **1 266 ms** |
| FK `orders.customer_id → customers` | **4,47 s** | đọc vẫn chạy; ghi **0/s**, chậm nhất **4 474 ms** |
| `SET NOT NULL` | **1,06 s** | giây đó 454 đọc / 273 ghi, chậm nhất **1 064 ms** |

- Hợp: bảng nhỏ; ràng buộc mới trên bảng mới chưa có dữ liệu.

### GP1: `NOT VALID` rồi `VALIDATE` (CHECK, FK)
```sql
ALTER TABLE orders ADD CONSTRAINT orders_total_amount_nonneg CHECK (total_amount >= 0) NOT VALID;
ALTER TABLE orders VALIDATE CONSTRAINT orders_total_amount_nonneg;

ALTER TABLE orders ADD CONSTRAINT orders_customer_id_fkey
  FOREIGN KEY (customer_id) REFERENCES customers (id) NOT VALID;
ALTER TABLE orders VALIDATE CONSTRAINT orders_customer_id_fkey;
```

| | `NOT VALID` | `VALIDATE` | Tải nền khi `VALIDATE` |
|---|---|---|---|
| CHECK | **0,002 s** | 3,18 s | tụt (tranh CPU / đĩa) nhưng **không câu nào kẹt**, chậm nhất 214 ms |
| FK | **0,006 s** | 4,17 s | ~2 600 đọc / ~530 ghi, **không kẹt** |

- Ưu: dữ liệu mới được bảo vệ ngay từ bước 1; bước 2 không chặn ai.
- `VALIDATE` lâu hơn thêm thẳng vì chia tài nguyên với tải nền (lúc thêm thẳng tải nền đứng im) — chưa kiểm chứng.

### GP2: `NOT NULL` qua `CHECK` (PG 12–17)
```sql
ALTER TABLE orders ADD CONSTRAINT p17_source_chk CHECK (p17_source IS NOT NULL) NOT VALID;   -- 0,002 s
ALTER TABLE orders VALIDATE CONSTRAINT p17_source_chk;                                          -- 2,72 s, không kẹt
ALTER TABLE orders ALTER COLUMN p17_source SET NOT NULL;                                        -- 0,005 s
ALTER TABLE orders DROP CONSTRAINT p17_source_chk;                                              -- 0,006 s
```
- `SET NOT NULL` chỉ 5 ms vì đã có `CHECK (... IS NOT NULL)` hợp lệ → PostgreSQL bỏ qua bước quét.

### GP3: `NOT NULL ... NOT VALID` (PG 18)
```sql
ALTER TABLE orders ADD CONSTRAINT p17_source_nn NOT NULL p17_source NOT VALID;   -- 0,006 s, contype = 'n'
ALTER TABLE orders VALIDATE CONSTRAINT p17_source_nn;                              -- 2,73 s, không kẹt
```
- Từ PG 18, `NOT NULL` là ràng buộc thật trong `pg_constraint` → dùng `NOT VALID` / `VALIDATE` như CHECK, FK. Gọn hơn GP2.

### GP4: Qua Flyway — 2 file riêng
```sql
-- V011__orders_total_nonneg_not_valid.sql
SET LOCAL lock_timeout = '2s';
ALTER TABLE orders ADD CONSTRAINT orders_total_amount_nonneg CHECK (total_amount >= 0) NOT VALID;
-- V012__orders_total_nonneg_validate.sql
ALTER TABLE orders VALIDATE CONSTRAINT orders_total_amount_nonneg;
```
- **Phải tách 2 file**: Flyway chạy mỗi file trong 1 transaction; `ACCESS EXCLUSIVE` của `ADD CONSTRAINT` giữ tới hết transaction → để `VALIDATE` chung file thì nó quét cả bảng trong lúc vẫn giữ lock = như thêm thẳng.
- Có dòng sai (id 1 = −35 708 000): V011 `Success`, V012 `failed! Changes successfully rolled back`, `23514 ... is violated by some row` → V012 **`Pending`**. Trong lúc đó `UPDATE ... total_amount = -5` bị chặn (`23514 new row ... violates`) → ràng buộc `NOT VALID` **đã bảo vệ dữ liệu mới**.
- Sửa:
  ```sql
  SELECT id, total_amount FROM orders WHERE NOT (total_amount >= 0);
  UPDATE orders SET total_amount = abs(total_amount) WHERE total_amount < 0;
  ```
  → `migrate` lại (không cần `repair`) → V012 xong 0,98 s, `convalidated = true`.

### Cùng mẹo: `ATTACH PARTITION` (P09)
- `ATTACH` thẳng bảng 6,9 triệu dòng: quét cả bảng dưới `ACCESS EXCLUSIVE`, app bị chặn **406 ms**.
- `CHECK (created_at IS NOT NULL AND created_at >= ... AND created_at < ...) NOT VALID` → `VALIDATE` (0,48 s, không chặn) → `ATTACH` **0,00 s**, không quét, app chậm nhất 1 ms.

## So sánh

| Ràng buộc | GP0 thẳng | `NOT VALID` | `VALIDATE` | App bị chặn |
|---|---|---|---|---|
| CHECK | 1,27 s, chặn đọc + ghi | 0,002 s | 3,18 s | 1 266 ms → không kẹt |
| FK | 4,47 s, chặn ghi 2 bảng | 0,006 s | 4,17 s | 4 474 ms → không kẹt |
| NOT NULL | 1,06 s, chặn đọc + ghi | 0,002 s (GP2) / 0,006 s (GP3) | 2,72–2,73 s | 1 064 ms → không kẹt |

## Chọn thế nào
- Bảng lớn đang chạy: luôn **`ADD ... NOT VALID`** → **`VALIDATE`**, 2 file migration riêng, file `ADD` có `SET LOCAL lock_timeout` (P15).
- `NOT NULL`: PG 18 → GP3; PG 12–17 → GP2.
- Trước khi `VALIDATE`: tìm dòng vi phạm bằng `WHERE NOT (điều kiện)` và sửa; cột còn NULL thật thì điền trước (P18).
- FK: bảng con nên có index trên cột FK (P04), tạo bằng `CONCURRENTLY` trước (P16).
- Bảng nhỏ / bảng mới → thêm thẳng.

## Bẫy và lỗi gặp phải
- `CHECK (x >= 0)` chấp nhận NULL (NULL không vi phạm CHECK) → cần thêm `NOT NULL` nếu muốn cấm.
- Câu tìm dòng sai quét cả bảng → chạy trên replica / ngoài giờ cao điểm nếu bảng rất lớn.
- Bảng cha phải có PK / `UNIQUE` trên cột được tham chiếu mới tạo được FK.
- Tốc độ ghi của tải nền dao động giữa các lần chạy (~500–3 000/s) → chỉ so trong cùng một lần chạy.
- Không có lỗi khi thực hành.
