# P03: Khoá chính ngẫu nhiên làm index phình và ghi chậm dần

- Code: `problems/P03_IdTypes.java` (`P03 insert [n] | index | recent | reindex | clean`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, `shared_buffers` 256 MB, `max_wal_size` 1 GB)
- 4 bảng nháp chỉ khác kiểu `id`, mỗi bảng chỉ có index khoá chính, mỗi bảng 10 triệu dòng

## Vấn đề
Khoá chính ngẫu nhiên (UUIDv4, UUID lưu dạng `text`) làm index lớn hơn, đầy chỉ ~70%, và khi index vượt `shared_buffers` thì insert **tụt tốc độ** (uuid4: 286 nghìn → 63 nghìn dòng/s) và sinh WAL gấp 3–6 lần.

## Triệu chứng và cách phát hiện
- Insert nhanh lúc đầu, chậm dần khi bảng lớn; thử trên dữ liệu nhỏ thì không thấy.
- WAL nhiều bất thường, nhiều full page image:
  ```sql
  SELECT wal_records, wal_fpi, pg_size_pretty(wal_bytes) FROM pg_stat_wal;
  ```
- Index đầy thấp, phân mảnh cao (`CREATE EXTENSION pgstattuple`):
  ```sql
  SELECT avg_leaf_density, leaf_fragmentation FROM pgstatindex('p03_uuid4_pkey');
  ```
- `ORDER BY id DESC` không ra dòng mới nhất.

## Tái hiện
`P03 insert`: chèn 10 triệu dòng vào từng bảng, mỗi transaction 100 000 dòng, `CHECKPOINT` trước mỗi bảng. `P03 index` để đo index. `P03 recent`: dòng mới nhất, thời điểm trong UUIDv7, tra lại 1 000 dòng gần nhất. `P03 reindex`: GP4.

## Nguyên nhân
- **ID tăng dần** chỉ chạm trang lá ngoài cùng bên phải → vài trang luôn nằm trong RAM, tốc độ không đổi dù bảng lớn tới đâu. Trang đầy thì giữ ~90% và mở trang mới ngay sau → index đầy 90%, không phân mảnh.
- **ID ngẫu nhiên** rơi vào một trang lá bất kỳ:
  - Khi index lớn hơn `shared_buffers` (uuid4 ~6–7 triệu dòng, text ~4 triệu dòng), phần lớn lần insert cần một trang không có trong RAM → đọc từ đĩa.
  - Trang giữa đầy thì tách đôi (~50% mỗi nửa) → trung bình đầy ~70%, ~50% trang lá không nằm liền nhau.
  - **Full page image (FPI)**: lần đầu một trang bị sửa sau mỗi checkpoint, cả trang được ghi vào WAL. ID tăng dần sửa vài trang → 15–39 FPI; ID ngẫu nhiên sửa gần như mọi trang → 0,5–1,2 triệu FPI. WAL nhiều → checkpoint dày → càng nhiều FPI (vòng luẩn quẩn).
- **`text`**: mỗi khoá 40 byte thay vì 16 → index gấp ~1,9×, vượt RAM sớm hơn; so sánh theo collation chậm hơn so byte.

## Các giải pháp

### GP0: UUIDv4 (`uuid DEFAULT gen_random_uuid()`)
- Số đo: 10 triệu dòng **75,2 s**; tốc độ 286 nghìn → **63 nghìn** dòng/s từ ~7 triệu dòng; WAL **5 169 MB**, **469 173** FPI; index **385 MB**, đầy 70,4%, phân mảnh 49,8%.
- Ưu: sinh ở client không cần DB; không đoán được, không lộ số lượng hay thời điểm.
- Nhược: chậm dần khi bảng lớn; WAL lớn; dòng mới rải khắp index → tra 1 000 dòng mới nhất cần 990 lần tra, ~3 865 trang.

### GP1: UUID lưu dạng `text` / `varchar(36)` (cách sai)
- Số đo: **194,8 s**; tụt từ ~4 triệu dòng (còn ~30 nghìn dòng/s); WAL **8 977 MB**, 1 192 222 FPI; bảng 965 MB, index **732 MB** (76,7 byte / dòng).
- Không có ưu điểm nào so với kiểu `uuid`.

