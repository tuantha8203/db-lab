# Plan bài tập: Các vấn đề hay gặp khi làm việc với database

> Java 25 thuần (JDBC) + PostgreSQL 18 · Đi từ **vấn đề** → **xử lý** · Trọng tâm: tối ưu performance và migrate
> Tài liệu lý thuyết đi kèm: *Dữ liệu được lưu & truy vấn thế nào*
> Học theo **19 bài** (P01–P19): mỗi bài = 1 file `notes/problems/Pxx-*.md` + 1 class `problems/Pxx_*.java`

---

## Thứ tự học

| Bước | Lệnh trước khi làm | Bài |
|---|---|---|
| 0 | `docker compose up -d` → `DB` → `FLYWAY migrate 001` → `SEED L` | chuẩn bị (mức L: ~8 phút, ~4 GB) |
| 1 | — | P01, P02, P03 (ghi chậm) |
| 2 | `P04 run before` → `FLYWAY migrate 006` → `P04 run after` | P04 |
| 3 | — | P05 |
| 4 | `FLYWAY migrate 008` | P06 |
| 5 | — | P07, P08, P09 |
| 6 | — | P10, P11, P12, P13, P14 (đồng thời) |
| 7 | `FLYWAY migrate 009` nằm trong bài | P15 |
| 8 | `FLYWAY migrate 010` nằm trong bài | P16 |
| 9 | `FLYWAY migrate 012` nằm trong bài | P17 |
| 10 | — (cần V009 từ P15) | P18 |
| 11 | `FLYWAY migrate 013` … `016` nằm trong bài | P19 |

Học xong, database ở mức **L**, schema version **016**.

---

## 1. Nguyên tắc

Mọi bài đi qua 5 bước:

1. **Tái hiện**: dựng lại đúng vấn đề.
2. **Đo**: lấy số liệu "trước" (thời gian p50/p95, `EXPLAIN (ANALYZE, BUFFERS)`, dung lượng, số dòng/giây...).
3. **Chẩn đoán**: đưa ra giả thuyết về nguyên nhân, kiểm chứng bằng plan và số liệu.
4. **Xử lý**: áp dụng cách sửa.
5. **Đo lại**: so sánh trước/sau, ghi khi nào **không** nên áp dụng cách sửa đó.

Chưa có số đo "trước" thì chưa sửa gì.

---

## 2. Stack và môi trường

- **Java 25 thuần**: không Spring, không ORM. Chỉ dùng JDBC.
  - `record` cho dòng dữ liệu, text block cho SQL, virtual thread để tạo tải đồng thời.
- **Dependency**: driver `org.postgresql:postgresql`, `org.flywaydb:flyway-core` và `org.flywaydb:flyway-database-postgresql` (từ Flyway 10, hỗ trợ PostgreSQL nằm ở module riêng). Dùng Flyway 13.12.2 (bản mới nhất lúc lập plan).
- **PostgreSQL 18** qua Docker Compose, bật `pg_stat_statements` và `auto_explain`.
- **Giới hạn RAM container** (ví dụ 1 GB, `shared_buffers = 256MB`). Không giới hạn thì bảng 10 triệu dòng vẫn nằm gọn trong RAM laptop và sẽ không thấy hiện tượng của dữ liệu lớn.
- **Migration**: dùng **Flyway** làm thư viện, gọi thẳng từ `main` (không cần Spring):

  ```java
  Flyway.configure()
        .dataSource(url, user, password)
        .locations("filesystem:migrations")
        .load()
        .migrate();
  ```

### Cấu trúc project

```
db-lab/
  docker-compose.yml
  pom.xml
  docker/init/       SQL chạy một lần khi khởi tạo DB (CREATE EXTENSION ...)
  migrations/        V001__init_schema.sql, V002__...
  src/main/java/org/example/
    Main.java      cửa vào duy nhất: P01–P19 (bài học), DB, FLYWAY, SEED (công cụ)
    core/          Db, Migrate (gọi Flyway), Bench, Queries, LoadGenerator, SimplePool
    seed/          DataGenerator, Seeder
    tools/         DbInfo (lệnh DB), FlywayCli (lệnh FLYWAY)
    problems/      P01_BulkWrite … P19_ExpandContract: mỗi bài học một class
  results/           CSV số đo + kết quả EXPLAIN (Pxx.csv, plans/)
  notes/
    problems/        Pxx-*.md: mỗi bài học một file, đi cặp với problems/Pxx_*.java
```

**Quy ước:**
- Package gốc là `org.example` (theo project IntelliJ). Code dùng chung nằm ở `org.example.core`.
- **Một bài học = một file ghi chép + một class**: `notes/problems/P10-lost-update.md` ↔ `org.example.problems.P10_LostUpdate`, chạy bằng `P10 ...`. Danh sách 19 bài và class tương ứng ở mục 5.
- `org.example.Main` là cửa vào duy nhất: nhận mã bài (`P01`…`P19`) hoặc công cụ (`DB`, `FLYWAY`, `SEED`) qua tham số rồi gọi `main` tương ứng.
- Bảng / index thí nghiệm đặt tên theo bài: `p10_products`, `p05_lower_email`...; bài nào tạo bảng nháp thì có lệnh `clean`.
- Migration Flyway giữ nguyên tên `V001`–`V016` (đã chạy thì không đổi tên).
- `Main` và các class dùng `public static void main(String[] args)`, không dùng cú pháp `static void main()` của Java 25, để `exec-maven-plugin` chạy được từ dòng lệnh.
- Chạy: bấm ▶ ở `Main` trong IntelliJ (đổi Program arguments, vd `P10 all`), hoặc
  `mvn -q compile exec:java -Dexec.mainClass=org.example.Main -Dexec.args="P10 all"`
