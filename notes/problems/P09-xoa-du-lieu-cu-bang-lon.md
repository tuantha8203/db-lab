# P09: Bảng quá lớn, phải xoá dữ liệu cũ định kỳ

- Code: `problems/P09_Partitioning.java`
  (`P09 setup | sizes | query [runs] | delete [months] | rules | convert scan|check | clean`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), mức L
- Dữ liệu: **bản sao** 10 triệu đơn (`id, customer_id, status, total_amount, created_at`, 2023-11 → 2026-11, nằm theo
  thứ tự thời gian); bảng `orders` thật không bị đụng
    - `p09_plain`: bảng thường; PK `(id)`, index `(customer_id, created_at)`, `(created_at)`; bảng 657 MB, index 729 MB
    - `p09_part`: `PARTITION BY RANGE (created_at)`, 39 partition theo tháng (dư 2 tháng tương lai); PK
      `(id, created_at)` + 2 index giống trên; bảng 657 MB, index 817 MB

## Vấn đề

Bảng lớn dần theo thời gian và phải xoá dữ liệu quá hạn (giữ 2 năm, 1 năm…). Xoá 12 tháng cũ nhất (3,1 triệu dòng) bằng
`DELETE` + `VACUUM` mất 3,9 s, sinh **~0,8 GB WAL**, và bảng **không nhỏ đi chút nào** (1 387 → 1 387 MB).

## Triệu chứng và cách phát hiện

- Job dọn dữ liệu cũ chạy lâu, WAL / replica lag tăng vọt mỗi lần chạy, autovacuum bận rộn sau đó.
- Dung lượng bảng không giảm sau khi xoá:
  ```sql
  SELECT pg_size_pretty(pg_total_relation_size('orders')), n_live_tup, n_dead_tup
  FROM pg_stat_user_tables WHERE relname = 'orders';
  ```
- Truy vấn "theo khoảng thời gian" chậm dù có index, vì bảng quá lớn.

## Tái hiện

`P09 setup` (2 bảng cùng dữ liệu) → `P09 delete 12` → `P09 query` → `P09 rules` → `P09 convert scan` /
`P09 convert check`.

## Nguyên nhân

- `DELETE` đánh dấu từng dòng đã xoá và ghi WAL cho từng dòng; sau đó `VACUUM` dọn dòng chết khỏi heap **và cả 3
  index**, ghi thêm WAL.
- `VACUUM` chỉ đánh dấu chỗ trống để dùng lại (P13), chỉ cắt được trang trống ở **cuối** file. Dòng cũ nằm ở **đầu**
  bảng → không cắt được gì. Muốn trả ổ phải `VACUUM FULL` (khoá cả bảng).
- Trên hệ thống thật, WAL còn phải gửi sang replica và lưu vào backup.

## Các giải pháp

### GP0: `DELETE` + `VACUUM`

```sql
DELETE FROM p09_plain WHERE created_at < '2024-11-01';
VACUUM p09_plain;
```

- Số đo (3,1 triệu dòng): `DELETE` 2,3 s (WAL 371 MB) + `VACUUM` 1,6 s (WAL 409 MB); dung lượng **1 387 → 1 387 MB**.
- Nhanh ở đây vì dòng cũ nằm liền nhau và không có tải; trên bảng đang chạy, một `DELETE` lớn còn giữ khoá dòng lâu và
  sinh WAL dồn cục.
- Ưu: không đổi cấu trúc bảng; xoá được theo bất kỳ điều kiện nào.

### GP1: `DELETE` theo lô (chưa đo cho xoá)

- Cùng cách với backfill theo lô (P18): mỗi lô vài nghìn dòng, commit, nghỉ ngắn → không chặn app, WAL rải đều.
- Vẫn không trả ổ, vẫn cần VACUUM; tổng WAL không giảm.

### GP2: Partition theo thời gian + `DETACH ... CONCURRENTLY` + `DROP`

