# P11: Deadlock

- Code: `problems/P11_Deadlock.java` (`P11 pair [workMs]`, `P11 load naive|retry|ordered`, `P11 all`, `P11 clean`)
- Môi trường: PostgreSQL 18.7 (Docker, RAM 1 GB, 2 CPU), `deadlock_timeout` = 1 s (mặc định), `log_lock_waits = on`, `READ COMMITTED`
- Bài toán: chuyển tiền. 1 lần chuyển = 1 transaction: `UPDATE` trừ tài khoản gửi → chờ `workMs` → `UPDATE` cộng tài khoản nhận → `COMMIT`. Bảng `p11_accounts`, mỗi tài khoản 1 000

## Vấn đề
Hai transaction cùng cần nhiều dòng nhưng khoá theo **thứ tự khác nhau** (A chuyển 1→2, B chuyển 2→1): mỗi bên giữ một dòng và chờ dòng bên kia đang giữ. PostgreSQL chờ 1 s rồi huỷ một bên bằng lỗi `40P01`. Với 10 người chuyển ngẫu nhiên, 29 / 200 giao dịch thất bại và cả loạt mất **16,3 s** thay vì 0,4 s.

## Triệu chứng và cách phát hiện
- App nhận lỗi `40P01 deadlock detected` ("See server log for query details"); giao dịch chậm đúng ~1 s rồi lỗi.
- Đếm deadlock: `SELECT deadlocks FROM pg_stat_database WHERE datname = current_database();`
- Log server (`docker logs dblab-pg 2>&1 | grep -B 2 -A 12 "deadlock detected"`):
  ```
  ERROR:  deadlock detected
  DETAIL: Process 110918 waits for ShareLock on transaction 83015; blocked by process 110917.
          Process 110917 waits for ShareLock on transaction 83014; blocked by process 110918.
          Process 110918: UPDATE p11_accounts SET balance = balance + $1 WHERE id = $2
          Process 110917: UPDATE p11_accounts SET balance = balance + $1 WHERE id = $2
  CONTEXT: while updating tuple (0,1) in relation "p11_accounts"
  LOG:  process 110917 still waiting for ShareLock on transaction 83014 after 1000.120 ms
  ```
  | Dòng | Ý nghĩa |
  |---|---|
  | `[pid]` | Connection liên quan |
  | `waits for ShareLock on transaction X` | Chờ dòng bị khoá = chờ **transaction đang giữ dòng đó kết thúc** |
  | Hai dòng `waits ... blocked by ...` | Vòng chờ |
  | `tuple (0,1)` | Vị trí dòng: trang 0, vị trí 1 |
  | `Process ...: UPDATE ...` | Câu đang chạy; `$1`, `$2` không hiện giá trị (bật `log_parameter_max_length_on_error = -1` để thấy) |
  | `still waiting ... after 1000 ms` | Nhờ `log_lock_waits = on`: ghi mọi lần chờ khoá quá `deadlock_timeout` |

## Tái hiện
- `P11 pair`: A (1→2) và B (2→1) xuất phát cùng lúc, chờ 200 ms giữa 2 `UPDATE`.
- `P11 all`: 10 luồng × 20 lần chuyển ngẫu nhiên giữa 10 tài khoản, 5 ms giữa 2 `UPDATE`.

| Thời điểm | A (1→2) | B (2→1) |
|---|---|---|
| 0 ms | khoá dòng 1 | khoá dòng 2 |
| 200 ms | cần dòng 2 → **chờ B** | cần dòng 1 → **chờ A** |
| ~1 200 ms | đi tiếp, commit (1 224 ms) | bị huỷ `40P01` (1 228 ms) |

## Nguyên nhân
- `UPDATE` khoá dòng nó sửa tới khi transaction kết thúc. Khoá theo thứ tự ngược nhau → **vòng chờ**.
- PostgreSQL không kiểm tra ngay: chờ khoá quá `deadlock_timeout` (1 s) mới kiểm tra, thấy vòng thì huỷ một bên. 1 224 ms ≈ 200 ms xử lý + 1 000 ms.
- Deadlock **không làm sai dữ liệu** (bên bị huỷ rollback toàn bộ; tổng tiền vẫn 2 000 / 10 000), nhưng giao dịch thất bại và **cả hai** bên mất ~1 s; các luồng khác cần cùng tài khoản cũng xếp hàng theo.

