# db-lab — học database theo vấn đề

Java 25 + PostgreSQL 18 (Docker, 1 GB RAM, 2 CPU) + Maven + Flyway 13.12.2 + pgjdbc 42.7.10.
19 bài P01–P19; mỗi bài là **1 note + 1 class**:

| Bài | Note (`notes/problems/`) | Code (`src/main/java/org/example/problems/`) |
|---|---|---|
| P01 | `P01-*.md` | `P01_*.java` |
| … | … | … |
| P19 | `P19-*.md` | `P19_*.java` |

Kế hoạch và thứ tự học chi tiết: `notes/db-lab-plan.md`.

## Cấu trúc

```
db-lab/
├── pom.xml
├── docker-compose.yml
├── docker/init/01-extensions.sql     pg_stat_statements, pgstattuple, pg_trgm
├── migrations/V001 … V016            Flyway (đọc từ thư mục này, không nằm trong resources)
├── src/main/java/org/example/
│   ├── Main.java                     chạy: <LỆNH> [tham số]
│   ├── core/      Db, Migrate, Bench, Queries, LoadGenerator, SimplePool
│   ├── seed/      DataGenerator, Seeder
│   ├── tools/     DbInfo, FlywayCli
│   └── problems/  P01_… … P19_…
├── notes/
│   ├── db-lab-plan.md
│   └── problems/  P01-… … P19-…
└── results/                          tự sinh khi chạy (csv, plan), không commit
```

## Chuẩn bị (1 lần)

1. `docker compose up -d` (đợi healthcheck `healthy`).
2. Mở thư mục trong IntelliJ như Maven project, SDK 25.
3. Tạo Run Configuration cho `org.example.Main`, **Working directory = thư mục gốc project** (để thấy `migrations/` và ghi `results/`). Tham số chương trình là lệnh, ví dụ `DB`.
4. Chạy lần lượt:
   - `DB` — kiểm tra kết nối, version, extension.
   - `FLYWAY migrate 001` — chỉ tạo 4 bảng, chưa có index phụ.
   - `SEED L` — 1M khách, 10M đơn, ~30M dòng hàng (vài phút, vài GB). Muốn nhanh thì `SEED S` hoặc `SEED M`.

Kết nối mặc định `jdbc:postgresql://localhost:5432/lab`, user / password `lab`; đổi bằng biến môi trường `DB_URL`, `DB_USER`, `DB_PASSWORD`.

## Thứ tự học

| Bước | Trước khi làm | Bài |
|---|---|---|
| 1 | — | P01, P02, P03 |
| 2 | `P04 run before` → `FLYWAY migrate 006` → `P04 run after` → `P04 compare` | P04 |
| 3 | — | P05 |
| 4 | `FLYWAY migrate 008` | P06 |
| 5 | — | P07, P08, P09 |
| 6 | — | P10, P11, P12, P13, P14 |
| 7 | `FLYWAY migrate 009` (trong bài) | P15 |
| 8 | `FLYWAY migrate 010` (trong bài) | P16 |
| 9 | `FLYWAY migrate 012` (trong bài) | P17 |
| 10 | — | P18 |
| 11 | `FLYWAY migrate 013` … `016` (trong bài) | P19 |

Mỗi note có mục **Tái hiện** ghi đúng các lệnh cần chạy. Danh sách lệnh con của từng bài nằm ở dòng `Code:` đầu note và ở comment đầu class; gõ sai lệnh con thì class in ra các lệnh hợp lệ.

## Lệnh công cụ

| Lệnh | Việc |
|---|---|
| `DB` | Thông tin server, setting, extension, kích thước database |
| `FLYWAY migrate [version]` | Chạy migration tới `version` (bỏ trống = tới cuối) |
| `FLYWAY info \| validate \| repair \| history` | Xem / kiểm tra / sửa lịch sử migration |
| `SEED S\|M\|L` | Xoá dữ liệu 4 bảng và nạp lại (tất định, cùng seed luôn ra cùng dữ liệu) |

Bảng nháp của từng bài có tên `pNN_…`; bài nào tạo bảng nháp thì có lệnh `clean` để xoá.
