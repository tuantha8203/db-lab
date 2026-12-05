# P13: Transaction mở lâu làm bảng phình (bloat)

- Code: `problems/P13_Bloat.java` (`P13 run none|idle|timeout [seconds]`, `P13 all`, `P13 clean`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), autovacuum mặc định
- Bảng nháp `p13_counters (id PK, value)` **100 dòng**; tải: 4 luồng
  `UPDATE ... SET value = value + 1 WHERE id = <ngẫu nhiên>` liên tục 40 s, mỗi câu tự commit
  (`synchronous_commit = off`)

## Vấn đề

Chỉ **một** phiên `BEGIN` rồi quên commit cũng chặn việc dọn dòng chết trên mọi bảng của database: trong 40 s, bảng 100
dòng phình từ 0,05 MB lên **4,76 MB** (~95×), index phình, và UPDATE chậm **~16×**.

## Triệu chứng và cách phát hiện

- Bảng / index lớn dần dù số dòng không đổi; truy vấn chậm dần; autovacuum chạy mà không dọn được gì.
- Ba dấu hiệu khớp nhau:
  ```sql
  -- 1. Transaction mở lâu nhất
  SELECT pid, usename, application_name, state, now() - xact_start AS mo_bao_lau, backend_xmin, left(query, 60)
  FROM pg_stat_activity WHERE xact_start IS NOT NULL ORDER BY xact_start LIMIT 5;
  -- 2. Bảng nhiều dòng chết
  SELECT relname, n_live_tup, n_dead_tup, last_autovacuum, autovacuum_count
  FROM pg_stat_user_tables ORDER BY n_dead_tup DESC LIMIT 10;
  -- 3. VACUUM có bị chặn không
  VACUUM (VERBOSE) p13_counters;
  ```
  Khi thực hành: phiên `idle in transaction` mở 40 s, `backend_xmin 1882999` đứng yên; `n_dead_tup` 110 834 trên 100
  dòng sống; VACUUM báo `112218 are dead but not yet removable`, `removable cutoff: 1882999` = **đúng** `backend_xmin`
  của phiên kia.

## Tái hiện

`P13 run none` (đối chứng), `P13 run idle` (một phiên giữ transaction):

```sql
BEGIN ISOLATION LEVEL REPEATABLE READ;
SELECT value FROM p13_counters WHERE id = 1;
-- không COMMIT / ROLLBACK
```

|                              | Không có phiên giữ      | Có phiên giữ 40 s                                                    |
|------------------------------|-------------------------|----------------------------------------------------------------------|
| UPDATE trong 40 s            | 1 843 869 (~46 nghìn/s) | 112 218 (~2,8 nghìn/s, **~16× chậm hơn**; tụt dần 7,6 → 1,5 nghìn/s) |
| Bảng                         | 0,05 MB (7 trang)       | **4,76 MB** (609 trang)                                              |
| Index                        | 0,02 MB                 | 0,18 MB                                                              |
| HOT                          | 100%                    | 80,6%                                                                |
| `SELECT sum(value)` 100 dòng | ~0,2–0,4 ms             | ~1,0–1,9 ms                                                          |

## Nguyên nhân

- `UPDATE` không sửa đè: tạo **phiên bản mới**, phiên bản cũ thành **dòng chết** (MVCC).
- Dòng chết chỉ được dọn khi **không còn transaction nào có thể cần thấy nó**. Mốc là transaction cũ nhất còn mở
  (`backend_xmin`, trong VACUUM là `removable cutoff`).
- Bình thường **page pruning** + **HOT update** dọn ngay trong trang → 1,8 triệu UPDATE mà bảng chỉ 7 trang.
- Phiên quên commit giữ mốc đứng yên → không gì dọn được → trang đầy → phiên bản mới sang trang khác → mất HOT (~20%
  UPDATE) → **index cũng phình**. Mỗi dòng có ~1 100 phiên bản cũ; tìm phiên bản sống phải đi qua chuỗi dài (giả thuyết
  cho việc UPDATE chậm ~16×, chưa kiểm chứng riêng).
- Phiên giữ mốc chặn dọn trên **mọi bảng**, không chỉ bảng nó đọc.

## Các giải pháp

### GP1: Kết thúc phiên giữ mốc

- Sửa code (luôn commit / rollback ở `finally`, không gọi API hay chờ người dùng khi đang mở transaction); trên
  production tìm và `SELECT pg_terminate_backend(pid);` (chắc chắn đó là phiên lỗi, không phải batch quan trọng).
