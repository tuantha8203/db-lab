-- P04 GP1: tìm khách theo email (Q1). Mỗi file một câu CONCURRENTLY → Flyway chạy ngoài transaction.
CREATE UNIQUE INDEX CONCURRENTLY customers_email_key ON customers (email);
