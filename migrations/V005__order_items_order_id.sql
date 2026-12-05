-- P04 GP5: index cho cột khoá ngoại ở bảng con (Q7, xoá dòng ở bảng cha).
CREATE INDEX CONCURRENTLY order_items_order_id_idx ON order_items (order_id);
