# P02: Index và foreign key làm ghi chậm

- Code: `problems/P02_IndexWriteCost.java` (`P02 insert [n] | order [n] | sizes | usage | duplicates | clean`; bảng nháp
  `p02_orders`, `p02_customers`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU, `shared_buffers` 256 MB), mức L

## Vấn đề

Mỗi index (và mỗi foreign key) làm **mọi lần ghi** chậm hơn: chép 1 triệu dòng vào bảng không index mất 0,7 s, có 10
index mất **12,9 s** (17,8×), WAL tăng từ 101 lên 852 MB.

## Triệu chứng và cách phát hiện

- Insert / update chậm dần khi bảng có thêm index; WAL, replica lag, backup tăng.
- Index chiếm nhiều chỗ so với dữ liệu:
  ```sql
  SELECT relname, pg_size_pretty(pg_relation_size(relid)) AS bang,
         pg_size_pretty(pg_indexes_size(relid)) AS index,
         round(100.0 * pg_indexes_size(relid) / nullif(pg_relation_size(relid), 0)) AS index_pct
  FROM pg_stat_user_tables ORDER BY pg_indexes_size(relid) DESC;
  ```
- Index không được dùng: `pg_stat_user_indexes.idx_scan = 0` sau một chu kỳ nghiệp vụ.
- Index thừa: `(a)` khi đã có `(a, b)` cùng loại.

## Tái hiện

- `P02 insert`: chép 1 triệu dòng `orders` vào bảng nháp với 0 / 3 / 6 / 10 index, đo thời gian và WAL.
- `P02 order`: COPY 500 000 khách vào bảng có / chưa có 3 index phụ.
- `P02 sizes`, `P02 usage`, `P02 duplicates`.
- `P02 usage` có ý nghĩa nhất sau P04 (đã có index phụ): trong console `SELECT pg_stat_reset();` → `P04 run after` →
  `P02 usage`.

| Số index | Thời gian | Dòng/s    | Chậm hơn  | WAL    | Index              |
|----------|-----------|-----------|-----------|--------|--------------------|
| 0        | 729 ms    | 1 371 154 | 1,0×      | 101 MB | 0                  |
| 3        | 3 557 ms  | 281 124   | 4,9×      | 311 MB | 83 MB              |
| 6        | 8 151 ms  | 122 679   | 11,2×     | 520 MB | 147 MB             |
| 10       | 12 948 ms | 77 233    | **17,8×** | 852 MB | 232 MB (3,2× bảng) |

## Nguyên nhân

**1. Ghi vào bảng thì rẻ.** Bảng (heap) không có thứ tự, dòng mới đặt vào trang cuối còn chỗ.

**2. Ghi vào index thì đắt.** Index là bản sao các khoá **luôn được sắp xếp** (cây B-tree). Mỗi khoá mới:

```
         [gốc]                    1. đi từ gốc xuống 3–4 tầng để tìm trang lá
        /     \
   [nhánh]   [nhánh]
   /  |  \
[lá][lá][lá]  ← 2. chèn khoá vào đúng vị trí trong trang lá
               3. trang đầy → tách làm đôi (page split), sửa cả trang cha
               4. ghi 1 bản ghi WAL cho thay đổi đó
```

Mỗi index thêm ~1,2 s và ~75 MB WAL cho 1 triệu dòng, gần tuyến tính.

**3. Khoá đến không theo thứ tự thì càng đắt.** Mỗi lần chèn rơi vào một trang lá khác → phải đọc nhiều trang, một trang
bị sửa đi sửa lại; index lớn hơn RAM thì phải đọc từ đĩa (P03).

**4. Foreign key cũng tốn ở mỗi dòng.** FK được cài bằng trigger nội bộ: với mỗi dòng con, PostgreSQL tra index khoá
chính của bảng cha và **khoá dòng cha** (`FOR KEY SHARE`, ghi dấu khoá vào dòng cha, sinh thêm WAL). COPY gom được việc
ghi dòng nhưng không gom được kiểm tra FK. Ở mức L:

| Bảng        | Số FK | Dòng/s khi COPY |
|-------------|-------|-----------------|
| customers   | 0     | ~549 000        |
| orders      | 1     | ~125 000        |
| order_items | 2     | ~79 000         |

**5. Index tranh RAM với dữ liệu.** Ở mức L, index = **59%** dữ liệu (1 640 / 2 797 MB). Index càng nhiều,
`shared_buffers` càng ít chỗ cho dữ liệu hay dùng.

## Các giải pháp

### GP0: Giữ mọi index, ghi bình thường

- Số đo: như bảng trên, mỗi index ~1,2 µs mỗi dòng.
- Đây là cái giá **bình thường** để đọc nhanh (P04: Q7 nhanh hơn ~5 000 lần nhờ index). Với bảng đang chạy, đây thường
  là lựa chọn đúng.

### GP1: Nạp trước, tạo index sau (chỉ khi đổ vào bảng mới / trống)

`CREATE INDEX` không chèn từng khoá mà đọc cả bảng, **sắp xếp một lần**, rồi xếp khoá vào trang lá từ trái sang phải.

|                      | Chèn từng khoá khi nạp | Dựng một lần sau khi nạp |
|----------------------|------------------------|--------------------------|
| Tìm vị trí trong cây | 1,5 triệu lần          | không cần                |
| Tách trang           | nhiều                  | không                    |
| Ghi trang            | đi ghi lại             | mỗi trang 1 lần          |
| WAL                  | 1 bản ghi / khoá       | theo trang               |

- Số đo (500 000 dòng, 3 index phụ): index có sẵn rồi COPY **4 085 ms** → COPY 978 ms + tạo 3 index 1 182 ms = **2 160
  ms** (~1,9×).
