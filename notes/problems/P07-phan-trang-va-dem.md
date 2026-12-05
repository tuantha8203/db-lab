# P07: Phân trang sâu chậm và sai; đếm trên bảng lớn chậm

- Code: `problems/P07_Pagination.java` (`P07 offset | walk [khách] | change | ties | count`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU, `shared_buffers` 256 MB), mức L (10 triệu đơn), index của P04

## Vấn đề

- **Phân trang**: `LIMIT 20 OFFSET n` đọc rồi bỏ đi `n` dòng phía trước, nên trang càng sâu càng chậm (bỏ qua 9 triệu
  dòng mất **9,4 s**), và khi dữ liệu thay đổi giữa hai trang thì trả trùng hoặc bỏ sót dòng.
- **Đếm**: hiển thị "Tổng số: N" bằng `count(*)` chính xác phải đọc cả bảng (10 triệu đơn: **641 ms** mỗi lần tải
  trang).

## Triệu chứng và cách phát hiện

- Trang đầu nhanh, trang sau chậm dần; API "lấy hết" chạy rất lâu; người dùng thấy cùng một dòng ở hai trang, hoặc mất
  dòng.
- Plan của `OFFSET`: `Limit` trên một `Index Scan` **không có `Index Cond`**, actual `rows` = `OFFSET + LIMIT`.
- `pg_stat_statements`: câu `... OFFSET $n` có thời gian dao động rất lớn; câu `count(*)` trên bảng lớn đứng đầu
  `total_exec_time`.
- Sắp theo cột có giá trị trùng (`created_at` của một lệnh nhập hàng loạt) → thứ tự giữa hai lần chạy khác nhau.

## Tái hiện

- `P07 offset`: lấy 1 trang 20 đơn mới nhất ở các độ sâu khác nhau, bằng OFFSET và keyset.
- `P07 walk 1`: duyệt hết 157 998 đơn của khách 1 (1 580 trang), mỗi trang 100 đơn.
- `P07 change`: thêm / xoá 5 đơn giữa hai trang.
- `P07 ties`: bảng `p07_import` 100 000 dòng cùng `created_at`.
- `P07 count`: các cách đếm.

## Nguyên nhân

- **OFFSET**: database không biết dòng thứ n nằm ở đâu → đi từ đầu index và đếm từng dòng. Dữ liệu vượt RAM thì càng sâu
  càng phải đọc đĩa (5 → 9 triệu: số dòng ×1,8 nhưng thời gian ×4,5).
- **Duyệt hết bằng OFFSET**: trang thứ k đọc k × 100 dòng → tổng ≈ 125 triệu dòng cho 158 nghìn đơn (tăng theo bình
  phương số trang).
- **Dữ liệu thay đổi**: `OFFSET 20` = "bỏ 20 dòng đầu **của danh sách lúc truy vấn**", không phải "tiếp từ dòng đã xem".
- **Khoá sắp xếp trùng**: các dòng bằng nhau theo `ORDER BY` được trả theo thứ tự tuỳ ý; keyset `created_at < x` loại
  luôn mọi dòng có `created_at = x` chưa xem.
- **`count(*)`**: PostgreSQL không giữ sẵn bộ đếm; theo MVCC mỗi transaction có thể thấy số dòng khác nhau → phải đọc
  từng dòng (hoặc index + visibility map).

## Các giải pháp: phân trang

### GP0: `OFFSET`

```sql
SELECT ... FROM orders ORDER BY id DESC LIMIT 20 OFFSET ?;
```

- Số đo: bỏ qua 0 / 1 000 / 100 000 / 1 triệu / 5 triệu / 9 triệu dòng = 0,58 / 0,67 / 11,5 / 134,9 / 2 113 / **9 404
  ms**.
- Duyệt hết khách 1: 30 s mới được **39 / 1 580** trang (trang cuối 1 042 ms).
  Đơn xếp theo thời gian nên 158 nghìn đơn của khách 1 rải khắp bảng; cột cần lấy không nằm trong index nên **mỗi dòng
  bị bỏ qua vẫn phải đọc trang heap** → `OFFSET 3 800` ≈ 3 800 lần đọc trang ngẫu nhiên, bảng (735 MB) lớn hơn
  `shared_buffers` nên phần lớn phải hỏi hệ điều hành.