- Trong `pom.xml`, giữ `groupId`/`artifactId` IntelliJ sinh ra. Dùng `maven.compiler.release=25`, thêm `exec-maven-plugin`.

---

## 3. Dữ liệu và các mức kích thước

**Schema ban đầu (V001):** `customers`, `products`, `orders`, `order_items`.
Chỉ có khoá chính và khoá ngoại, **cố ý chưa có index phụ và chưa có index cho cột khoá ngoại** (P04 thêm sau).

**Dữ liệu sinh ra bị lệch như thật:**
- Một nửa số đơn dồn về các khách có id nhỏ → vài khách có rất nhiều đơn.
- Status lệch: ~92% `DONE`, ~5% `CANCELLED`; `PENDING`, `PAID`, `SHIPPED` chỉ có ở đơn gần đây (đơn cũ hơn 4 tháng chỉ còn `DONE` / `CANCELLED`).
- Khách 1 có ~1,6% tổng số đơn; Việt Nam ~70% khách, Nhật Bản 12% (Tokyo luôn ở Nhật Bản).
- Đơn xếp theo thời gian: id tăng thì `created_at` tăng (cột tương quan 1, BRIN dùng tốt).
- Sinh tất định (`seed/DataGenerator`, seed 42): chạy lại `SEED` luôn ra cùng dữ liệu.
- `created_at` trải trong 3 năm.

| Mức | customers | orders | order_items | Dung lượng (ước tính) |
|---|---|---|---|---|
| S | 10k | 50k | 150k | vài chục MB |
| M | 100k | 1M | 3M | vài trăm MB |
| L | 1M | 10M | 30M | vài GB (cần ~10 GB ổ trống) |

Nạp dữ liệu: `SEED S|M|L` (`seed/Seeder.java`, COPY, xem P01).

### Bộ truy vấn chuẩn (dùng ở P04)

| Mã | Truy vấn |
|---|---|
| Q1 | Tìm khách theo email |
| Q2 | Đơn của một khách, mới nhất trước, mỗi trang 20 đơn |
| Q3 | Đơn `PENDING` trong 7 ngày gần nhất |
| Q4 | Doanh thu theo tháng |
| Q5 | Top 10 sản phẩm bán chạy trong tháng |
| Q6 | Tìm sản phẩm theo tên |
| Q7 | Chi tiết một đơn kèm các item |

`Bench`: chạy warm-up, sau đó chạy mỗi query N lần, ghi p50/p95, lưu `EXPLAIN (ANALYZE, BUFFERS)` vào `results/`.

---

## 4. Công cụ

| Lệnh | Class | Việc |
|---|---|---|
| `DB` | `tools/DbInfo` | Phiên bản, tham số, extension, `pg_stat_statements`, thời gian mở connection |
| `FLYWAY migrate [version] \| info \| validate \| repair \| history` | `tools/FlywayCli` + `core/Migrate` | Chạy / xem migration trong `migrations/` (Flyway 13.12.2, `transactional.lock = false`) |
| `SEED S\|M\|L` | `seed/Seeder` | Xoá và nạp lại toàn bộ dữ liệu bằng COPY (đã đo: S ~3 s · M ~40 s · L ~8 phút / ~3,7 GB) |

### Quy tắc khi dùng Flyway
- Không sửa, đổi tên, xoá file đã chạy (sửa → `validate` báo lỗi checksum). File chưa chạy thành công thì được sửa.
- Quay lui = viết migration mới (roll forward); bản Community không có undo. Thay đổi phá dữ liệu thì tách bước (P19).
- Tên file `V<số>__<mô tả>.sql`; sai tên Flyway lặng lẽ bỏ qua.
- File chạy trong transaction mà lỗi → rollback, vẫn `Pending`, chỉ cần `migrate` lại (P15).
- `CONCURRENTLY`, `VACUUM`... để riêng một file, mỗi file một câu; lỗi → `Failed` → dọn → `repair` → `migrate` (P16).
- Hai instance cùng `migrate` → advisory lock, instance sau chờ. Migration chạy lâu (> ~50 s) làm instance khác lỗi khi khởi động → chạy migrate thành bước riêng khi deploy.
- Mọi file lấy khoá mạnh trên bảng đang chạy: `SET LOCAL lock_timeout` ở đầu file (P15).

---

## 5. Ghi chép theo vấn đề (`notes/problems/Pxx-*.md`)

Ghi chép được tổ chức theo **vấn đề**: đi làm thường gặp triệu chứng trước, rồi tìm nguyên nhân, rồi chọn giữa vài giải pháp. Mỗi file là một vấn đề và đi cặp với một class `problems/Pxx_*.java`.