```sql
CREATE TABLE p09_part (LIKE p09_plain) PARTITION BY RANGE (created_at);
CREATE TABLE p09_part_p202311 PARTITION OF p09_part
  FOR VALUES FROM ('2023-11-01 00:00+00') TO ('2023-12-01 00:00+00');
-- ... mỗi tháng 1 partition, tạo sẵn vài tháng tới

-- xoá 1 tháng cũ
ALTER TABLE p09_part DETACH PARTITION p09_part_p202311 CONCURRENTLY;   -- không chặn query đang chạy
DROP TABLE p09_part_p202311;                                            -- xoá file, trả ổ ngay
```

- Số đo (12 partition, 3,1 triệu dòng): **0,06 s, WAL 0,59 MB**, dung lượng **1 476 → 1 017 MB** ngay lập tức, không để
  lại dòng chết.
- `DETACH ... CONCURRENTLY` không chạy trong transaction, không dùng được khi có partition DEFAULT.
- Nhược (đánh đổi khi dùng partition):

**a. Truy vấn không có khoá partition chậm hơn** (27 partition sau `delete 12`, 50 lần mỗi câu):

| Câu                                         | Bảng thường p50 | Partition p50                     | Partition quét | Buffers           |
|---------------------------------------------|-----------------|-----------------------------------|----------------|-------------------|
| Tổng 1 tháng (có khoá)                      | 44,99 ms        | 50,53 ms                          | 1              | 3 751 → **2 302** |
| 20 đơn mới nhất của 1 khách (không có khoá) | 0,79 ms         | **3,31 ms** (plan 0,07 → 0,49 ms) | **27**         | 17 → 88           |
| Tìm 1 đơn theo id (không có khoá)           | 0,07 ms         | **0,26 ms** (plan 0,05 → 0,36 ms) | **27**         | 4 → **76**        |
| Tìm theo id + tháng của đơn (có khoá)       | 0,08 ms         | 0,18 ms                           | 1              | 4 → 4             |

Có khoá partition → planner cắt bớt partition (pruning). Không có khoá → mở mọi partition (`Merge Append` 27 index; 27
lần tra PK); thời gian lập plan cũng tăng theo số partition.

"Tổng 1 tháng" đọc ít trang hơn 39% nhưng **không nhanh hơn**: nhiều khả năng cả hai bảng đều đã nằm trong cache nên
thời gian chủ yếu là CPU cộng ~280 nghìn dòng. Lần đo trước partition nhanh hơn (42,49 → 28,11 ms), có thể do cache lạnh
hơn (chưa kiểm chứng). Lợi ích chính của partition là **xoá dữ liệu cũ** (mục trên), không phải tốc độ truy vấn.

**b. Ràng buộc bị giới hạn** (`P09 rules`, chạy rồi ROLLBACK):

| Thử                                                           | Kết quả                                                                                          |
|---------------------------------------------------------------|--------------------------------------------------------------------------------------------------|
| `PRIMARY KEY (id)` trên bảng partition theo `created_at`      | ✘ `0A000` unique constraint must include all partitioning columns                               |
| Ghi đơn 2030-01-15 (chưa có partition)                        | ✘ `23514` no partition of relation found for row                                                |
| Ghi lại cùng id, khác tháng                                   | Bảng thường ✘ `23505`; bảng partition ✔ → **cùng id ở 2 partition**                            |
| `REFERENCES p09_part (id)`                                    | ✘ `42830`; phải `FOREIGN KEY (order_id, order_created_at) REFERENCES p09_part (id, created_at)` |
| Có partition DEFAULT chứa đơn 2030, rồi tạo partition 2030-01 | ✘ `23514` updated partition constraint for default partition would be violated                  |

**c. Chi phí tạo**: nạp 10,2 s (bảng thường 6,8 s); PK `(id, created_at)` 3,8 s (bảng thường PK `(id)` 5,0 s); index 817
MB (bảng thường 729 MB).

### GP3: Đưa bảng có sẵn vào partition (`ATTACH`)

Không đổi được bảng thường thành bảng partition. Cách thực tế: tạo bảng partition mới, gắn bảng cũ vào làm **1 partition
lớn**, các tháng mới là partition nhỏ; dữ liệu cũ tách dần hoặc để tới khi hết hạn.