- Dữ liệu thay đổi: thêm 5 đơn → trang 2 **trùng 5 đơn**; xoá 5 đơn → **mất 5 đơn**.
- Ưu: nhảy được tới "trang 37", hiển thị được "trang 37 / 500 000"; ổn khi danh sách nhỏ hoặc chỉ xem vài trang đầu.

### GP1: Keyset (seek) theo khoá duy nhất

```sql
SELECT ... FROM orders ORDER BY id DESC LIMIT 20;                      -- trang đầu
SELECT ... FROM orders WHERE id < ? ORDER BY id DESC LIMIT 20;         -- ? = id cuối trang trước
```

- `Index Cond: (id < ...)` → B-tree đi thẳng tới mốc rồi đọc 20 dòng: OFFSET 1 triệu 12 196 trang, 1 240 ms → keyset **4
  trang, 0,15 ms**.
- Số đo mọi độ sâu: **0,2–0,5 ms** (9 triệu: 9 404 → 0,28 ms, ~33 600×); kết quả khớp OFFSET.
- Dữ liệu thay đổi: không trùng, không sót.
- Nhược: chỉ đi trang trước / sau (hợp cuộn vô hạn, "Xem thêm", API `next_cursor`); không nhảy tới trang N; cần index
  đúng thứ tự `ORDER BY`; dòng mới thêm phía trước không hiện ở trang sau.

### GP2: Keyset theo cặp `(cột sắp xếp, id)`

Khi sắp theo cột có thể trùng (`created_at`):

```sql
SELECT ... FROM orders WHERE customer_id = ? AND (created_at, id) < (?, ?)
ORDER BY created_at DESC, id DESC LIMIT 100;
-- index chứa đủ cặp thì điều kiện nằm trọn trong Index Cond:
CREATE INDEX ... ON p07_import (created_at, id);
```

- Số đo (duyệt hết khách 1): **1 580 / 1 580 trang trong 6 852 ms**, trang cuối 2,46 ms (100 đơn rải rác → ~100 trang
  heap mỗi trang; so với OFFSET 30 s mới được 39 trang).
- Bảng `p07_import` (100 000 dòng cùng `created_at`): keyset 1 cột trang 2 → **0 dòng** (bỏ sót 99 980); keyset cặp +
  index `(created_at, id)` → 20 dòng đúng, Index Only Scan, 9 trang, **0,04 ms**, không Sort.
- Index `(customer_id, created_at)` không có `id` vẫn chạy được: PostgreSQL đổi thành `created_at <=` trong
  `Index Cond` + `Filter` kiểm tra cặp + `Incremental Sort`, chi phí nhỏ.
- Bẫy: sắp hướng trộn (`created_at DESC, id ASC`) thì không viết được `(a, b) < (x, y)`. Không dùng khoá sắp xếp có thể
  bị sửa (`updated_at`).

### GP3: Xuất toàn bộ dữ liệu — không chia trang

- `COPY ... TO`, hoặc một truy vấn đọc bằng con trỏ (`setFetchSize` trong một transaction). Nhanh hơn chia trang khi cần
  đọc hết bảng.

## Các giải pháp: đếm

| Cách                                            | Kết quả    | Lệch    | Thời gian   |
|-------------------------------------------------|------------|---------|-------------|
| GP4 `count(*)` cả bảng                          | 10 000 000 | 0       | **641 ms**  |
| GP4 `count(*) WHERE status = 'DONE'`            | 9 141 881  | 0       | 692 ms      |
| GP4 `count(*) WHERE customer_id = 1` (có index) | 157 998    | 0       | 20 ms       |
| GP5 `pg_class.reltuples`                        | 10 000 203 | 0,002%  | **0,39 ms** |
| GP6 `rows=` của `EXPLAIN` (`status = 'DONE'`)   | 9 141 852  | 0,0003% | 0,44 ms     |
| GP6 `rows=` của `EXPLAIN` (`customer_id = 1`)   | 160 337    | 1,5%    | 0,24 ms     |
| GP7 đếm có giới hạn → "10 000+"                 | 10 001     | —       | 4,6 ms      |

