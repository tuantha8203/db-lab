# P06: Planner đoán sai số dòng nên chọn sai cách chạy

- Code: `problems/P06_BadEstimates.java` (`P06 stale | correlated | expression | ndistinct`). Database đã có V007, V008 → phần "trước khi sửa" tạm bỏ thống kê trong một transaction, `ANALYZE`, `EXPLAIN`, rồi `ROLLBACK`
- Migration: `V007__extended_statistics.sql`, `V008__order_items_order_id_ndistinct.sql`
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU, `shared_buffers` 256 MB, `work_mem` 4 MB), mức L, index của P04

## Vấn đề
Planner chọn cách chạy dựa trên **ước lượng số dòng** từ thống kê. Khi thống kê cũ, thiếu, hoặc sai, planner đoán lệch hàng chục tới hàng triệu lần và chọn cách chạy tệ: Nested Loop 81 840 vòng thay vì Hash Join (644 ms thay vì 335 ms), sort 77 MB tràn đĩa thay vì hash 12 nhóm (1 251 ms thay vì 727 ms).

## Triệu chứng và cách phát hiện
- Truy vấn chậm bất thường dù có index; thay đổi nhỏ trong dữ liệu làm plan đổi hẳn.
- `EXPLAIN ANALYZE`: so `rows=` trong `(cost=...)` (**ước lượng**) với `rows=` trong `(actual ...)` × `loops` (**thực tế**). Lệch ≥ 10× là đáng ngờ.
- Dấu hiệu cách chạy sai: `Nested Loop` với `loops` rất lớn; `Sort Method: external merge Disk` + `GroupAggregate` cho vài nhóm; `Hash Join` + `Seq Scan` trên bảng lớn để lấy vài dòng.
- Thống kê cũ:
  ```sql
  SELECT relname, n_live_tup, n_mod_since_analyze, last_analyze, last_autoanalyze
  FROM pg_stat_user_tables ORDER BY n_mod_since_analyze DESC;
  ```
- Xem planner đang tin gì: `pg_stats` (`n_distinct`, `most_common_vals`, `most_common_freqs`, `correlation`), `pg_stats_ext`.

## Tái hiện
Trước tiên `FLYWAY migrate 008` (V007, V008). Rồi `P06 stale` (A), `P06 correlated` (B), `P06 expression` (C), `P06 ndistinct` (D).

| Tình huống | Truy vấn | Ước lượng | Thực tế | Plan chọn | Thời gian |
|---|---|---|---|---|---|
| A. Thống kê cũ sau nạp lớn (bảng nháp, tắt autovacuum) | đơn PENDING JOIN customers | 1 | 81 840 | Nested Loop, `loops=81840`, 364 936 trang | 644 ms |
| B. Hai cột tương quan | `country = 'Nhật Bản' AND city = 'Tokyo'` | 6 051 | 40 115 | (đếm 1 bảng, plan không đổi) | ~50 ms |
| | `country = 'Việt Nam' AND city = 'Tokyo'` | 35 397 | 0 | | |
| | `GROUP BY country, city` | 56 nhóm | 14 | | |
| C. Nhóm theo biểu thức (Q4) | `GROUP BY date_trunc('month', created_at)` | 2 930 502 nhóm | 12 | Sort toàn bộ, 77 MB tràn đĩa → GroupAggregate | 1 251 ms |
| D. `n_distinct` đoán thấp (JOIN của P08) | item mỗi đơn | 25 | 3,14 | Hash Join + Seq Scan `products` | 16,1 ms (từ app 9,64 ms) |

## Nguyên nhân
- **A. Thống kê cũ**: `ANALYZE` lần trước chạy lúc bảng chưa có đơn PENDING. PostgreSQL biết tổng số dòng (bộ đếm tăng ngay khi `INSERT`) nhưng tỉ lệ từng giá trị vẫn là của lần `ANALYZE` cũ. Autovacuum tự `ANALYZE` khi `n_mod_since_analyze` > 50 + 10% số dòng, nên luôn có khoảng trễ sau một lần nạp lớn.
- **B. Cột tương quan**: planner coi các cột độc lập và **nhân xác suất**: Nhật Bản 12% × Tokyo 4% ≈ 0,5%, trong khi mọi khách Tokyo đều ở Nhật (4%); Việt Nam 70% × Tokyo 4% ≈ 2,8% cho một tổ hợp không thể có.
- **C. Biểu thức**: không có thống kê cho `date_trunc('month', ...)` → planner tưởng mỗi dòng một nhóm.
- **D. Mẫu nhỏ trên bảng lớn**: `ANALYZE` chỉ lấy mẫu ~30 000 dòng trong 30 triệu → đoán `n_distinct(order_id)` = 1,2 triệu (thực tế 10 triệu) → 25 item / đơn. Con số còn được lưu dạng **tuyệt đối** nên bảng lớn lên càng sai.

## Các giải pháp

### GP1: `ANALYZE` (thống kê cũ)
```sql
ANALYZE p06_orders;
```
- Số đo (A): ước lượng 1 → ~100 503 (thực tế 81 840); Nested Loop → **Parallel Hash Join**; 364 936 → **51 099** trang; 644 → **335 ms**.
- Ưu: đơn giản, nên làm **ngay sau mỗi lần nạp lớn**, khôi phục backup, `pg_upgrade`.
- Nhược: chỉ sửa được thống kê cũ; không sửa được B, C, D.
- Lưu ý: ở đây chỉ chậm 2× vì bảng vòng trong có index; không có index thì Nested Loop 81 840 vòng × đọc cả bảng có thể kéo dài hàng chục phút.

