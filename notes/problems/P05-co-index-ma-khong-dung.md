# P05: Có index mà PostgreSQL không dùng

- Code: `problems/P05_IndexNotUsed.java` (`P05 func | type | like | or | lowcard | clean`); mỗi lệnh tạo index thử tên `p05_...`, EXPLAIN trước / sau, rồi xoá ngay
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU, `shared_buffers` 256 MB), mức L với 5 index của P04

## Vấn đề
Cột đã có index nhưng cách viết điều kiện làm PostgreSQL không tra được index, nên vẫn đọc hết bảng: `lower(email) = ...` mất 142 ms thay vì 0,07 ms, `created_at::date = ...` mất 713 ms thay vì 3,2 ms.

## Triệu chứng và cách phát hiện
- Đã tạo index mà truy vấn vẫn chậm như chưa có.
- Plan vẫn `Seq Scan`, và dòng `Filter` có:
  - hàm bọc cột: `Filter: (lower(email) = ...)`;
  - ép kiểu cột: `Filter: ((created_at)::date = ...)`, `Filter: ((customer_id)::numeric = 1000.0)`;
  - `LIKE` không có `Index Cond`;
  - `OR` giữa các cột.
- Planner đoán số dòng theo tỉ lệ mặc định (vd `rows=5000` = 0,5% bảng) → không có thống kê cho biểu thức.
- Index có `idx_scan` thấp trong `pg_stat_user_indexes` dù cột hay được lọc.

## Tái hiện
`P05 func` (nguyên nhân 1), `P05 type` (2), `P05 like` (3a, 3b), `P05 or` (4), `P05 lowcard` (5); database collation `en_US.utf8`.

## Nguyên nhân

| # | Cách viết | Vì sao index không dùng được | Trước |
|---|---|---|---|
| 1 | Bọc cột trong hàm / ép kiểu: `lower(email)`, `created_at::date` | Index lưu giá trị **của cột**, không lưu kết quả hàm → phải tính cho từng dòng | 142,6 ms / 713 ms |
| 2 | So sánh khác kiểu: `customer_id = 1000.0` | `1000.0` là `numeric` → PostgreSQL ép **cả cột** sang `numeric` (ngầm) | 728 ms |
| 3a | `LIKE 'abc%'` với collation không phải `C` | Index sắp theo `en_US.utf8`, chuỗi cùng phần đầu chưa chắc liền nhau → không đổi được thành khoảng | 47 ms |
| 3b | `LIKE '%abc%'` | `%` ở đầu → không biết bắt đầu tìm từ đâu trong B-tree | 51 ms |
| 4 | `OR` có một vế không có index | Vế không index có thể đúng ở bất kỳ dòng nào → đọc hết bảng | 47,7 ms |
| 5 | Index thường trên cột ít giá trị (`status`: DONE 92,5%) | Lấy 92% bảng qua index tốn hơn đọc tuần tự → planner bỏ qua index (đúng) | Index 66 MB vô dụng cho DONE |

## Các giải pháp

### GP1: Để cột đứng trần, biến đổi giá trị bên kia (nguyên nhân 1)
```sql
-- thay vì: WHERE created_at::date = '2026-10-15'
WHERE created_at >= '2026-10-15 00:00+00' AND created_at < '2026-10-16 00:00+00'
```
- Số đo: 713 ms, 93 933 trang → **3,2 ms, 369 trang** (BRIN được dùng), cùng 9 123 đơn.
- Ưu: không cần index mới.
- Bẫy: `::date` cắt ngày theo **múi giờ của phiên**; từ app Java (`+07`) phải viết `'2026-10-15 00:00+07'` mới ra cùng kết quả.

### GP2: Index trên biểu thức (nguyên nhân 1, khi không viết lại được)
```sql
CREATE INDEX ... ON customers (lower(email));
ANALYZE customers;     -- thống kê cho biểu thức
```
- Số đo: 142,6 ms, 13 507 trang → **0,072 ms, 4 trang**; planner đoán đúng `rows=1` sau `ANALYZE`.
- Nhược: thêm một index trên cùng cột (ghi chậm hơn, P02).
- Tốt hơn: **chuẩn hoá khi ghi** (lưu email chữ thường, `CHECK (email = lower(email))`, giữ 1 index); hoặc cần không trùng bất kể hoa / thường → `CREATE UNIQUE INDEX ... (lower(email))` **thay** index thường.

### GP3: So sánh đúng kiểu (nguyên nhân 2)
- `customer_id = 1000`; trong Java dùng `setLong` cho `bigint`, kiểu trong ORM khớp kiểu cột (không dùng `BigDecimal` cho id).
- Số đo: 728 ms → **7,3 ms** (Index Scan, 16 trang).
- Không "sửa" bằng cách ép kiểu giá trị làm mất dữ liệu (`1000.5::bigint` = 1000 → sai). Sửa từ chỗ sinh ra giá trị sai kiểu.