| Cách (bảng 6,9 triệu dòng, có 1 luồng đọc song song) | Bước chặn app                                                                | Đọc chậm nhất           |
|------------------------------------------------------|------------------------------------------------------------------------------|-------------------------|
| `ATTACH PARTITION` thẳng                             | ATTACH quét cả bảng (seq scan 1) **dưới ACCESS EXCLUSIVE**, 0,47 s           | **458 ms** (1 lượt đọc) |
| `CHECK ... NOT VALID` → `VALIDATE` → `ATTACH`        | VALIDATE quét 0,44 s không chặn (41 lượt đọc); ATTACH **0,00 s, không quét** | **1 ms**                |

```sql
ALTER TABLE p09_plain ADD CONSTRAINT p09_plain_range
  CHECK (created_at IS NOT NULL AND created_at >= '2024-11-01' AND created_at < '2026-12-01') NOT VALID;
ALTER TABLE p09_plain VALIDATE CONSTRAINT p09_plain_range;
ALTER TABLE p09_conv ATTACH PARTITION p09_plain FOR VALUES FROM ('2024-11-01') TO ('2026-12-01');
```

- 0,47 s là nhỏ vì bảng nằm trong cache; bảng hàng trăm GB sẽ bị chặn nhiều phút. Cùng mẹo với P17.
- Phải tạo trước bằng `CONCURRENTLY` mọi index mà bảng cha có (nếu không ATTACH tự tạo index trong lúc giữ khoá); bảng
  cũ có PK không chứa khoá partition hoặc đang bị FK trỏ vào thì phải xử lý trước.

## So sánh

| Giải pháp               | Xoá 12 tháng (3,1 triệu dòng) | WAL        | Dung lượng           | Chi phí khác                                                                      |
|-------------------------|-------------------------------|------------|----------------------|-----------------------------------------------------------------------------------|
| GP0 `DELETE` + `VACUUM` | 3,9 s                         | 0,8 GB     | 1 387 → **1 387 MB** | —                                                                                 |
| GP1 `DELETE` theo lô    | lâu hơn, không chặn           | ~như GP0   | không giảm           | job + tiến độ                                                                     |
| GP2 partition + `DROP`  | **0,06 s**                    | **0,6 MB** | 1 476 → **1 017 MB** | Query không có khoá chậm hơn; PK / FK phải chứa khoá partition; job tạo partition |

## Chọn thế nào

- Partition để **quản lý dữ liệu** (xoá theo thời hạn, bảo trì từng phần), không phải để tăng tốc. Chỉ đáng khi bảng rất
  lớn (vài chục GB trở lên) và xoá theo đúng khoảng thời gian.
- Khoá partition = cột mà dữ liệu được **xoá** và **truy vấn** theo (thường là thời gian). Mọi câu query hay chạy phải
  có điều kiện trên khoá này.
- Giữ số partition vừa phải (theo tháng thay vì theo ngày, trừ khi dữ liệu rất lớn).
- Xoá theo khách hàng / trạng thái, hoặc xoá ít → `DELETE` (theo lô nếu nhiều).
- Chuyển bảng có sẵn → GP3 với `CHECK NOT VALID` + `VALIDATE` trước, đặt `lock_timeout` (P15).

## Bẫy và lỗi gặp phải

- PK `(id, created_at)` **không đảm bảo `id` duy nhất**; lấy `id` từ sequence / identity để không trùng trên thực tế.
  Cần UNIQUE toàn bảng trên cột không phải khoá partition → không làm được bằng bảng partition.
- Phải có job **tạo sẵn partition** cho các tháng tới (`pg_partman` hoặc cron); thiếu partition → ghi lỗi.
- Partition DEFAULT chỉ là lưới an toàn: có dòng trong DEFAULT thì không tạo được partition cho khoảng đó, và mỗi lần
  tạo partition phải quét DEFAULT.
- `Subplans Removed` = 0 khi EXPLAIN với giá trị cụ thể (cắt lúc lập plan); prepared statement generic plan thì cắt lúc
  chạy.
- Lỗi khi thực hành: bản đầu đo dung lượng `p09_plain` ra 0 MB vì `pg_partition_tree()` trả rỗng với bảng thường →
  `UNION` thêm chính bảng đó, chạy lại `setup` + `delete 12`. Cột thời gian in `07:00` vì `Db.print` in theo múi giờ +07
  của máy.