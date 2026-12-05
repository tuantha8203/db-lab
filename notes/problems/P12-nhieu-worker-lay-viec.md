# P12: Nhiều worker cùng lấy việc từ một bảng hàng đợi

- Code: `problems/P12_JobQueue.java` (`P12 run <cách> [workers] [jobs] [workMs] | all | scale | crash lock|claim|slow | backlog [doneRows] [n] | clean`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU)
- Bảng `p12_jobs (id identity PK, payload, status pending|running|done, attempts, locked_by, locked_until, created_at, done_at)`
- Giả lập: mỗi worker 1 virtual thread + 1 connection; xử lý 1 job = ngủ 20 ms (gọi API, gửi mail…) rồi ghi 1 dòng vào `p12_log`. Log nhiều hơn số job = có job bị xử lý trùng

## Vấn đề
Nhiều worker cùng lấy job từ một bảng: đọc rồi mới đánh dấu thì **lấy trùng** (1 000 job bị xử lý 1 724 lần); khoá bằng `FOR UPDATE` thì hết trùng nhưng mọi worker **xếp hàng** chờ dòng đầu tiên (8 worker chậm như 1: 21,4 s); worker chết giữa chừng thì job có thể **kẹt** hoặc bị **xử lý 2 lần**; bảng lớn dần thì lấy job **chậm dần** (88 ms / job).

## Triệu chứng và cách phát hiện
- Email / thông báo gửi 2 lần; số lần xử lý > số job.
- Thêm worker mà throughput không tăng; `pg_stat_activity` nhiều phiên chờ `Lock` / `transactionid` hoặc `tuple` trên bảng job.
- Job nằm mãi ở `running`; job có `attempts` cao.
- Câu lấy job có `Rows Removed by Filter` lớn trong plan; bảng job có rất nhiều dòng `done`.

## Tái hiện
- `P12 all`: 8 worker, 1 000 job, 20 ms / job (lý tưởng 1 000 × 20 / 8 = 2,50 s), lần lượt 4 cách.
- `P12 run naive|forupdate|skiplocked|claim [workers] [jobs] [workMs]`: chạy riêng 1 cách.
- `P12 scale`: `skiplocked` với 1 → 32 worker.
- `P12 crash lock | claim | slow`: worker chết / chạy quá lease.
- `P12 backlog`: 1 triệu job `done` + 1 000 job pending.

## Nguyên nhân
- **Lấy trùng**: `SELECT ... WHERE status = 'pending' ORDER BY id LIMIT 1` không khoá gì; nhiều worker đọc cùng lúc thì cùng thấy một id (race đọc → ghi, như P10). Worker xuất phát cùng lúc, cùng nhịp 20 ms → thường xuyên chụp cùng job.
- **Xếp hàng**: `FOR UPDATE` → mọi worker cùng muốn dòng pending đầu tiên; một người giữ khoá, 7 người chờ. Khi người giữ commit, người chờ kiểm tra lại, thấy `done`, chuyển sang dòng 2 rồi lại xếp hàng.
- **Worker chết**: việc xử lý (gửi mail, gọi API) xảy ra **ngoài transaction** → có thể chạy 2 lần (làm xong việc rồi chết trước commit, hoặc chạy quá lease). Hàng đợi chỉ đảm bảo **ít nhất 1 lần** (at-least-once).
- **Bảng lớn dần**: câu lấy job đi theo PK từ id nhỏ nhất, lướt qua mọi job đã xong rồi mới tới job pending.

## Các giải pháp: lấy job

### GP0: Đọc rồi mới đánh dấu (`naive`)
```sql
SELECT id FROM p12_jobs WHERE status = 'pending' ORDER BY id LIMIT 1;
UPDATE p12_jobs SET status = 'running', locked_by = ? WHERE id = ?;
```
- Số đo: 4,81 s, **1 724 lần xử lý, 724 trùng**.
- Sửa kiểu P10 (`UPDATE ... WHERE id = ? AND status = 'pending'`, kiểm tra số dòng) thì hết trùng nhưng các worker vẫn tranh nhau một dòng và thử lại liên tục.

### GP1: `SELECT ... FOR UPDATE`, giữ khoá suốt lúc xử lý
- Số đo: **21,43 s** (≈ 1 000 × 20 ms, lần lượt từng job), 47 job/s, 0 trùng; chia rất lệch (w2 = 0 job, w8 = 233).
- Không có lần "lấy rỗng": trong plan `LockRows` nằm dưới `Limit`, dòng kiểm tra lại không khớp thì bị bỏ và đọc tiếp dòng kế.

### GP2: `FOR UPDATE SKIP LOCKED`, giữ khoá trong transaction
```sql
BEGIN;
SELECT id FROM p12_jobs WHERE status = 'pending' ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED;
-- xử lý (đang giữ khoá)
UPDATE p12_jobs SET status = 'done', done_at = now() WHERE id = ?;
COMMIT;
```
- Dòng đang bị khoá thì **bỏ qua**, lấy dòng chưa ai khoá → không worker nào chờ.
- Số đo: **2,70 s** (lý tưởng 2,50 s), 371 job/s, 0 trùng, đúng 125 job / worker.
- Tăng worker (`scale`, 400 job): 1 / 2 / 4 / 8 / 16 / 32 worker = 46 / 93 / 186 / 365 / 729 / **1 361** job/s, gần tuyến tính vì việc xử lý nằm **ngoài** DB (khác P14, nơi việc nằm trong DB nên giới hạn ở số CPU).
- Worker chết (`crash lock`): connection mất → server rollback, nhả khoá → job về hàng đợi **ngay** (w2 lấy lại lúc t = 0,5 s).
- Nhược: mỗi job đang chạy chiếm 1 connection + 1 transaction mở (bloat P13, nới `idle_in_transaction_session_timeout`); không đếm được số lần thử (`attempts` = 0) → job làm worker sập liên tục sẽ được lấy lại mãi. Chỉ hợp job ngắn (vài giây).

