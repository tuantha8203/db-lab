-- P17 GP4 bước 1: chỉ sửa metadata (khoá ACCESS EXCLUSIVE vài ms). Dòng MỚI / SỬA bị kiểm tra ngay, dòng cũ chưa.
SET LOCAL lock_timeout = '2s';
ALTER TABLE orders ADD CONSTRAINT orders_total_amount_nonneg CHECK (total_amount >= 0) NOT VALID;