## Các giải pháp

### GP0: Không làm gì (deadlock thì bỏ giao dịch)
- Số đo (`naive`): 171 thành công, **29 thất bại**, 29 deadlock, **16 331 ms**.

### GP1: Thử lại khi gặp `40P01`
- `40P01` → `ROLLBACK`, chờ ngẫu nhiên 1–10 ms, chạy lại (tối đa 20 lần).
- Số đo (`retry`): **200 thành công**, 0 thất bại, nhưng **36 deadlock**, **19 309 ms** (còn chậm hơn GP0).
- Ưu: không mất giao dịch. Nhược: sửa được **kết quả**, không sửa **nguyên nhân**; lần thử lại có thể deadlock tiếp, mỗi lần vẫn tốn ~1 s.
- Vẫn là **lưới an toàn bắt buộc** cho mọi chỗ có thể deadlock.

### GP2: Khoá theo một thứ tự cố định
```java
long first = Math.min(from, to);                 // luôn khoá id nhỏ trước
long second = first == from ? to : from;
move(c, first,  first == from ? -amount : amount);
move(c, second, second == from ? -amount : amount);
```
Hoặc khoá hết ngay từ đầu khi biết trước các dòng:
```sql
SELECT id FROM p11_accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE;
```
- Ai đang giữ X chỉ có thể chờ dòng có id **lớn hơn** X → mũi tên "chờ" luôn đi từ nhỏ sang lớn → không thể quay vòng.
- Số đo (`ordered`): 200 thành công, 0 thất bại, **0 deadlock**, **422 ms** (nhanh hơn GP0 ~39×, GP1 ~46×). Vẫn có chờ khoá bình thường, nhưng không còn chờ 1 s.
- Nhược: phải biết trước các dòng sẽ khoá; nhiều bảng thì phải thống nhất thứ tự bảng (vd luôn `orders` trước `order_items`) rồi mới tới id.

### GP3: Giữ transaction ngắn
- Không xử lý chậm (gọi API, chờ người dùng) giữa các lần khoá → ít cơ hội tạo vòng chờ, và mỗi lần chờ ngắn hơn. Không tự loại bỏ deadlock, đi kèm GP1 / GP2.

## So sánh

| Giải pháp | Thành công | Thất bại | Deadlock | Thời gian | Sửa tận gốc |
|---|---|---|---|---|---|
| GP0 không làm gì | 171 | 29 | 29 | 16 331 ms | không |
| GP1 thử lại `40P01` | **200** | 0 | 36 | 19 309 ms | không |
| GP2 khoá theo thứ tự | **200** | 0 | **0** | **422 ms** | **có** |

## Chọn thế nào
- Biết trước các dòng cần khoá → **GP2** (id tăng dần; nhiều bảng: thứ tự bảng cố định).
- Không biết trước (dòng thứ hai phụ thuộc kết quả câu đầu) → GP3 + GP1.
- Mọi trường hợp: vẫn có **GP1** (thử lại `40P01`, giới hạn số lần, chờ ngẫu nhiên) làm lưới an toàn.

## Bẫy và lỗi gặp phải
- Khoá ẩn cũng tham gia vòng chờ: kiểm tra FK (`FOR KEY SHARE` lên dòng cha), trigger, index `UNIQUE`.
- Một câu `UPDATE ... WHERE id IN (...)` sửa nhiều dòng **không chắc** khoá theo thứ tự id (phụ thuộc plan) → khoá trước bằng `SELECT ... ORDER BY id FOR UPDATE`.
- Hạ `deadlock_timeout` không phải cách sửa: phát hiện sớm hơn nhưng vẫn huỷ giao dịch, và tốn CPU kiểm tra với mọi lần chờ khoá bình thường.
- Không có lỗi khi thực hành.
