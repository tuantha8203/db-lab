# db-lab: Học database qua 19 vấn đề hay gặp ngoài thực tế

> Không học lý thuyết suông. Mỗi bài bắt đầu từ **một sự cố thật** (app chậm, dữ liệu sai, hệ thống đứng), **tái hiện
> được trên máy**, rồi đo và so sánh **nhiều cách giải** để biết khi nào dùng cách nào.

**Stack:** Java 25 (JDBC thuần, không ORM) · PostgreSQL 18 · Flyway · Docker

---

## Điểm hay của lab

- **Dữ liệu đủ lớn để thấy vấn đề thật.** 1 triệu khách, 10 triệu đơn, 30 triệu dòng hàng, sinh ra có phân bố lệch như
  thật: vài khách rất nhiều đơn, phần lớn đơn đã xong, dữ liệu trải 3 năm.
- **Máy bị giới hạn có chủ đích.** Database chỉ có 1 GB RAM và 2 CPU, nên dữ liệu không nằm gọn trong bộ nhớ và các hiện
  tượng của bảng lớn hiện ra rõ ràng.
- **Có "app" chạy song song.** Các bài về đồng thời và migration đều có tải nền đọc / ghi liên tục, nên thấy ngay app bị
  chặn bao lâu, lỗi bao nhiêu khi đổi schema.
- **Mỗi vấn đề có nhiều lời giải, đặt cạnh nhau.** Không chỉ "cách đúng", mà cả cách ngây thơ, cách nửa vời và cái giá
  của từng cách.
- **Một bài = một ghi chép + một class.** Đọc ghi chép là biết chạy lệnh nào; chạy lệnh là thấy đúng điều ghi chép nói.
- **Migration thật qua Flyway**, gồm cả những lần thất bại có chủ đích để học cách xử lý.

---

## 19 vấn đề

### Ghi dữ liệu chậm

| #   | Vấn đề                                              | Các cách giải được so sánh                                                                            | Rút ra                                                                          |
|-----|-----------------------------------------------------|-------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------|
| P01 | Ghi nhiều dòng rất chậm                             | autocommit từng dòng → gom transaction → JDBC batch → batch rewrite → `COPY`                          | Chi phí nằm ở số lần commit và số lượt đi về; `COPY` là cách nạp lớn nhanh nhất |
| P02 | Index và khoá ngoại làm ghi chậm                    | giữ index / nạp trước tạo index sau / bỏ index không dùng, index thừa / index nhỏ hơn (partial, BRIN) | Mỗi index là một khoản thuế trên mọi lần ghi; chỉ giữ index có truy vấn cần     |
| P03 | Khoá chính ngẫu nhiên làm index phình, ghi chậm dần | `bigint` / UUIDv7 / UUIDv4 / UUID lưu dạng chữ / `REINDEX`                                            | ID tăng dần giữ index gọn; UUIDv4 rải ghi khắp index. Cần UUID thì dùng v7      |

### Đọc dữ liệu chậm

| #   | Vấn đề                                             | Các cách giải được so sánh                                                                                            | Rút ra                                                                                                          |
|-----|----------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------|
| P04 | Truy vấn chậm khi bảng lớn                         | B-tree, index nhiều cột, partial, index cho khoá ngoại, BRIN                                                          | Index đúng biến quét cả bảng thành vài lần đọc trang; nhưng không cứu được truy vấn tổng hợp trên nhiều dữ liệu |
| P05 | Có index mà database không dùng                    | viết lại điều kiện / index biểu thức / đúng kiểu dữ liệu / `text_pattern_ops` / `pg_trgm` / index cho mọi vế của `OR` | Bọc cột trong hàm, sai kiểu, `LIKE '%...'`, giá trị quá phổ biến đều làm mất index                              |
| P06 | Planner đoán sai số dòng nên chọn sai cách chạy    | `ANALYZE` / `CREATE STATISTICS` / thống kê biểu thức / chỉnh `n_distinct`                                             | Plan tệ thường bắt nguồn từ thống kê sai, không phải thiếu index                                                |
| P07 | Phân trang sâu chậm và sai; đếm trên bảng lớn chậm | `OFFSET` / keyset / keyset theo cặp cột; `count(*)` / ước lượng / đếm có giới hạn                                     | Keyset nhanh đều ở mọi độ sâu và không trùng, không sót khi dữ liệu thay đổi                                    |
| P08 | Quá nhiều câu truy vấn cho một màn hình (N+1)      | vòng lặp / `JOIN` / `= ANY(?)`                                                                                        | Thời gian mất ở số lượt đi về, không phải ở database; lỗi này chỉ lộ ra khi DB ở máy khác                       |
| P09 | Bảng quá lớn, phải xoá dữ liệu cũ định kỳ          | `DELETE` + `VACUUM` / xoá theo lô / partition + `DROP` / gắn bảng cũ bằng `ATTACH`                                    | Partition để quản lý vòng đời dữ liệu (xoá tức thì, trả ổ ngay), không phải để tăng tốc truy vấn                |

### Đồng thời

