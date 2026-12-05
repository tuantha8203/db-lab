-- P04 GP2: đơn của một khách, mới nhất trước (Q2). Cũng là index cho khoá ngoại orders.customer_id.
CREATE INDEX CONCURRENTLY orders_customer_id_created_at_idx ON orders (customer_id, created_at);