### Mẫu

```markdown
# Pxx: <tên vấn đề>

- Code / migration / môi trường

## Vấn đề
<một câu mô tả triệu chứng, kèm số đo>

## Triệu chứng và cách phát hiện
- Thấy gì ở app / DB; câu SQL hoặc chỉ số để xác nhận

## Tái hiện
- Lệnh chạy, dữ liệu, số đo "trước"

## Nguyên nhân

## Các giải pháp
### GP0: <cách ngây thơ>
### GP1: <tên>
- Cách làm (SQL / code ngắn) · Số đo · Ưu · Nhược

## So sánh
| Giải pháp | Số đo | Ưu | Nhược | Dùng khi |

## Chọn thế nào

## Bẫy và lỗi gặp phải
```

### 19 bài

| # | Vấn đề | Giải pháp so sánh | Code |
|---|---|---|---|
| **Ghi chậm** ||||
| P01 | Ghi nhiều dòng chậm | autocommit / 1 transaction / batch / rewrite / COPY / bảng tạm / `INSERT ... SELECT` | `P01_BulkWrite` |
| P02 | Index và FK làm ghi chậm | giữ index / nạp trước tạo sau / bỏ index không dùng, thừa / index nhỏ hơn | `P02_IndexWriteCost` |
| P03 | Khoá chính ngẫu nhiên làm index phình | bigint / UUIDv7 / UUIDv4 / text / REINDEX | `P03_IdTypes` |
| **Đọc chậm** ||||
| P04 | Truy vấn chậm khi bảng lớn vì thiếu index | B-tree / nhiều cột / covering / partial / FK / BRIN / bảng tổng hợp | `P04_MissingIndex` |
| P05 | Có index mà không dùng | viết lại điều kiện / index biểu thức / đúng kiểu / `text_pattern_ops` / `pg_trgm` / `OR` / partial | `P05_IndexNotUsed` |
| P06 | Planner đoán sai số dòng | `ANALYZE` / `CREATE STATISTICS` / thống kê biểu thức / `n_distinct` | `P06_BadEstimates` |
| P07 | Phân trang sâu chậm và sai; đếm chậm | OFFSET / keyset / keyset cặp; `count(*)` / `reltuples` / `EXPLAIN` / đếm có giới hạn | `P07_Pagination` |
| P08 | Quá nhiều câu truy vấn (N+1) | vòng lặp / JOIN / `= ANY(?)` | `P08_NPlusOne` |
| P09 | Bảng quá lớn, phải xoá dữ liệu cũ | `DELETE` + VACUUM / theo lô / partition + `DROP` / `ATTACH` | `P09_Partitioning` |
| **Đồng thời** ||||
| P10 | Lost update | atomic / pessimistic / optimistic / serializable | `P10_LostUpdate` |
| P11 | Deadlock | thử lại / khoá theo thứ tự / transaction ngắn | `P11_Deadlock` |
| P12 | Nhiều worker lấy việc | naive / `FOR UPDATE` / `SKIP LOCKED` / claim + lease / partial index | `P12_JobQueue` |
| P13 | Transaction dài làm bảng phình | kết thúc phiên / VACUUM / VACUUM FULL / timeout | `P13_Bloat` |
| P14 | Quá nhiều connection | không pool / pool / cỡ pool / PgBouncer | `P14_Connection` |
| **Migration khi đang chạy** ||||
| P15 | Đổi schema làm app đứng | `ALTER` thẳng / tránh ghi lại bảng / `lock_timeout` + thử lại / Flyway `SET LOCAL` | `P15_SchemaLock` |
| P16 | Tạo index làm chặn ghi | `CREATE INDEX` / `CONCURRENTLY` / qua Flyway | `P16_IndexOnline` |
| P17 | Thêm ràng buộc làm app đứng | thêm thẳng / `NOT VALID` + `VALIDATE` / NOT NULL PG 12–17 / PG 18 | `P17_Constraints` |
| P18 | Cập nhật dữ liệu hàng loạt | 1 câu / theo lô / theo lô chạy tiếp được | `P18_Backfill` |
| P19 | Đổi tên / đổi kiểu cột | đổi thẳng / expand–contract | `P19_ExpandContract` |

## 6. Migration

| Version | File | Bài |
|---|---|---|
| V001 | `init_schema`: 4 bảng, chỉ khoá chính + khoá ngoại | chuẩn bị |
| V002–V006 | 5 index (`CONCURRENTLY`, mỗi file một câu) | P04 |
| V007 | `extended_statistics` | P06 |
| V008 | `order_items_order_id_ndistinct` | P06 |
| V009 | `orders_add_shipped_at` (`SET LOCAL lock_timeout`) | P15 (dùng ở P18) |
| V010 | `products_sku_unique` (`CONCURRENTLY`) | P16 |
| V011, V012 | `orders_total_nonneg`: `NOT VALID` rồi `VALIDATE` | P17 |
| V013–V016 | `customers.full_name` → `name`: expand, `NOT NULL`, contract | P19 |
