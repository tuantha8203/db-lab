-- P15 GP3: chờ lock tối đa 2 s. Quá thì lỗi 55P03 → Flyway rollback file này → chạy migrate lại sau.
-- SET LOCAL: chỉ áp dụng trong transaction của file này, không ảnh hưởng các file sau.
SET LOCAL lock_timeout = '2s';
ALTER TABLE orders ADD COLUMN shipped_at timestamptz;
