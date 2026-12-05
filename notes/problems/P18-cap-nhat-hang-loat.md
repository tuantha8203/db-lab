# P18: Cập nhật dữ liệu hàng loạt (backfill) trên bảng đang chạy

- Code: `problems/P18_Backfill.java` (`P18 status | single [toId] | batch [size] [sleepMs] [maxSeconds] | clean`), dùng
  `core/LoadGenerator.java`
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), `max_wal_size` 1 GB, mức L, bảng `orders` thật, tải nền 2 đọc +
  2 ghi
- Việc cần làm: điền cột `orders.shipped_at` (thêm ở V009, đang NULL): đơn `SHIPPED` / `DONE` →
  `shipped_at = created_at + 1 ngày` → **9 305 823** đơn. Tiến độ lưu ở
  `p18_progress (job, last_id, rows_done, updated_at)`

## Vấn đề

Sửa hàng triệu dòng bằng **một câu `UPDATE`** khoá mọi dòng đã sửa tới khi commit: 1,9 triệu dòng mất 64,1 s và **app
không ghi được gì suốt ~62 s** (câu chậm nhất 63,4 s), sinh 2,3 GB WAL, bảng và index phình; lỗi ở giây cuối thì
rollback toàn bộ.

## Triệu chứng và cách phát hiện

- Job / migration cập nhật dữ liệu → lệnh ghi của app kẹt hàng loạt, đọc vẫn chạy.
- `pg_stat_activity`: các câu `UPDATE` của app chờ `Lock / transactionid`, bị chặn bởi một transaction đang chạy lâu.
- WAL tăng vọt, replica lag, `n_dead_tup` tăng hàng triệu sau khi job xong.

## Tái hiện

- `P18 single` (id ≤ 2 000 000, một câu).
- `P18 batch` (lô 10 000 id, nghỉ 50 ms).
- `P18 batch 10000 50 30` (tự dừng sau 30 s) → `P18 batch` (chạy tiếp) → `P18 status`.

## Nguyên nhân

- `UPDATE` khoá từng dòng nó sửa, giữ **tới khi commit**; cả câu là 1 transaction → 1,9 triệu dòng bị khoá 64 s. Luồng
  ghi chọn đơn ngẫu nhiên, ~1/5 rơi vào vùng đang sửa → ngay giây đầu đã kẹt.
- Đọc không bị chặn (MVCC: thấy phiên bản cũ).
- Mỗi dòng sửa = 1 phiên bản mới; trang đầy → sang trang khác → không HOT → thêm mục vào **mọi index**. WAL vượt
  `max_wal_size` → checkpoint liên tục → full page image (P03).

## Các giải pháp

### GP0: Một câu `UPDATE`

```sql
UPDATE orders SET shipped_at = created_at + interval '1 day'
WHERE id <= 2000000 AND status IN ('SHIPPED', 'DONE') AND shipped_at IS NULL;
```

|              | Trước        | Sau                                            |
|--------------|--------------|------------------------------------------------|
| Dòng điền    |              | **1 896 054** trong **64,1 s** (29 560 dòng/s) |
| WAL          |              | **2 345 MB** (~1,2 kB/dòng)                    |
| Bảng / index | 896 / 517 MB | 1 063 / 709 MB                                 |
| Dòng chết    | ~92 nghìn    | **~1,99 triệu**                                |
| Ghi của app  | ~2 850/s     | **0/s suốt ~62 s**, chậm nhất **63,4 s**       |

- Ưu: nhanh nhất (~30 nghìn dòng/s).
- Hợp: bảng nhỏ / ít dòng (vài chục nghìn); bảo trì có dừng hệ thống.

### GP1: Theo lô khoảng khoá chính

```sql
-- mỗi lô 1 transaction, nghỉ 50 ms giữa các lô
UPDATE orders SET shipped_at = created_at + interval '1 day'
WHERE id > ? AND id <= ? AND status IN ('SHIPPED', 'DONE') AND shipped_at IS NULL;
COMMIT;
```

