-- P19 bước 3a: NOT NULL kiểu PG 18, chưa kiểm tra dòng cũ (P17). Chạy SAU khi backfill xong (P19 backfill).
SET LOCAL lock_timeout = '2s';
ALTER TABLE customers ADD CONSTRAINT customers_name_not_null NOT NULL name NOT VALID;
