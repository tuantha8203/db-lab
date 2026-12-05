-- P19 bước 3b: kiểm tra dòng cũ, không chặn đọc / ghi.
ALTER TABLE customers VALIDATE CONSTRAINT customers_name_not_null;