### GP4: `count(*)` chính xác

- Đúng tuyệt đối; nhanh khi điều kiện có index (Index Only Scan). Cả bảng / phần lớn bảng thì đọc hết.

### GP5: `reltuples` (ước lượng cả bảng)

```sql
SELECT reltuples::bigint FROM pg_class WHERE oid = 'orders'::regclass;
```

- Chỉ cập nhật khi `VACUUM` / `ANALYZE` / `CREATE INDEX` → có thể cũ (P06); `-1` = chưa ANALYZE bao giờ.

### GP6: `rows=` của `EXPLAIN` (ước lượng có điều kiện)

- Chạy `EXPLAIN` (không `ANALYZE`), đọc `rows=` của node trên cùng. Độ chính xác phụ thuộc thống kê.

### GP7: Đếm có giới hạn / `LIMIT n + 1`

```sql
SELECT count(*) FROM (SELECT 1 FROM orders WHERE status = 'DONE' LIMIT 10001) t;   -- hiển thị "10 000+"
SELECT ... ORDER BY id DESC LIMIT 21;                                              -- lấy 21, hiện 20 → biết có trang sau
```

### GP8: Bảng đếm riêng cập nhật bằng trigger (chưa đo)

- Số chính xác tức thì, nhưng mọi lệnh ghi phải cập nhật **cùng một dòng đếm** → các transaction chờ nhau (P10).

## So sánh

| Giải pháp                    | Thời gian                         | Đúng khi dữ liệu thay đổi | Nhảy tới trang N | Cần                   |
|------------------------------|-----------------------------------|---------------------------|------------------|-----------------------|
| GP0 OFFSET                   | tăng theo độ sâu (9 triệu: 9,4 s) | không (trùng / sót)       | có               | —                     |
| GP1 keyset 1 cột             | ~0,2–0,5 ms mọi độ sâu            | có                        | không            | khoá duy nhất + index |
| GP2 keyset cặp               | ~0,1–2,7 ms / trang               | có                        | không            | index `(cột, id)`     |
| GP4 `count(*)`               | 641 ms (cả bảng)                  | chính xác                 | —                | —                     |
| GP5–GP7 ước lượng / giới hạn | 0,2–1,5 ms                        | gần đúng                  | —                | thống kê mới          |

## Chọn thế nào

- Danh sách dài, cuộn vô hạn, API cho duyệt hết → **keyset** (GP1 nếu sắp theo khoá duy nhất, GP2 nếu không).
- Màn hình quản trị cần "trang 37 / N" và danh sách không quá dài → OFFSET chấp nhận được.
- Khoá sắp xếp phải **duy nhất**: thêm `id` vào cuối `ORDER BY`, so theo cặp, index đúng thứ tự. Nhập hàng loạt bằng 1
  lệnh → mọi dòng cùng `now()` → giá trị trùng là bình thường.
- Không `count(*)` chính xác bảng lớn cho mỗi lần tải trang: `reltuples`, `EXPLAIN`, "10 000+", hoặc `LIMIT n + 1`. Cần
  số chính xác (đối soát, tài chính) → đếm thật, chạy nền, lưu lại.

## Bẫy và lỗi gặp phải

- Thứ tự với giá trị trùng có thể khác giữa hai lần chạy (plan khác, chạy song song) → OFFSET lặp / sót kể cả khi dữ
  liệu không đổi.
- `Heap Fetches` > 0 trên bảng mới chưa VACUUM (Index Only Scan vẫn phải mở bảng).
- EXPLAIN ngay sau lần đo sâu chậm hơn đo từ app vì cache bị đẩy ra (OFFSET 1 triệu: app 108 ms, EXPLAIN 1 240 ms).
- Không có lỗi khi thực hành.