### GP4: `text_pattern_ops` cho `LIKE 'abc%'` (nguyên nhân 3a)
```sql
CREATE INDEX ... ON customers (email text_pattern_ops);
```
- Số đo: 47 ms, 13 507 trang → **0,057 ms, 5 trang**. `LIKE 'user12345%'` thành khoảng `~>=~ 'user12345' AND ~<~ 'user12346'`.
- Gộp được: `CREATE UNIQUE INDEX ... (email text_pattern_ops)` vừa chặn trùng, vừa dùng cho `=` và `LIKE 'abc%'`; đổi lại không dùng cho `ORDER BY email` theo thứ tự chữ cái thông thường.
- Database collation `C` thì index thường đã dùng được.

### GP5: GIN `pg_trgm` cho `LIKE '%abc%'` (nguyên nhân 3b)
```sql
CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE INDEX ... ON customers USING gin (email gin_trgm_ops);
```
- Cắt chuỗi thành các cụm 3 ký tự, GIN ghi mỗi cụm nằm ở dòng nào.
- Số đo: 51 ms → **0,9 ms** (28 trang); index **31 MB**.
- Nhược: chuỗi tìm ngắn hơn 3 ký tự thì không giúp; ghi tốn (mỗi dòng hàng chục cụm); chữ đa dạng thì GIN thường **lớn hơn** B-tree. Dùng được cho cả `ILIKE`.

### GP6: Index cho mọi vế của `OR` (nguyên nhân 4)
```sql
CREATE INDEX ... ON customers (phone);   -- vế còn thiếu
```
- Số đo: 47,7 ms, 13 507 trang → **0,043 ms, 7 trang** (`BitmapOr` gộp 2 index).
- Cùng cột → `IN (...)`. Cột gần như toàn NULL → partial `WHERE phone IS NOT NULL`. Vế không thể có index → tách `UNION` để các vế khác vẫn dùng index.

### GP7: Partial index cho giá trị hiếm (nguyên nhân 5)
```sql
CREATE INDEX orders_pending_created_at_idx ON orders (created_at) WHERE status = 'PENDING';
```

| | DONE 92,5% (planner tự chọn) | DONE (ép dùng index) | PAID 0,72% (index thường) |
|---|---|---|---|
| Node | Parallel Seq Scan | Bitmap Heap Scan | Index Scan |
| Trang | 93 933 | 101 777 | 2 642 |
| Thời gian | **952 ms** | 1 311 ms (chậm hơn 38%) | **44 ms** |

- Index thường trên `status`: 66 MB, chỉ có ích cho giá trị hiếm. Partial cho PENDING: **1,8 MB**, Q3 4,4 ms (P04).
- Cần lọc nhiều giá trị hiếm khác nhau → `(status, created_at)`.

### Ngoài lề: `random_page_cost`
- CANCELLED (5,2%): `random_page_cost` 4 (mặc định) → Bitmap Heap Scan (cost 136 176); 1.1 → Parallel Index Scan (cost 56 694).
- Chỉnh theo loại ổ (SSD ~1.1) cho **cả server**, sau khi đo; không chỉnh cho từng câu. `enable_seqscan = off` chỉ để thử, không phải cách sửa.

## So sánh

| Nguyên nhân | Giải pháp | Trước → Sau | Thêm index? |
|---|---|---|---|
| Hàm / ép kiểu trên cột | GP1 viết lại | 713 → 3,2 ms | không |
| Hàm trên cột, không viết lại được | GP2 index biểu thức | 142,6 → 0,072 ms | có (hoặc thay index cũ) |
| Khác kiểu | GP3 đúng kiểu | 728 → 7,3 ms | không |
| `LIKE 'abc%'` | GP4 `text_pattern_ops` | 47 → 0,057 ms | có (gộp được với UNIQUE) |
| `LIKE '%abc%'` | GP5 GIN trigram | 51 → 0,9 ms | có, 31 MB |
| `OR` | GP6 index mọi vế | 47,7 → 0,043 ms | có |
| Cột ít giá trị | GP7 partial | 66 MB → 1,8 MB | thay index thường |

## Chọn thế nào
1. Đọc dòng `Filter` trong plan: cột có bị bọc hàm hay ép kiểu không → ưu tiên **sửa câu SQL / sửa kiểu ở app** (GP1, GP3), không cần thêm index.
2. Không sửa câu được → index đúng hình dạng điều kiện: biểu thức (GP2), pattern (GP4), trigram (GP5).
3. `OR` → index cho mọi vế, hoặc `IN`, hoặc `UNION`.
4. Cột ít giá trị → chỉ index giá trị hiếm (GP7); giá trị phổ biến thì Seq Scan là đúng.
5. Không để nhiều index trùng việc trên cùng cột (lúc thực hành, `email` từng có tới 3 index); gộp lại.

## Bẫy và lỗi gặp phải
- Biểu thức mới cần `ANALYZE` để có thống kê, nếu không planner đoán theo tỉ lệ mặc định.
- Partial index chỉ dùng khi điều kiện truy vấn **khớp** điều kiện index; truyền giá trị qua `?` có thể không khớp.
- Không có lỗi khi thực hành.