- Ưu: nhanh gần gấp đôi; index tạo ra gọn (đầy ~90%).
- Nhược: chỉ dùng được khi được chọn thứ tự: bảng mới (tách bảng, partition), nạp dữ liệu ban đầu, khôi phục backup
  (`pg_restore` tự làm vậy).

### GP2: Xoá index không dùng tới

```sql
SELECT relname, indexrelname, idx_scan, pg_size_pretty(pg_relation_size(indexrelid))
FROM pg_stat_user_indexes ORDER BY idx_scan, pg_relation_size(indexrelid) DESC;
```

- Ngay sau `SEED L` (V001, chưa reset): `customers_pkey` 10 000 001 lần, `orders_pkey` và `products_pkey` ~30 triệu lần,
  `order_items_pkey` 1 lần. Không ai truy vấn cả: đó là **kiểm tra khoá ngoại** — mỗi dòng con ghi vào, PostgreSQL tra
  khoá chính của bảng cha một lần (10 triệu đơn → `customers`, 30 triệu dòng hàng → `orders`, `products`). `idx_scan`
  lớn chưa chắc là index được truy vấn dùng.
- Số đo (sau P04, reset thống kê rồi chạy Q1–Q7): `order_items_pkey` (643 MB) và `customers_pkey` (21 MB) có
  `idx_scan = 0`, nhưng là **khoá chính → giữ**. Không có index phụ nào bằng 0.
- Xoá bằng migration riêng: `DROP INDEX CONCURRENTLY ...` (mỗi file một câu).
- Nhược / bẫy: `idx_scan = 0` chỉ đúng trong khoảng đã đo; thống kê tính riêng từng máy (truy vấn chạy trên replica
  không được đếm ở primary).

### GP3: Xoá index thừa

- B-tree `(a, b)` làm được mọi việc của `(a)` → `(a)` thừa.
- Số đo: `P02 duplicates` tìm ra 3 index thừa trên bảng nháp (~38 MB): `(created_at)` ⊂ `(created_at, status)`,
  `(status)` ⊂ `(status, created_at)`, `(customer_id)` ⊂ `(customer_id, status)` và `(customer_id, created_at)`.
- Bẫy: index một cột đôi khi nhỏ hơn nhiều nên planner vẫn chọn; kiểm tra plan của truy vấn liên quan trước khi xoá.
  Partial, biểu thức, BRIN, GIN phải xét bằng tay.

### GP4: Dùng index nhỏ hơn

- Partial index: `orders (created_at) WHERE status = 'PENDING'` = **1,8 MB** thay vì ~300 MB.
- BRIN cho cột tăng theo thời gian: **40 kB** thay vì B-tree 212 MB.
- Tránh `INCLUDE` cột lớn (thử covering index ở P04 GP3: +262 MB, chỉ nhanh hơn 0,02 ms).
- Index trên cột chữ dài tốn chỗ: `email` 39 MB so với khoá chính `bigint` 21 MB cùng bảng.

## So sánh

| Giải pháp                    | Hiệu quả                                         | Dùng khi                                                   | Không dùng khi                                       |
|------------------------------|--------------------------------------------------|------------------------------------------------------------|------------------------------------------------------|
| GP0 giữ index                | — (chi phí ~1,2 µs / dòng / index)               | Bảng đang chạy, index có truy vấn dùng                     | —                                                    |
| GP1 nạp trước, tạo index sau | 4 085 → 2 160 ms                                 | Đổ lượng lớn vào bảng mới / trống                          | Bảng đang phục vụ người dùng; import ít vào bảng lớn |
| GP2 xoá index không dùng     | bớt 1 index = bớt ~1,2 s / triệu dòng            | `idx_scan = 0` sau đủ một chu kỳ, kiểm tra cả replica      | Khoá chính, `UNIQUE`, index cột FK                   |
| GP3 xoá index thừa           | như GP2                                          | `(a)` khi đã có `(a, b)`                                   | Partial / biểu thức / khác loại                      |
| GP4 index nhỏ hơn            | 300 MB → 1,8 MB (partial), 212 MB → 40 kB (BRIN) | Truy vấn chỉ cần một phần dữ liệu; cột tăng theo thời gian | Truy vấn cần tìm chính xác trên mọi dòng             |

## Chọn thế nào

- Index là đánh đổi **đọc nhanh / ghi chậm + tốn chỗ**: chỉ tạo index khi có truy vấn cụ thể cần tới.
- Bảng ghi nhiều (log, sự kiện): giữ số index tối thiểu, ưu tiên partial / BRIN.
- Đổ lượng lớn vào bảng mới → GP1. Import ít vào bảng lớn (100 nghìn vào 10 triệu) → giữ index, vì tạo lại tốn theo **cả
  bảng**, còn cập nhật chỉ tốn theo **số dòng thêm**.
- Định kỳ xem `index_pct`, `idx_scan`, index thừa → GP2, GP3.
- **Không bỏ FK** chỉ để nạp nhanh trên bảng đang chạy. Bảng mới: có thể thêm FK sau bằng `NOT VALID` + `VALIDATE`
  (P17).

## Bẫy và lỗi gặp phải

- Không xoá khoá chính, `UNIQUE` (đang chặn trùng), index cột FK (thiếu nó thì xoá 1 dòng cha mất 1,5 s, P04).
- Không kết luận sau một lần đo ngắn; theo dõi đủ chu kỳ (có cả báo cáo cuối tháng).
- Index làm chậm cả `UPDATE` (khi sửa cột nằm trong index) và `DELETE`.
- WAL nhiều hơn → checkpoint dày hơn, backup lớn hơn, replica dễ trễ.