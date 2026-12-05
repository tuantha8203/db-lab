# P08: Quá nhiều câu truy vấn cho một màn hình (N+1)

- Code: `problems/P08_NPlusOne.java` (`P08 compare [n] | sizes | stats`); câu SQL gắn comment `/* P08 ... */`
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), mức L, index của P04, `n_distinct` đã sửa (P06); app và DB cùng máy (round-trip `SELECT 1` ≈ 0,07 ms)
- Bài toán: màn hình "đơn gần đây của khách 1": 50 đơn mới nhất, mỗi đơn kèm item và tên sản phẩm
- Cột "RTT 1 ms" là **ước tính** khi DB ở máy khác: thời gian đo + số câu × (1 ms − round-trip đo được)

## Vấn đề
Code lấy danh sách đơn rồi trong vòng lặp gửi 1 câu lấy item của từng đơn, 1 câu lấy tên sản phẩm của từng item (như ORM lazy loading): một màn hình 50 đơn = **208 câu**, 1 000 đơn = **3 967 câu**. Thời gian gần như toàn bộ là đi về giữa app và DB.

## Triệu chứng và cách phát hiện
- Màn hình danh sách chậm dần khi có nhiều dòng; ở máy dev thấy nhanh, lên production (DB ở máy khác) chậm gấp 10–15 lần.
- Không câu nào vào log truy vấn chậm: mỗi câu chỉ vài micro-giây trên server.
- `pg_stat_statements`:
  ```sql
  SELECT calls, rows, round(rows::numeric / calls, 1) AS rows_per_call,
         round(mean_exec_time::numeric, 3) AS mean_ms, left(query, 80) AS query
  FROM pg_stat_statements WHERE toplevel ORDER BY calls DESC LIMIT 20;
  ```
  Dấu hiệu: câu "con" có `calls` gấp nhiều lần câu "cha", `rows / call` ≈ 1, `mean_exec_time` rất nhỏ nhưng `calls` và `total_exec_time` đứng đầu.

| Câu (1 lần tải, 50 đơn) | calls | rows | server ms | rows / call |
|---|---|---|---|---|
| product_one (N+1) | **157** | 157 | 0,817 | **1,0** |
| items_one (N+1) | **50** | 157 | 0,410 | 3,1 |
| join | 1 | 157 | 0,588 | 157 |
| items_any + products_any | 1 + 1 | 157 + 157 | 0,280 + 0,418 | 157 |

N+1: server làm ~1,3 ms việc, app mất **20 ms** → ~94% thời gian nằm ngoài DB.

## Tái hiện
`P08 compare` (50 đơn), `P08 sizes` (10 / 50 / 200 / 1 000 đơn), `P08 stats`.

## Nguyên nhân
- Mỗi câu = 1 lần đi qua mạng + `Parse` / `Bind` / `Execute` của giao thức + xử lý của JDBC. Mỗi câu ở đây tốn ~0,072 ms ≈ đúng 1 round-trip.
- Số câu = 1 + số đơn + số item → tăng theo dữ liệu trên màn hình.
- Cùng máy (0,07 ms / câu) chỉ thấy 15 ms; DB ở máy khác (~1 ms / câu) thành ~208 ms cho **một** lần tải.
- Cái giá là **số câu**, không phải số lần tra: JOIN bên trong DB cũng tra `order_items` 50 lần và `products` 157 lần, nhưng trong 1 câu, không có round-trip.

## Các giải pháp

### GP0: N+1 (vòng lặp)
```sql
SELECT ... FROM orders WHERE customer_id = ? ORDER BY created_at DESC, id DESC LIMIT ?;   -- 1 câu
SELECT product_id, quantity, unit_price FROM order_items WHERE order_id = ?;             -- + 1 câu / đơn
SELECT name FROM products WHERE id = ?;                                                   -- + 1 câu / item
```
- Số đo: 50 đơn = 208 câu, 15–20 ms (RTT 1 ms: ~210 ms); 1 000 đơn = 3 967 câu, **151 ms** (RTT 1 ms: **~3,8 s**).
- Chấp nhận được khi chỉ lấy 1 đơn (màn hình chi tiết), hoặc chỉ vài dòng cần dữ liệu thêm khi người dùng bấm vào.

### GP1: JOIN (1 câu)
```sql
SELECT o.id, o.status, o.total_amount, o.created_at, oi.product_id, p.name, oi.quantity, oi.unit_price
FROM (SELECT id, status, total_amount, created_at FROM orders WHERE customer_id = ?
      ORDER BY created_at DESC, id DESC LIMIT 50) o          -- LIMIT trên bảng cha, trong subquery
JOIN order_items oi ON oi.order_id = o.id
JOIN products p ON p.id = oi.product_id
ORDER BY o.created_at DESC, o.id DESC, oi.id;
```
- Số đo: 50 đơn **1,56 ms** (RTT 1 ms: ~2 ms); 1 000 đơn 10,0 ms (~10,9 ms).
- Ưu: 1 lần đi về; lọc / sắp được theo cột của nhiều bảng.
- Nhược:
  - Lặp cột của bảng cha ở mọi dòng con (cột lớn như `note`, JSON → dữ liệu gửi về tăng nhiều).
  - Nhiều quan hệ 1-N cùng lúc → số dòng **nhân** lên (3 item × 4 lần thanh toán = 12 dòng / đơn).
  - **`LIMIT` đặt sau JOIN là sai**: giới hạn số item chứ không phải số đơn (50 dòng = **18 đơn**, đơn cuối có thể thiếu item mà không lỗi). Đặt `LIMIT` trong subquery: 50 đơn / 157 dòng.
  - Đơn có thể không có item → `LEFT JOIN`.
  - Planner đoán sai số dòng có thể làm JOIN chậm (9,64 ms trước khi sửa `n_distinct`, P06).