### GP2: `bigint GENERATED ALWAYS AS IDENTITY`
- Số đo: **17,2 s**, ~583 nghìn dòng/s **không chậm dần**; WAL 1 581 MB, 15 FPI; index **214 MB**, đầy 90%, phân mảnh 0%.
- Ưu: nhỏ nhất, nhanh nhất; `ORDER BY id DESC` = mới nhất; tra 1 000 dòng mới nhất: 1 lần tra, 7 trang.
- Nhược: phải nhờ DB cấp id; lộ số lượng và cho đoán id kế tiếp.

### GP3: UUIDv7 (`uuid DEFAULT uuidv7()`, PG 18)
48 bit đầu là thời điểm tạo (mili-giây), phần sau giữ thứ tự trong cùng mili-giây → tăng dần theo thời gian.
- Số đo: **23,3 s**, ~436–462 nghìn dòng/s không chậm dần; WAL 1 965 MB, 39 FPI; index **301 MB**, đầy 90%, phân mảnh 0%; tra 1 000 dòng mới nhất: 1 lần tra, 8 trang.
- Ưu: có lợi ích của UUID (sinh ở client, gộp nhiều nguồn) mà vẫn tăng dần.
- Nhược: chậm hơn bigint ~35% và lớn hơn 8 byte / dòng (chi phí cố định, không tăng theo kích thước bảng); **lộ thời điểm tạo** (`uuid_extract_timestamp(id)`); chỉ chắc tăng trong một phiên, nhiều máy sinh thì gần đúng theo đồng hồ.

### GP4: `REINDEX` index UUIDv4 (chữa tạm)
- Số đo: sau `REINDEX`, uuid4 còn **301 MB**, đầy 90%, phân mảnh 0% (giống hệt uuid7).
- Nhược: các insert sau đó lại tách trang gần như ngay lập tức, về ~70%. `REINDEX` thường chặn ghi; production dùng `REINDEX INDEX CONCURRENTLY`.

## So sánh

| Kiểu `id` | 10 triệu dòng | Tốc độ cuối (dòng/s) | WAL | FPI | Index | Đầy / phân mảnh | Tra 1 000 dòng mới nhất |
|---|---|---|---|---|---|---|---|
| bigint | **17,2 s** | 557 574 | 1 581 MB | 15 | **214 MB** | 90% / 0% | 7 trang |
| UUIDv7 | 23,3 s | 461 655 | 1 965 MB | 39 | 301 MB | 90% / 0% | 8 trang |
| UUIDv4 | 75,2 s | **63 307** | 5 169 MB | 469 173 | 385 MB | 70% / 50% | ~3 865 trang |
| text | **194,8 s** | **29 911** | 8 977 MB | 1 192 222 | **732 MB** | 69% / 50% | — |

## Chọn thế nào
- Mặc định: **`bigint GENERATED ALWAYS AS IDENTITY`**.
- Cần UUID (sinh ở client, gộp dữ liệu nhiều nguồn, không lộ số lượng): **UUIDv7**, không dùng UUIDv4 làm khoá chính.
- Cần id công khai không đoán được (URL, token) và không lộ thời điểm: giữ khoá chính tăng dần, thêm **một cột riêng** ngẫu nhiên cho phần công khai.
- Không bao giờ lưu UUID dạng `text` / `varchar`; JDBC đọc ghi thẳng `java.util.UUID`.

## Bẫy và lỗi gặp phải
- ID ngẫu nhiên chỉ đau khi index **lớn hơn bộ nhớ đệm**: thử trên bảng nhỏ sẽ không thấy (uuid4 1–6 triệu dòng đầu vẫn 224–286 nghìn dòng/s).
- WAL gấp 3–6 lần còn phải gửi sang replica và lưu vào backup.
- `created_at DEFAULT now()` là giờ **bắt đầu transaction**, `uuidv7()` lấy giờ lúc sinh → trong transaction dài, hai giá trị lệch nhau (~200 ms với 100 000 dòng).
- Lỗi khi thực hành: `round(double precision, integer) does not exist` (`reltuples` kiểu `real`) → ép `::numeric`, và `ANALYZE` trước (bảng chưa ANALYZE có `reltuples = -1`).
