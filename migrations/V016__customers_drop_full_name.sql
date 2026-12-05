-- P19 CONTRACT: chỉ chạy khi KHÔNG còn app nào dùng full_name. Sau bước này không quay lại v1 được nữa.
SET LOCAL lock_timeout = '2s';

DROP TRIGGER customers_sync_name ON customers;
DROP FUNCTION customers_sync_name();
ALTER TABLE customers DROP COLUMN full_name;
