package org.example.core;

import org.example.seed.DataGenerator;
import org.example.seed.DataGenerator.Scale;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Bộ truy vấn chuẩn Q1–Q7 (P04), chạy lại trước / sau khi thêm index để so sánh.
 * Ngay sau chữ SELECT có comment ghi mã truy vấn (Q1, Q2...) để tìm lại được trong pg_stat_statements.
 * (Không đặt comment trước SELECT: PostgreSQL 18 bỏ phần đó khi lưu câu truy vấn.)
 * Tham số phụ thuộc mức dữ liệu (S/M/L) nhưng luôn tất định.
 */
public final class Queries {

    /** Một truy vấn: mã, mô tả, câu SQL có dấu ?, và giá trị cho các dấu ?. */
    public record Query(String id, String title, String sql, Object... params) {
        public void bind(PreparedStatement ps) throws SQLException {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
        }
    }

    private Queries() {}

    private static OffsetDateTime utc(int y, int m, int d) {
        return OffsetDateTime.of(y, m, d, 0, 0, 0, 0, ZoneOffset.UTC);
    }

    /** @param nameColumn cột tên khách đang có: full_name hoặc name (xem {@link Db#customerNameColumn}). */
    public static List<Query> forScale(Scale s, String nameColumn) {
        return List.of(
                new Query("Q1", "Tìm khách theo email", """
                        SELECT /* Q1 */ id, %s, city
                        FROM customers
                        WHERE email = ?""".formatted(nameColumn),
                        "user" + (s.customers / 2) + "@example.com"),

                new Query("Q2", "20 đơn mới nhất của một khách", """
                        SELECT /* Q2 */ id, status, total_amount, created_at
                        FROM orders
                        WHERE customer_id = ?
                        ORDER BY created_at DESC
                        LIMIT 20""",
                        1000L),

                new Query("Q3", "Đơn PENDING trong 7 ngày gần nhất", """
                        SELECT /* Q3 */ id, customer_id, total_amount, created_at
                        FROM orders
                        WHERE status = 'PENDING' AND created_at >= ?
                        ORDER BY created_at DESC""",
                        DataGenerator.END.minusDays(7)),

                new Query("Q4", "Doanh thu theo tháng năm 2025", """
                        SELECT /* Q4 */ date_trunc('month', created_at) AS thang,
                               count(*) AS so_don, sum(total_amount) AS doanh_thu
                        FROM orders
                        WHERE status = 'DONE' AND created_at >= ? AND created_at < ?
                        GROUP BY 1
                        ORDER BY 1""",
                        utc(2025, 1, 1), utc(2026, 1, 1)),

                new Query("Q5", "Top 10 sản phẩm bán chạy tháng 10/2026", """
                        SELECT /* Q5 */ p.id, p.name, sum(oi.quantity) AS so_luong
                        FROM order_items oi
                        JOIN orders o ON o.id = oi.order_id
                        JOIN products p ON p.id = oi.product_id
                        WHERE o.created_at >= ? AND o.created_at < ? AND o.status <> 'CANCELLED'
                        GROUP BY p.id, p.name
                        ORDER BY so_luong DESC
                        LIMIT 10""",
                        utc(2026, 10, 1), utc(2026, 11, 1)),

                new Query("Q6", "Tìm sản phẩm theo tên", """
                        SELECT /* Q6 */ id, name, price
                        FROM products
                        WHERE name LIKE ?""",
                        "%Nova K%"),

                new Query("Q7", "Chi tiết một đơn kèm các dòng", """
                        SELECT /* Q7 */ o.id, o.status, o.total_amount, oi.product_id, p.name, oi.quantity, oi.unit_price
                        FROM orders o
                        JOIN order_items oi ON oi.order_id = o.id
                        JOIN products p ON p.id = oi.product_id
                        WHERE o.id = ?""",
                        (long) (s.orders / 2))
        );
    }
}