### GP3: Claim + lease (transaction ngắn, xử lý ngoài transaction)
```sql
UPDATE p12_jobs
SET status = 'running', locked_by = ?, locked_until = now() + ? * interval '1 second', attempts = attempts + 1
WHERE id = (SELECT id FROM p12_jobs
            WHERE status = 'pending' OR (status = 'running' AND locked_until < now())
            ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED)
RETURNING id, attempts;                                   -- commit ngay
-- xử lý ngoài transaction, rồi báo xong (chỉ được chấp nhận nếu vẫn là người giữ):
UPDATE p12_jobs SET status = 'done', done_at = now(), locked_until = NULL
WHERE id = ? AND locked_by = ? AND status = 'running';
```
- Số đo: **2,82 s**, 355 job/s, 0 trùng, 125 job / worker (thêm 1 lần commit mỗi job).
- Worker chết (`crash claim`, lease 3 s): job 1 nằm `running` tới khi lease hết; w2 làm job 2–5 ngay, lấy lại job 1 lúc **t = 3,2 s** (`attempts` = 2).
- Worker chạy quá lease (`crash slow`, lease 3 s, việc 5 s): t = 3,1 s w2 lấy lại và làm xong job 1; t = 5,1 s w1 báo xong → **bị từ chối** (`locked_by` đã là w2). Bảng job vẫn đúng, nhưng job 1 **bị xử lý 2 lần** (log: w2, w1).
- Ưu: transaction ngắn, đếm được `attempts`, hợp job dài. Nhược: DB không biết worker chết → chỉ lấy lại khi lease hết; lease ngắn thì cắt ngang job đang chạy bình thường, lease dài thì job kẹt lâu.

## Các giải pháp: bảng job lớn dần

### GP4: Partial index cho trạng thái chờ
```sql
CREATE INDEX p12_jobs_pending_idx ON p12_jobs (id) WHERE status = 'pending';
```

| | Chỉ PK | Partial index |
|---|---|---|
| Plan | Index Scan PK, `Rows Removed by Filter: 1000000`, 11 069 buffers | Index Scan partial, 4 buffers |
| Execution Time | 90 ms | **0,058 ms** |
| Lấy + đánh dấu xong 1 job (p50) | **87,94 ms** | **0,61 ms** (~144×) |
| Kích thước | PK 21 MB | **40 kB** |

- Có nhiều trạng thái chờ / ưu tiên thì index theo đúng câu lấy job, vd `(priority DESC, run_at) WHERE status = 'pending'`.

### GP5: Dọn job đã xong
- Mỗi lần đổi `status` là `UPDATE` không HOT (cột trong điều kiện index) → dòng chết trong bảng và index; để autovacuum chạy thường xuyên.
- Xoá / chuyển job đã xong định kỳ: `DELETE` theo lô (P18) hoặc partition theo thời gian rồi `DROP` (P09).

## So sánh

| Cách lấy job (8 worker, 1 000 job) | Thời gian | job/s | Trùng | Worker chết | Đếm số lần thử |
|---|---|---|---|---|---|
| GP0 naive | 4,81 s | — | **724** | — | — |
| GP1 `FOR UPDATE` | **21,43 s** | 47 | 0 | job trả về ngay | không |
| GP2 `SKIP LOCKED` (giữ khoá) | **2,70 s** | 371 | 0 | job trả về **ngay** | không |
| GP3 claim + lease | 2,82 s | 355 | 0 | job kẹt tới **hết lease** | **có** |

## Chọn thế nào
- Lấy job luôn bằng `FOR UPDATE SKIP LOCKED` (GP2 hoặc GP3), không đọc rồi mới đánh dấu, không `FOR UPDATE` trơn.
- Job ngắn, cần nhả job ngay khi worker chết → GP2. Job dài, cần đếm số lần thử → GP3 + heartbeat gia hạn lease (`UPDATE ... SET locked_until = now() + lease WHERE id = ? AND locked_by = ?`) + giới hạn `attempts` (quá N lần → `failed` / dead letter).
- **Job phải xử lý trùng được an toàn (idempotent)**: idempotency key khi gọi API, `INSERT ... ON CONFLICT DO NOTHING`, kiểm tra "đã gửi chưa". Câu báo xong kiểm tra `locked_by`.
- Bảng job → partial index trên trạng thái chờ (GP4) + dọn job đã xong (GP5).
- Hàng đợi bằng bảng DB hợp khi đã có PostgreSQL, vài trăm tới vài nghìn job/s, và cần ghi job cùng transaction với dữ liệu nghiệp vụ. Lượng job rất lớn hoặc cần phát cho nhiều bên nhận → hệ thống hàng đợi chuyên dụng.

## Bẫy và lỗi gặp phải
- `SKIP LOCKED` **không giữ thứ tự**: các job chạy chồng nhau, xong không theo thứ tự id. Job cần thứ tự → gom theo khoá (mỗi khách 1 worker).
- `SKIP LOCKED` không dùng cho câu đọc báo cáo: cố ý bỏ qua dòng đang bị khoá nên kết quả thiếu.
- Với GP2, mỗi worker giữ 1 connection: 32 worker = 32 connection (`max_connections` = 100).
- Không có lỗi khi thực hành; cách giữ khoá không đếm `attempts` (luôn 0) chính là điểm yếu ở trên.
