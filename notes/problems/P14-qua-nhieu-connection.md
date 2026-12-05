# P14: Quá nhiều connection tới database

- Code: `core/SimplePool.java` (pool tối giản), `problems/P14_Connection.java` (`P14 open [n] | nopool | pool [size] | sizes`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, **2 CPU**), `max_connections = 100`, Java 25 virtual thread, app cùng máy với Docker
- Mỗi "request" = lấy connection → chạy 1 câu → trả / đóng. Câu nhẹ: `SELECT name FROM customers WHERE id = ?`. Câu nặng (tốn CPU, dữ liệu trong cache): `SELECT sum(total_amount) FROM orders WHERE id BETWEEN ? AND ? + 19999`, chạy một mình 3,35 ms

## Vấn đề
Mỗi request mở connection riêng (không pool) thì vừa tốn thời gian mở (5,75 ms so với 0,30 ms), vừa làm database quá tải khi có nhiều request cùng lúc: 150 request đồng thời → **137 / 750 lỗi `53300 too many clients`**, chỉ 277 req/s. Ngược lại, pool **quá lớn** cũng chậm: pool 80 chỉ 309 req/s, mỗi câu mất 247 ms thay vì 3,7 ms.

## Triệu chứng và cách phát hiện
- Lỗi `53300 FATAL: sorry, too many clients already`; thời gian mở connection tăng vọt khi tải cao.
- Đếm connection theo trạng thái:
  ```sql
  SELECT state, count(*) FROM pg_stat_activity WHERE datname = current_database() GROUP BY 1;
  SHOW max_connections;
  ```
- Nhiều connection `active` hơn hẳn số CPU của DB → các câu chia nhau CPU, câu nào cũng chậm.
- Phía app: thời gian request = **chờ trong pool + chạy câu**. Chờ lớn → pool thiếu hoặc connection bị giữ quá lâu; chạy lớn → DB quá tải.

## Tái hiện
- `P14 open`: 200 request nối tiếp, mở mới mỗi lần vs dùng lại 1 connection.
- `P14 nopool` / `P14 pool 10`: 150 virtual thread × 5 request câu nhẹ.
- `P14 sizes`: 200 virtual thread × 20 request câu nặng, pool 2 / 5 / 20 / 80.

## Nguyên nhân
- PostgreSQL **tạo một tiến trình (process) mới** cho mỗi connection; cộng bắt tay TCP, xác thực SCRAM, trao đổi tham số → ~4,6 ms ở localhost. Câu đầu trên connection mới cũng chậm hơn (1,10 so với 0,30 ms): tiến trình mới chưa có cache thông tin bảng, câu lệnh chưa chuẩn bị sẵn.
- Không pool + nhiều request: vượt `max_connections` → từ chối ngay; request mở được thì chậm (mở 372 ms, câu 39 ms) vì hàng chục tiến trình tranh 2 CPU.
- DB chỉ chạy song song thật sự được **bằng số CPU**: pool lớn hơn không tăng số câu chạy cùng lúc, chỉ làm các câu chia nhau CPU, cộng chi phí tranh chấp (chuyển tiến trình, cache CPU, khoá nội bộ `shared_buffers` — giải thích, chưa đo riêng).

## Các giải pháp

### GP0: Mở connection mới cho mỗi request
- Số đo (nối tiếp): **5,75 ms** / request (mở 4,58 ms + câu 1,10 ms).
- Số đo (150 đồng thời): 750 request, **137 lỗi**, 2 215 ms, **277 req/s**, mỗi request chờ mở 372 ms, chạy 39,4 ms.
- Chỉ hợp: script chạy một lần, công cụ dòng lệnh.

### GP1: Dùng lại connection qua pool
`SimplePool`: mở sẵn N connection trong `ArrayBlockingQueue`; `borrow(timeout)` hết thì **chờ**; trả bằng try-with-resources, còn transaction dở thì rollback (tránh P13), connection hỏng thì thay mới.
- Số đo (nối tiếp): **0,30 ms** / request (19× nhanh hơn GP0).
- Số đo (150 đồng thời, pool 10): **0 lỗi**, 129 ms, **5 818 req/s** (~21×); chờ trong pool 15,6 ms, chạy 1,63 ms.
- Pool đẩy việc xếp hàng về **app** (rẻ) thay vì để DB chạy quá nhiều tiến trình (đắt).
- Dự án thật dùng **HikariCP** (kiểm tra connection còn sống, giới hạn tuổi, đo đạc), đặt `connectionTimeout` để báo lỗi sớm thay vì treo.

### GP2: Kích thước pool ≈ số CPU của DB
Câu nặng (3,35 ms một mình), 4 000 request:

| Pool | Thời gian | req/s | Chờ ms | Chạy ms |
|---|---|---|---|---|
| **2** | 7 355 ms | **544** | 210 | **3,66** |
| 5 | 8 476 ms | 472 | 231 | 10,57 |
| 20 | 12 432 ms | 322 | 366 | 61,49 |
| 80 | 12 943 ms | **309** | 271 | **246,83** |

- Trần lý thuyết ≈ 2 CPU / 3,35 ms ≈ 597 req/s; pool 2 đạt ~91%.
- Pool lớn: "chạy ms" tăng 67×, req/s **giảm**.
- Câu chủ yếu **chờ đĩa / mạng** thì CPU rảnh lúc chờ → pool có thể lớn hơn số CPU một chút (HikariCP gợi ý `số nhân × 2 + số ổ đĩa`, chưa thử).

### GP3: Pool ở giữa (PgBouncer) cho nhiều instance
- Tổng connection = số instance × kích thước pool, phải < `max_connections`. Nhiều instance → PgBouncer gom lại. Chưa thử.

## So sánh

| Giải pháp | Request đồng thời | Lỗi | req/s | Thời gian chạy 1 câu |
|---|---|---|---|---|
| GP0 không pool | 150 | **137 / 750** | 277 | 39,4 ms (câu nhẹ) |
| GP1 pool 10 | 150 | 0 | **5 818** | 1,63 ms (câu nhẹ) |
| GP2 pool 2 (câu nặng) | 200 | 0 | **544** | 3,66 ms |
| Pool 80 (câu nặng) | 200 | 0 | 309 | 246,83 ms |

## Chọn thế nào
- Luôn dùng pool (HikariCP) cho app chạy lâu.
- Kích thước pool ≈ số CPU của DB, cộng thêm một ít nếu câu hay chờ đĩa / mạng; **đo** req/s và thời gian chờ / chạy rồi mới chỉnh.
- Pool cạn mà DB rảnh → transaction giữ connection quá lâu (gọi API giữa transaction) → sửa code, không tăng pool.
- Nhiều instance → tính tổng connection; nhiều quá → PgBouncer.

## Bẫy và lỗi gặp phải
- p95 rất cao ở mọi cỡ pool (1,5–2,6 s) vì 200 luồng tranh nhau và `ArrayBlockingQueue` không xếp theo thứ tự đến (không fair).
- Pool lớn nhất 80 (không phải 100): chừa chỗ cho console trong `max_connections = 100`.
- Không có lỗi khi thực hành.