### GP2: `CREATE STATISTICS` cho cột tương quan
```sql
CREATE STATISTICS customers_country_city_stats (dependencies, ndistinct, mcv) ON country, city FROM customers;
ANALYZE customers;
```
- `dependencies`: cột này quyết định cột kia bao nhiêu (`city` → `country` = 1.0); `ndistinct`: số tổ hợp; `mcv`: tổ hợp hay gặp.
- Số đo (B): Tokyo 6 051 → **51 000** (thực tế 40 115); Việt Nam + Tokyo 35 397 → **1** (thực tế 0); số nhóm 56 → **14**.
- Nhược: tốn thời gian `ANALYZE` và chỗ lưu → chỉ tạo cho cặp cột **hay lọc / nhóm cùng nhau** và thật sự tương quan. `dependencies` chỉ giúp điều kiện **bằng**, không giúp điều kiện khoảng (Q3 `status = 'PENDING' AND created_at >= ...` vẫn đoán sai ~30×).
- Ước lượng đúng chỉ đổi plan khi con số được dùng để chọn cách nối / cách nhóm; đếm trên 1 bảng thì plan không đổi.

### GP3: `CREATE STATISTICS` trên biểu thức
```sql
CREATE STATISTICS orders_month_stats ON (date_trunc('month', created_at)) FROM orders;
ANALYZE orders;
```
- Số đo (C): 2 930 502 → **37** nhóm (thực tế 12); sort toàn bộ → **Partial HashAggregate** (32 kB); 3 164 444 → 36 dòng qua Gather Merge; JIT 284 → 23 ms; **1 251 → 727 ms**.
- Nhược: biểu thức trong thống kê phải **giống hệt** biểu thức trong truy vấn.

### GP4: Khai báo `n_distinct` khi biết chắc tỉ lệ
```sql
ALTER TABLE order_items ALTER COLUMN order_id SET (n_distinct = -0.33);   -- số âm = tỉ lệ so với số dòng
ANALYZE order_items;
```
- Số đo (D): 25 → **3** item / đơn; Hash Join + Seq Scan `products` → **Nested Loop** + Index Scan `products_pkey` (157 lần); 16,1 → **0,97 ms**; từ app 9,64 → **1,56 ms**.
- Ưu: số âm tự lớn theo bảng.
- Nhược: chỉ dùng khi tỉ lệ cố định do cấu trúc dữ liệu ("mỗi đơn vài item"); dữ liệu đổi hình dạng mà quên sửa thì lại đoán sai theo hướng khác.

### GP5: Chốt bằng migration
Thống kê mở rộng và tuỳ chọn cột là **đối tượng schema** (như index) → đi qua Flyway, kèm `ANALYZE`:
- `V007__extended_statistics.sql`: GP2 + GP3 + `ANALYZE customers; ANALYZE orders;` → Q4 từ app: HashAggregate, 758 ms (P04: ~964–1 032 ms).
- `V008__order_items_order_id_ndistinct.sql`: GP4.
- Chạy trong transaction được (khác `CREATE INDEX CONCURRENTLY`, `VACUUM`). `ANALYZE` bảng rất lớn có thể tách ra bước riêng sau deploy.

## So sánh

| Nguyên nhân | Giải pháp | Ước lượng trước → sau (thực tế) | Plan | Thời gian |
|---|---|---|---|---|
| Thống kê cũ | GP1 `ANALYZE` | 1 → 100 503 (81 840) | Nested Loop → Hash Join | 644 → 335 ms |
| Cột tương quan | GP2 `CREATE STATISTICS (dependencies, ndistinct, mcv)` | 6 051 → 51 000 (40 115); 35 397 → 1 (0) | không đổi (1 bảng) | ~50 ms |
| Biểu thức | GP3 `CREATE STATISTICS ON (expr)` | 2 930 502 → 37 (12) | Sort + GroupAggregate → HashAggregate | 1 251 → 727 ms |
| `n_distinct` sai trên bảng lớn | GP4 `SET (n_distinct = -0.33)` | 25 → 3 (3,14) | Hash Join → Nested Loop | 16,1 → 0,97 ms |

## Chọn thế nào
1. Plan chậm → so ước lượng với thực tế, tìm node lệch nhiều nhất.
2. `n_mod_since_analyze` lớn → **GP1**. Luôn `ANALYZE` sau nạp lớn, restore, `pg_upgrade`.
3. Điều kiện **bằng** trên nhiều cột có quan hệ (thành phố → quốc gia) → **GP2**.
4. Lọc / nhóm theo biểu thức (`date_trunc`, `lower`) → **GP3** (hoặc index trên biểu thức, P05, cũng tạo thống kê).
5. `n_distinct` lệch xa trên bảng rất lớn và tỉ lệ cố định → **GP4**.
6. Mọi thay đổi thống kê đều đi qua migration (**GP5**).

## Bẫy và lỗi gặp phải
- Không tắt autovacuum trên bảng thật (bài này chỉ tắt để giữ thống kê cũ).
- Biểu thức theo thời gian (`date_trunc`, `::date`) phụ thuộc **múi giờ của phiên**: console UTC ra 12 nhóm, app Java `+07` ra 13 nhóm. Báo cáo theo tháng phải chốt múi giờ, vd `date_trunc('month', created_at, 'Asia/Ho_Chi_Minh')` (và thống kê phải theo đúng biểu thức đó).
- Hash Join `Batches: 8` + `temp written`: bảng băm lớn hơn `work_mem` 4 MB → chia đợt, ghi tạm ra đĩa.
- Không có lỗi khi thực hành, ngoài việc JOIN ở P08 chậm hơn `ANY` ở lần đo đầu (chính là nguyên nhân D).