- Đây là bước bắt buộc trước mọi cách dọn khác.

### GP2: `VACUUM` (thường)

- Số đo: sau `ROLLBACK` + `VACUUM`: **112 218 removed**, `sum` 1,60 → 0,26 ms, nhưng bảng vẫn **4,76 MB**
  (`0 removed, 609 remain`).
- Dọn hết dòng chết, đánh dấu chỗ trống để dùng lại; chỉ cắt được trang rỗng ở cuối file → **không trả dung lượng**.
  Không chặn đọc / ghi.
- Đủ khi bảng sẽ lại đầy tới cỡ đó (chỗ trống được dùng lại).

### GP3: `VACUUM FULL` (hoặc `pg_repack`)

- Số đo: `VACUUM FULL` (3 ms ở bảng nhỏ) → **0,01 MB**, `sum` 0,13 ms.
- Viết lại cả bảng, giữ `ACCESS EXCLUSIVE` (chặn cả đọc lẫn ghi) suốt lúc chạy → bảng vài GB = nhiều phút ngừng.
  Production dùng `pg_repack` (viết lại mà không chặn lâu).

### GP4: `idle_in_transaction_session_timeout` (chốt chặn phía DB)

```sql
ALTER ROLE app_user SET idle_in_transaction_session_timeout = '1min';   -- hoặc ALTER DATABASE ...
```

- Số đo (`P13 run timeout`, đặt 10 s): giây 10 server ngắt phiên → bảng **dừng ở 6,38 MB** (chỗ trống được dùng lại,
  không lớn thêm), HOT lên 98%, UPDATE hồi lên ~52 nghìn/s; 40 s: 1 712 778 UPDATE. Bảng dừng ở mức cao hơn kịch bản
  idle vì 10 s đầu lần này chạy được 150 nghìn UPDATE (kịch bản idle: 55 nghìn); timeout không thu nhỏ bảng, chỉ chặn
  không cho lớn thêm.
- App dùng lại connection đó nhận `FATAL: terminating connection due to idle-in-transaction timeout` → transaction
  rollback, connection đóng → pool phải loại connection hỏng.
- Chỉ áp dụng khi phiên **đứng yên** trong transaction.

### GP5: `statement_timeout` / `transaction_timeout`

- Transaction **đang chạy** lâu (báo cáo nặng, batch dài) cũng giữ mốc y hệt → giới hạn 1 câu (`statement_timeout`) và
  cả transaction (`transaction_timeout`, PG 17+). Chưa đo trong lab.

## So sánh

| Giải pháp                           | Bảng sau                          | Chặn app              | Ghi chú                  |
|-------------------------------------|-----------------------------------|-----------------------|--------------------------|
| (để phiên mở 40 s)                  | 4,76 MB                           | —                     | UPDATE chậm ~16×         |
| GP1 + GP2 kết thúc phiên + `VACUUM` | 4,76 MB (chỗ trống dùng lại)      | không                 | dọn 112 218 dòng chết    |
| GP1 + GP3 `VACUUM FULL`             | **0,01 MB**                       | **có**, suốt lúc chạy | `pg_repack` nếu bảng lớn |
| GP4 timeout 10 s                    | **6,38 MB** (dừng lại từ giây 10) | không                 | ngắt phiên lỗi tự động   |

## Chọn thế nào

- Phòng: code luôn đóng transaction; đặt **GP4** (vài chục giây – vài phút) cho user của app, kèm **GP5** cho
  transaction chạy lâu.
- Khi đã phình: GP1 → GP2. Chỉ thu nhỏ (GP3 / `pg_repack`) khi bảng không còn lớn lại tới cỡ đó và cần trả ổ.

## Bẫy và lỗi gặp phải

- Timeout quá ngắn cắt nhầm transaction hợp lệ đang chờ app giữa các câu.
- Ngoài transaction mở lâu, mốc dọn còn bị giữ bởi: replication slot không ai đọc, prepared transaction
  (`pg_prepared_xacts`), replica bật `hot_standby_feedback` đang chạy truy vấn dài (chưa thử trong lab).
- Lỗi khi thực hành: lần đầu chương trình treo vì truyền **nano-giây** vào `Thread.sleep` (ngủ ~58 ngày) → chia cho 1
  000 000. Nhãn "phiên giữ transaction vẫn đang mở" in sai ở kịch bản timeout (phiên đã bị ngắt từ giây 10) → sửa: kiểm
  tra `pg_stat_activity` trước khi in.