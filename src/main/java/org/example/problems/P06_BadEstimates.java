package org.example.problems;

import org.example.core.Db;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * P06: planner đoán sai số dòng nên chọn sai cách chạy.
 * Database đã có V007 (CREATE STATISTICS) và V008 (n_distinct). Để thấy "trước khi sửa", các lệnh correlated,
 * expression, ndistinct tạm bỏ phần sửa trong một transaction, ANALYZE lại, EXPLAIN, rồi ROLLBACK
 * (thống kê là dữ liệu catalog nên rollback được) → database trở lại như cũ.
 * Lệnh:
 *   stale        thống kê cũ sau một lần nạp lớn: bảng nháp p06_orders (tắt autovacuum), trước / sau ANALYZE
 *   correlated   hai cột tương quan country, city: không có / có CREATE STATISTICS
 *   expression   Q4 nhóm theo date_trunc('month', created_at): không có / có thống kê trên biểu thức
 *   ndistinct    n_distinct(order_items.order_id) đoán thấp → JOIN chọn sai: không có / có SET (n_distinct)
 * Ví dụ Program arguments: "P06 stale", "P06 correlated", "P06 expression", "P06 ndistinct"
 */
public class P06_BadEstimates {

    private static final String Q_CORR_REAL = "SELECT count(*) FROM customers WHERE country = 'Nhật Bản' AND city = 'Tokyo'";
    private static final String Q_CORR_FAKE = "SELECT count(*) FROM customers WHERE country = 'Việt Nam' AND city = 'Tokyo'";
    private static final String Q_CORR_GROUP = "SELECT country, city, count(*) FROM customers GROUP BY country, city";

    private static final String Q4 = """
            SELECT date_trunc('month', created_at) AS thang, count(*) AS so_don, sum(total_amount) AS doanh_thu
            FROM orders
            WHERE status = 'DONE' AND created_at >= '2025-01-01 00:00+00' AND created_at < '2026-01-01 00:00+00'
            GROUP BY 1 ORDER BY 1""";

    private static final String Q_JOIN = """
            SELECT o.id, o.status, o.total_amount, o.created_at, oi.product_id, p.name, oi.quantity, oi.unit_price
            FROM (SELECT id, status, total_amount, created_at FROM orders WHERE customer_id = 1
                  ORDER BY created_at DESC, id DESC LIMIT 50) o
            JOIN order_items oi ON oi.order_id = o.id
            JOIN products p ON p.id = oi.product_id
            ORDER BY o.created_at DESC, o.id DESC, oi.id""";

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "stale";
        try (Connection c = Db.connect()) {
            exec(c, "SET TIME ZONE 'UTC'");     // date_trunc theo UTC (app +07 sẽ ra 13 nhóm thay vì 12)
            switch (cmd) {
                case "stale" -> stale(c);
                case "correlated" -> correlated(c);
                case "expression" -> expression(c);
                case "ndistinct" -> ndistinct(c);
                default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (stale | correlated | expression | ndistinct)");
            }
        }
    }

    // ================= GP1: thống kê cũ → ANALYZE =================

    static void stale(Connection c) throws SQLException {
        String q = """
                SELECT c.city, count(*)
                FROM p06_orders o JOIN customers c ON c.id = o.customer_id
                WHERE o.status = 'PENDING'
                GROUP BY c.city""";
        run(c, "DROP TABLE IF EXISTS p06_orders");
        run(c, "CREATE TABLE p06_orders (LIKE orders INCLUDING DEFAULTS) WITH (autovacuum_enabled = off)");
        run(c, "INSERT INTO p06_orders SELECT * FROM orders WHERE id <= 3000000");   // dữ liệu cũ, không có PENDING
        run(c, "ANALYZE p06_orders");
        run(c, "INSERT INTO p06_orders SELECT * FROM orders WHERE id > 9000000");    // 1 triệu đơn gần đây, có PENDING
        Db.print(c, """
                SELECT n_live_tup, n_mod_since_analyze, last_analyze, last_autoanalyze
                FROM pg_stat_user_tables WHERE relname = 'p06_orders'""");

        title("Trước ANALYZE (thống kê của lần nạp đầu: không có PENDING)");
        explain(c, q);
        run(c, "ANALYZE p06_orders");
        title("Sau ANALYZE");
        explain(c, q);
        run(c, "DROP TABLE p06_orders");
    }

    // ================= GP2: cột tương quan → CREATE STATISTICS =================

    static void correlated(Connection c) throws SQLException {
        c.setAutoCommit(false);
        try {
            run(c, "DROP STATISTICS IF EXISTS customers_country_city_stats");
            run(c, "ANALYZE customers");
            title("Không có CREATE STATISTICS (tạm bỏ trong transaction)");
            explainAll(c, Q_CORR_REAL, Q_CORR_FAKE, Q_CORR_GROUP);
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        title("Có CREATE STATISTICS customers_country_city_stats (dependencies, ndistinct, mcv) từ V007");
        Db.print(c, "SELECT dependencies, n_distinct FROM pg_stats_ext WHERE statistics_name = 'customers_country_city_stats'");
        explainAll(c, Q_CORR_REAL, Q_CORR_FAKE, Q_CORR_GROUP);
    }

    // ================= GP3: biểu thức → CREATE STATISTICS ON (expr) =================

    static void expression(Connection c) throws SQLException {
        c.setAutoCommit(false);
        try {
            run(c, "DROP STATISTICS IF EXISTS orders_month_stats");
            run(c, "ANALYZE orders");
            title("Q4 khi không có thống kê trên date_trunc('month', created_at) (tạm bỏ trong transaction)");
            explain(c, Q4);
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        title("Q4 khi có CREATE STATISTICS orders_month_stats (V007)");
        explain(c, Q4);
    }

    // ================= GP4: n_distinct đoán thấp → SET (n_distinct) =================

    static void ndistinct(Connection c) throws SQLException {
        String nd = """
                SELECT n_distinct,
                       (SELECT reltuples::bigint FROM pg_class WHERE oid = 'order_items'::regclass) AS so_dong
                FROM pg_stats WHERE tablename = 'order_items' AND attname = 'order_id'""";
        c.setAutoCommit(false);
        try {
            run(c, "ALTER TABLE order_items ALTER COLUMN order_id RESET (n_distinct)");
            run(c, "ANALYZE order_items");
            title("Không có SET (n_distinct) (tạm bỏ trong transaction): ANALYZE tự đoán từ mẫu ~30 000 dòng");
            Db.print(c, nd);
            explain(c, Q_JOIN);
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
        title("Có SET (n_distinct = -0.33) từ V008");
        Db.print(c, nd);
        explain(c, Q_JOIN);
    }

    // ================= tiện ích =================

    private static void title(String s) {
        System.out.println("== " + s);
    }

    private static void explainAll(Connection c, String... sqls) throws SQLException {
        for (String sql : sqls) explain(c, sql);
    }

    private static void explain(Connection c, String sql) throws SQLException {
        System.out.println("   " + sql.replace("\n", "\n   "));
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
            while (rs.next()) System.out.println("   " + rs.getString(1));
        }
        System.out.println();
    }

    /** Chạy một câu lệnh, in thời gian nếu lâu (ANALYZE, INSERT bảng lớn). */
    private static void run(Connection c, String sql) throws SQLException {
        long t0 = System.nanoTime();
        exec(c, sql);
        double ms = (System.nanoTime() - t0) / 1e6;
        if (ms > 50) System.out.printf("   (%s: %.0f ms)%n", sql.lines().findFirst().orElse(sql), ms);
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
