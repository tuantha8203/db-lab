-- P04 GP6: BRIN cho cột tăng theo thứ tự lưu (Q4, Q5).
CREATE INDEX CONCURRENTLY orders_created_at_brin ON orders USING brin (created_at);
