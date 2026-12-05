-- P17 GP4 bước 2: quét dòng cũ, chỉ giữ SHARE UPDATE EXCLUSIVE (không chặn đọc / ghi). Phải ở file riêng.
ALTER TABLE orders VALIDATE CONSTRAINT orders_total_amount_nonneg;
