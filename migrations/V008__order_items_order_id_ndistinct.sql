-- P06 GP4: mỗi đơn có vài item → số order_id khác nhau ≈ 1/3 số dòng (số âm = tỉ lệ).
ALTER TABLE order_items ALTER COLUMN order_id SET (n_distinct = -0.33);
ANALYZE order_items;
