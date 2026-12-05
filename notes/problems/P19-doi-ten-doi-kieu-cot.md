# P19: Đổi tên / đổi kiểu cột khi hệ thống đang chạy

- Code: `problems/P19_ExpandContract.java` (`P19 rename | run v1|v2|mixed [s] | backfill [size] | check | clean`)
- Migration: `V013__customers_add_name.sql`, `V014__customers_name_not_null_not_valid.sql`, `V015__customers_name_not_null_validate.sql`, `V016__customers_drop_full_name.sql` (schema version 016)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), mức L, bảng `customers` thật (~1 triệu dòng)
- Việc cần làm: đổi `customers.full_name` → `name` trong lúc app đang chạy
- Giả lập app: mỗi phiên bản 2 luồng; mỗi thao tác 70% đọc 1 khách, 25% sửa tên, 5% thêm khách (`p19-...@example.com`). **App v1** dùng `full_name`, **app v2** dùng `name`. Mỗi giây in thành công / lỗi của v1, v2 và số lần v2 đọc ra `name = NULL`

## Vấn đề
Khi deploy dần, code cũ (v1) và code mới (v2) chạy cùng lúc. `RENAME COLUMN` chỉ mất vài ms nhưng đổi trước hay sau thì cũng có một bên **lỗi 100%** (`42703 column ... does not exist`). Đổi kiểu cột (`int → bigint`) thì còn ghi lại cả bảng, chặn app 20 s (P15).

## Triệu chứng và cách phát hiện
- Ngay sau migration đổi tên: một phiên bản app lỗi `42703` toàn bộ.
- Lỗi im lặng nguy hiểm hơn: code mới đọc cột mới **chưa được điền** → 0 lỗi SQL nhưng người dùng thấy dữ liệu trống.
- Trước khi xoá cột cũ, tìm mọi chỗ còn dùng: `grep` code, job, báo cáo, view, function; `pg_stat_statements` còn câu nào nhắc tới cột cũ.

## Tái hiện
Database đang ở V012 (đã làm xong P17). `P19 rename` → `FLYWAY migrate 013` → `P19 run mixed 10` → `P19 backfill` → `FLYWAY migrate 015` → `P19 run mixed 10` → `P19 run v2 10` → `FLYWAY migrate 016` → `P19 run v2 5` → `P19 run v1 5`. `P19 check` xem tiến độ bất cứ lúc nào.

## Nguyên nhân
- Vấn đề không phải lock hay thời gian chạy: **code cũ và mới không cùng dùng được một schema**. Deploy dần luôn có lúc v1 và v2 cùng chạy → không có thời điểm nào đổi tên mà cả hai đều chạy được.
- Đổi kiểu làm đổi cách lưu (`integer` 4 byte → `bigint` 8 byte) → ghi lại cả bảng dưới `ACCESS EXCLUSIVE` (P15).

## Các giải pháp

### GP0: Đổi thẳng (`RENAME COLUMN` / `ALTER TYPE`)
| | v1 (`full_name`) | v2 (`name`) |
|---|---|---|
| Trước khi đổi | 5 000–10 000 ok, 0 lỗi | **0 ok, ~95 lỗi/s** |
| Sau khi đổi | **0 ok, ~97 lỗi/s** | 9 500–11 600 ok, 0 lỗi |
- `ALTER TYPE integer → bigint` trên `orders`: 20,3 s, app 0 câu/s (P15).
- Hợp: hệ thống dừng được (bảo trì, 1 instance): dừng app → đổi → deploy code mới.

### GP1: Expand / contract
Các bước, mỗi bước schema là **một file migration riêng** có `SET LOCAL lock_timeout`, bước dữ liệu là **job riêng**:

| # | Bước | Loại | App đang chạy |
|---|---|---|---|
| 1 | **Expand**: thêm cột mới (cho phép NULL, không default) + trigger đồng bộ 2 chiều | migration (V013) | v1 |
| 2 | **Backfill** dòng cũ theo lô | job (P18) | v1 |
| 3 | Ràng buộc cho cột mới (`NOT NULL ... NOT VALID` → `VALIDATE`) | migration (V014, V015) | v1 |
| 4 | **Deploy v2** dần (đọc / ghi cột mới) | code | v1 + v2 |
| 5 | Chờ hết v1, đủ lâu để chắc không cần quay lại | — | v2 |
| 6 | **App v3**: xoá mọi chỗ còn dùng cột cũ (code, job, báo cáo, view, function) | code | v2 / v3 |
| 7 | **Contract**: xoá trigger + cột cũ | migration (V016) | v3 |

