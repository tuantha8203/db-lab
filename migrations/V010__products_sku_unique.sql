-- P16 GP2: file riêng, chỉ 1 câu CONCURRENTLY → Flyway tự chạy file này ngoài transaction.
CREATE UNIQUE INDEX CONCURRENTLY products_sku_key ON products (sku);