| #   | Vấn đề                                  | Các cách giải được so sánh                                                             | Rút ra                                                                                                                 |
|-----|-----------------------------------------|----------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------|
| P10 | Cập nhật đồng thời bị mất (lost update) | đọc-tính-ghi / cập nhật nguyên tử / `FOR UPDATE` / optimistic version / `SERIALIZABLE` | Đọc rồi ghi lại luôn có khe hở; để database tự tính, hoặc khoá, hoặc thử lại                                           |
| P11 | Deadlock                                | thử lại khi lỗi / khoá theo thứ tự cố định                                             | Thử lại cứu được giao dịch nhưng vẫn chậm; khoá theo thứ tự thì deadlock không xảy ra                                  |
| P12 | Nhiều worker cùng lấy việc từ hàng đợi  | đọc rồi làm / `FOR UPDATE` / `SKIP LOCKED` / claim + lease / partial index             | `SKIP LOCKED` cho các worker chạy song song thật; worker chết hoặc chạy quá giờ thì việc phải làm được lần nữa an toàn |
| P13 | Transaction mở lâu làm bảng phình       | kết thúc phiên / `VACUUM` / `VACUUM FULL` / timeout                                    | Một phiên quên commit chặn dọn dẹp trên cả database; timeout là chốt chặn cuối                                         |
| P14 | Quá nhiều connection                    | không pool / pool / chọn cỡ pool / PgBouncer                                           | Pool nhỏ cỡ số CPU thường cho thông lượng cao nhất; pool to chỉ dời chỗ chờ vào trong database                         |

### Đổi schema và dữ liệu khi hệ thống đang chạy

| #   | Vấn đề                              | Các cách giải được so sánh                                                                           | Rút ra                                                                               |
|-----|-------------------------------------|------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------|
| P15 | Đổi schema làm app đứng             | `ALTER` thẳng / tránh thao tác ghi lại cả bảng / `lock_timeout` + thử lại / `SET LOCAL` trong Flyway | Lệnh "chạy tức thì" vẫn làm app đứng nếu phải xếp hàng chờ khoá sau một truy vấn dài |
| P16 | Tạo index làm chặn ghi              | `CREATE INDEX` / `CONCURRENTLY` / chạy qua Flyway                                                    | `CONCURRENTLY` không chặn nhưng có thể để lại index hỏng phải tự dọn                 |
| P17 | Thêm ràng buộc làm app đứng         | thêm thẳng / `NOT VALID` rồi `VALIDATE` / mẹo `NOT NULL` / cú pháp mới của PG 18                     | Tách "chặn dữ liệu sai mới" khỏi "kiểm tra dữ liệu cũ" để không phải khoá bảng lâu   |
| P18 | Cập nhật hàng triệu dòng (backfill) | một câu `UPDATE` / theo lô / theo lô + lưu tiến độ + idempotent                                      | Theo lô chậm hơn nhưng app không bị chặn, và bị ngắt thì chạy tiếp được đúng chỗ     |
| P19 | Đổi tên / đổi kiểu cột              | `RENAME` thẳng / expand → backfill → contract                                                        | Khi code cũ và mới chạy cùng lúc, chỉ expand/contract không làm bên nào lỗi          |

---

## Cách mỗi bài được viết

```
Vấn đề            → một câu mô tả triệu chứng
Triệu chứng       → thấy gì ở app / database, câu SQL để xác nhận
Tái hiện          → lệnh chạy trong lab
Nguyên nhân       → vì sao database cư xử như vậy
Các giải pháp     → từ cách ngây thơ tới cách đúng, mỗi cách có đo
So sánh           → đặt các cách cạnh nhau
Chọn thế nào      → dùng cách nào trong tình huống nào
Bẫy               → những lỗi dễ mắc, kể cả lỗi gặp khi làm lab
```

Ghi chép nằm ở `notes/problems/Pxx-*.md`, code tương ứng ở `src/main/java/org/example/problems/Pxx_*.java`. Kế hoạch và
thứ tự học: `notes/db-lab-plan.md`.

---

## Chạy thử

```bash
docker compose up -d
```

Trong IntelliJ, chạy `org.example.Main` (Working directory = thư mục gốc project) với tham số lần lượt:

```
DB                    kiểm tra kết nối
FLYWAY migrate 001    tạo 4 bảng, chưa có index phụ
SEED L                nạp dữ liệu (S / M / L)
P01 methods           bắt đầu bài đầu tiên
```

Một số bài cần chạy migration tới đúng bước trước (ví dụ `FLYWAY migrate 006` ở giữa P04). Mục **Tái hiện** của từng ghi
chép ghi rõ lệnh cần chạy.

## Cấu trúc

```
db-lab/
├── docker-compose.yml        PostgreSQL 18, giới hạn RAM / CPU
├── migrations/               V001 … V016 (Flyway)
├── src/main/java/org/example/
│   ├── Main.java             cửa vào: DB, FLYWAY, SEED, P01 … P19
│   ├── core/                 kết nối, đo đạc, tải nền, pool đơn giản
│   ├── seed/                 sinh dữ liệu tất định
│   ├── tools/                lệnh DB, FLYWAY
│   └── problems/             19 class, mỗi bài một class
└── notes/
    ├── db-lab-plan.md
    └── problems/             19 ghi chép, mỗi bài một file
```