**Bước 1 — Expand (V013, 13 ms):**
```sql
SET LOCAL lock_timeout = '2s';
ALTER TABLE customers ADD COLUMN name text;
CREATE FUNCTION customers_sync_name() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    NEW.name      := coalesce(NEW.name, NEW.full_name);   -- v1 thêm: chỉ có full_name
    NEW.full_name := coalesce(NEW.full_name, NEW.name);   -- v2 thêm: chỉ có name
  ELSIF NEW.full_name IS DISTINCT FROM OLD.full_name AND NEW.name IS NOT DISTINCT FROM OLD.name THEN
    NEW.name := NEW.full_name;                            -- v1 sửa cột cũ
  ELSIF NEW.name IS DISTINCT FROM OLD.name AND NEW.full_name IS NOT DISTINCT FROM OLD.full_name THEN
    NEW.full_name := NEW.name;                            -- v2 sửa cột mới
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER customers_sync_name BEFORE INSERT OR UPDATE ON customers
  FOR EACH ROW EXECUTE FUNCTION customers_sync_name();
```
v1 + v2 cùng chạy: 0 lỗi, dòng vừa sửa / thêm có `name` = `full_name`.

**Sai thứ tự — deploy v2 trước khi backfill:** 0 lỗi SQL nhưng **68 236 lần đọc ra `name = NULL`** (~97% số lần đọc; 955 886 dòng còn NULL). Lỗi im lặng.

**Bước 2–3 — Backfill + NOT NULL:**
- `UPDATE customers SET name = full_name WHERE id > ? AND id <= ? AND name IS NULL`, lô 10 000 id, nghỉ 20 ms: **942 413 dòng / 13,3 s**, v1 **0 lỗi** suốt quá trình.
- V014 `ADD CONSTRAINT customers_name_not_null NOT NULL name NOT VALID` + V015 `VALIDATE`: **139 ms** cả hai (P17).
- `run mixed 10`: v1 58 150 ok / 0 lỗi, v2 57 731 ok / 0 lỗi, **0 lần đọc NULL**.

**Bước 7 — Contract (V016, 10 ms):**
```sql
SET LOCAL lock_timeout = '2s';
DROP TRIGGER customers_sync_name ON customers;
DROP FUNCTION customers_sync_name();
ALTER TABLE customers DROP COLUMN full_name;
```
- 3 câu trong **một file**: xoá trigger mà chưa xoá cột thì `INSERT` của v2 lỗi (`full_name` vẫn `NOT NULL`, không còn trigger điền).
- Sau đó: v2 56 446 ok / **0 lỗi**; v1 **0 ok / 476 lỗi** `42703` → chỉ contract khi v1 đã hết hẳn.

**Bước 6 — App v3**: mọi chỗ trong project đọc / ghi tên khách (`Seeder`, P01, P02, `Queries` Q1, P14) tự chọn cột bằng `Db.customerNameColumn()` (còn `full_name` thì dùng `full_name`, không thì `name`), nên chạy tiếp được sau contract. Ngoài thực tế không có lối tắt đó: phải tìm và đổi mọi chỗ (code, job, báo cáo, view, function) **trước** khi contract.

- Ưu: không lúc nào app lỗi; có đường quay lại v1 cho tới bước contract.
- Nhược: nhiều bước, nhiều lần deploy; trigger làm mỗi lần ghi tốn thêm (chỉ để trong giai đoạn chuyển đổi).

## So sánh

| Giải pháp | v1 | v2 | Số bước | Quay lại v1 |
|---|---|---|---|---|
| GP0 `RENAME` thẳng | lỗi 100% sau khi đổi | lỗi 100% trước khi đổi | 1 | không |
| GP1 sai thứ tự (v2 trước backfill) | 0 lỗi | 0 lỗi, **68 236 lần đọc NULL** | — | — |
| GP1 đúng thứ tự | 0 lỗi | 0 lỗi, 0 NULL | 7 | được, tới trước contract |

## Chọn thế nào
- Hệ thống dừng được → GP0.
- Không dừng được → **GP1** cho mọi thay đổi không tương thích ngược: đổi tên, đổi kiểu (`int → bigint` qua cột mới), tách / gộp cột.
- Expand chỉ gồm thay đổi tương thích ngược; trigger đồng bộ **2 chiều**, cả `INSERT` lẫn `UPDATE`.
- **Backfill xong rồi mới deploy code đọc cột mới.**
- Contract chỉ khi chắc không còn code cũ và không cần quay lại (chờ thêm một chu kỳ release).

## Bẫy và lỗi gặp phải
- Thay trigger bằng "v2 ghi cả 2 cột" chưa đủ: v1 còn chạy vẫn chỉ ghi cột cũ.
- `DROP COLUMN` chỉ sửa metadata; dữ liệu cột cũ còn trong file tới lần ghi lại bảng (P15).
- Sau backfill, vài giây đầu chậm (~1 500 thao tác/s thay vì ~10 000), có lẽ autovacuum dọn ~1 triệu dòng chết (chưa kiểm chứng).
- Bảng rất lớn: backfill theo P18 (lưu tiến độ, theo dõi WAL / replica).
- Sau V016 không còn cột `full_name` → `P19 rename`, `backfill`, `run v1`, `run mixed` không chạy được nữa; làm bài này đúng thứ tự ở mục Tái hiện.
- Lỗi khi thực hành: bản đầu của `check` đếm `lech` gồm cả dòng `name` còn NULL (NULL "khác" mọi giá trị) → sửa thành `name IS NOT NULL AND name IS DISTINCT FROM full_name`, thêm cột "v2 NULL". `P19 clean` để xoá khách `p19-*` đã thêm.
