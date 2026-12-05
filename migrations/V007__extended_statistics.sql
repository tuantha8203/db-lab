-- P06 GP2, GP3: thống kê cho cột tương quan và cho biểu thức.
CREATE STATISTICS customers_country_city_stats (dependencies, ndistinct, mcv) ON country, city FROM customers;
CREATE STATISTICS orders_month_stats ON (date_trunc('month', created_at)) FROM orders;
ANALYZE customers;
ANALYZE orders;
