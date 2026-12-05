-- Chạy MỘT lần khi khởi tạo database (volume còn trống).
-- pg_stat_statements cần cả shared_preload_libraries (đặt trong docker-compose.yml) và CREATE EXTENSION.
CREATE EXTENSION IF NOT EXISTS pg_stat_statements;   -- thống kê từng câu truy vấn (P04, P08...)
CREATE EXTENSION IF NOT EXISTS pgstattuple;          -- độ đầy / phân mảnh index (P03)
CREATE EXTENSION IF NOT EXISTS pg_trgm;              -- index cho LIKE '%abc%' (P05)