- Chia lô theo **khoảng id** (keyset, P07), không dùng `OFFSET`.
- Số đo (lần chạy đầy đủ): 7 153 611 dòng / 773 lô / **1 091 s** (6 558 dòng/s, ~4,5× chậm hơn GP0). Ghi của app không
  bị chặn kéo dài, chậm nhất **2,7 s**; lô lâu nhất 4 470 ms. Ghi/s dao động mạnh (có giây chỉ ~70–90/s) khi lô đang
  chạy tranh I/O, nhưng không giây nào kẹt kiểu GP0.
- Mỗi lô khoá ~9 300 dòng **chỉ trong lúc lô chạy** → app chờ tối đa bằng 1 lô.
- Nhược: chậm hơn nhiều; tổng WAL lớn (**24 861 MB**, ~3,5 kB/dòng — giả thuyết: phiên bản mới rơi vào chỗ trống rải rác
  sau khi autovacuum dọn → nhiều FPI, cộng WAL của tải nền trong 18 phút; chưa kiểm chứng). Cuối cùng bảng 896 → **1 134
  MB**, index 517 → **1 032 MB** (không HOT; VACUUM không thu nhỏ file).

### GP2: Theo lô + lưu tiến độ + idempotent (chạy tiếp được)

```sql
-- trong CÙNG transaction với lô
INSERT INTO p18_progress (job, last_id, rows_done) VALUES (?, ?, ?)
ON CONFLICT (job) DO UPDATE SET last_id = EXCLUDED.last_id,
    rows_done = p18_progress.rows_done + EXCLUDED.rows_done, updated_at = now();
COMMIT;
```

- Lô commit thì tiến độ commit; bị ngắt giữa lô thì cả hai rollback → không có lô nửa vời.
- Điều kiện `... AND shipped_at IS NULL` → chạy lại một lô đã làm không ghi lại dòng nào.
- Số đo: sau GP0 (tiến độ đã lưu tới id 2 000 000), lần 1 `Tiếp tục từ id > 2,000,000` → dừng ở id 2 270 000 (27 lô, 256
  158 dòng, 32,6 s); lần 2 đi tiếp → xong 773 lô, 7 153 611 dòng. Cộng cả GP0: 1 896 054 + 256 158 + 7 153 611 = 9
  305 823. `P18 status`: cần điền 9 305 823 = đã điền 9 305 823, còn lại **0**, sai **0**.

## So sánh

|                           | GP0 một câu        | GP1 / GP2 theo lô       |
|---------------------------|--------------------|-------------------------|
| Tốc độ                    | **29 560 dòng/s**  | 6 558 dòng/s            |
| Ghi của app               | **0/s suốt ~62 s** | không bị chặn kéo dài   |
| Câu ghi chậm nhất của app | **63,4 s**         | **2,7 s**               |
| WAL                       | 1,2 kB/dòng        | ~3,5 kB/dòng            |
| Bị ngắt                   | rollback tất cả    | GP2: chạy tiếp đúng chỗ |

## Chọn thế nào

- Bảng đang chạy, hàng triệu dòng → **GP2**: lô theo khoảng khoá chính, mỗi lô 1 transaction ngắn (~100–500 ms, có thể
  tự thu nhỏ lô khi chạy lâu), nghỉ giữa các lô, tiến độ lưu cùng transaction, điều kiện idempotent.
- Ít dòng hoặc có dừng hệ thống → GP0.
- **Trước khi backfill, app phải bắt đầu ghi giá trị mới cho dữ liệu mới** (ở đây: tự ghi `shipped_at` khi đơn chuyển
  sang `SHIPPED`); nếu không, dòng đổi sau khi lô đi qua sẽ bị sót (P19).
- Bước dữ liệu là **job riêng**, không nhét vào migration Flyway.

## Bẫy và lỗi gặp phải

- Theo dõi replica lag và dung lượng đĩa WAL khi chạy lâu; nghỉ dài hơn nếu replica trễ.
- Hai tiến trình chạy cùng một job → giẫm tiến độ; chỉ cho một tiến trình (advisory lock theo tên job, hoặc
  `SELECT ... FOR UPDATE` dòng tiến độ).
- Điều kiện không idempotent (`SET x = x + 1`) → chạy lại lô là sai.
- Sau backfill, index có thể gấp đôi → `REINDEX TABLE CONCURRENTLY` / `pg_repack` nếu cần gọn lại (chưa chạy).
- Không có lỗi khi thực hành.