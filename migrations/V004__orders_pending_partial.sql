-- P04 GP4: đơn PENDING gần đây (Q3). Partial index chỉ chứa đơn PENDING.
CREATE INDEX CONCURRENTLY orders_pending_created_at_idx ON orders (created_at) WHERE status = 'PENDING';