### GP2: `= ANY(?)` (1 câu cho mỗi bảng)
```sql
SELECT ... FROM orders WHERE customer_id = ? ORDER BY created_at DESC, id DESC LIMIT ?;   -- câu 1
SELECT order_id, product_id, quantity, unit_price FROM order_items
WHERE order_id = ANY (?) ORDER BY order_id, id;                                          -- câu 2
SELECT id, name FROM products WHERE id = ANY (?);                                         -- câu 3
```
```java
ps.setArray(1, conn.createArrayOf("bigint", ids));   // rồi ghép bằng HashMap theo order_id / product_id
```
- Số đo: 50 đơn **1,83–2,93 ms** (RTT 1 ms: ~5–6 ms); 1 000 đơn 11,3 ms (~14,1 ms).
- Plan câu 2: `Index Cond: (order_id = ANY (...))`, **`Index Searches: 23`** cho 50 id (PG 18 sắp mảng, các id chung trang lá không phải tra lại từ gốc), 0,24 ms.
- Ưu: không lặp dữ liệu cha; không bị lỗi `LIMIT`; mỗi quan hệ 1-N một câu, không nhân dòng.
- Nhược: thêm code ghép trong Java; mỗi bảng thêm 1 lần đi về; mảng rất lớn (hàng chục nghìn id) → chia lô.
- Dùng **1 tham số mảng**, không ghép `IN (?, ?, ..., ?)` có số dấu `?` thay đổi (mỗi độ dài là một câu SQL khác, không dùng lại prepared statement, `pg_stat_statements` đầy câu gần giống nhau).

## So sánh

| Đơn | N+1 câu | N+1 ms | N+1 (RTT 1 ms) | JOIN ms (RTT 1 ms) | ANY ms (RTT 1 ms) |
|---|---|---|---|---|---|
| 10 | 41 | 4,74 | 43 ms | 0,88 (1,8) | 1,17 (3,9) |
| 50 | 208 | 11,60 | 204 ms | 1,34 (2,3) | 1,67 (4,4) |
| 200 | 833 | 39,52 | 810 ms | 2,52 (3,4) | 3,22 (6,0) |
| 1 000 | **3 967** | **151,23** | **3 822 ms** | **10,01 (10,9)** | **11,29 (14,1)** |

Số câu của JOIN và ANY không đổi (1 và 3); thời gian chỉ tăng theo lượng dữ liệu thật sự phải đọc. 1 000 đơn, khác máy: N+1 ~3,8 s so với JOIN ~11 ms (~350×).

| Tình huống | Ưu tiên | Vì sao |
|---|---|---|
| Một quan hệ 1-N, cột cha nhỏ | **JOIN** | 1 lần đi về, lặp ít |
| Quan hệ N-1 (item → sản phẩm, đơn → khách) | **JOIN** | Không làm tăng số dòng |
| Lọc / sắp theo cột của bảng con | **JOIN** | ANY phải tải hết rồi lọc trong Java |
| Nhiều quan hệ 1-N cùng lúc | **ANY** | JOIN nhân số dòng |
| Cột cha lớn, mỗi cha nhiều con | **ANY** | JOIN gửi lại cột lớn ở mọi dòng |
| Phân trang trên bảng cha | **ANY** | Câu 1 lấy đúng N dòng cha |
| ORM | theo ORM | `fetch join` = JOIN; `@BatchSize` / `SUBSELECT` = kiểu `IN` / `ANY` |

## Chọn thế nào
- Lấy dữ liệu liên quan cho một danh sách: **1 câu cho mỗi bảng** (JOIN hoặc `= ANY(?)`), không phải 1 câu cho mỗi dòng.
- Có thể kết hợp: JOIN cho các quan hệ N-1 (item + tên sản phẩm), `= ANY(?)` cho mỗi quan hệ 1-N.
- Đo N+1 ở máy cá nhân sẽ thấy nhẹ; nhân số câu với round-trip của production (0,5–1 ms) để thấy con số thật.

## Bẫy và lỗi gặp phải
- `calls` lớn và `rows / call` = 1 cũng có thể là tra theo khoá hợp lệ từ nhiều request khác nhau; dấu hiệu N+1 là **tỉ lệ** `calls` giữa câu con và câu cha trong cùng request → xác nhận bằng log / tracing phía app.
- Trường hợp "nhiều quan hệ 1-N" chưa đo; con số 12 dòng / đơn là ví dụ minh hoạ.
- Lỗi khi thực hành: JOIN chậm hơn ANY ở lần đo đầu vì `n_distinct` của `order_items.order_id` bị đoán thấp → sửa bằng V008 (P06).
