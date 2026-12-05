package org.example.problems;

import org.example.core.Db;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * P05: có index mà PostgreSQL không dùng.
 * Mỗi lệnh: EXPLAIN (ANALYZE, BUFFERS) trước → tạo index thử (tên p05_...) → EXPLAIN sau → xoá index thử.
 * Lệnh:
 *   func       hàm / ép kiểu trên cột: lower(email), created_at::date → index biểu thức, viết lại thành khoảng
 *   type       so sánh khác kiểu: customer_id = 1000.0 so với = 1000
 *   like       LIKE 'abc%' (text_pattern_ops) và LIKE '%abc%' (pg_trgm, GIN)
 *   or         OR có một vế không có index → thêm index cho vế đó
 *   lowcard    cột ít giá trị (status): DONE so với PAID, ép dùng index, random_page_cost
 *   clean      xoá mọi index thử p05_... còn sót (nếu lệnh trước bị ngắt)
 * Ví dụ Program arguments: "P05 func", "P05 type", "P05 like", "P05 or", "P05 lowcard"
 */
public class P05_IndexNotUsed {

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "func";
        try (Connection c = Db.connect()) {
            exec(c, "SET TIME ZONE 'UTC'");          // ::date cắt ngày theo múi giờ của phiên
            switch (cmd) {
                case "func" -> func(c);
                case "type" -> type(c);
                case "like" -> like(c);
                case "or" -> or(c);
                case "lowcard" -> lowcard(c);
                case "clean" -> clean(c);
                default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (func | type | like | or | lowcard | clean)");
            }
        }
    }

    // ================= Hàm / ép kiểu trên cột =================

    static void func(Connection c) throws SQLException {
        String q1 = "SELECT id FROM customers WHERE lower(email) = 'user500000@example.com'";
        title("1a. Hàm trên cột, chưa có index biểu thức");
        explain(c, q1);
        run(c, "CREATE INDEX p05_lower_email ON customers (lower(email))");
        run(c, "ANALYZE customers");                 // thống kê cho biểu thức
        title("1a. Sau khi có index trên lower(email)");
        explain(c, q1);
        run(c, "DROP INDEX p05_lower_email");

        title("1b. Ép kiểu trên cột: created_at::date");
        explain(c, "SELECT count(*) FROM orders WHERE created_at::date = '2026-10-15'");
        title("1b. Viết lại thành khoảng, cột đứng trần (không cần index mới)");
        explain(c, """
                SELECT count(*) FROM orders
                WHERE created_at >= '2026-10-15 00:00+00' AND created_at < '2026-10-16 00:00+00'""");
    }

    // ================= Khác kiểu =================

    static void type(Connection c) throws SQLException {
        title("2. customer_id = 1000.0 (numeric) → ép cả cột sang numeric");
        explain(c, "SELECT id FROM orders WHERE customer_id = 1000.0");
        title("2. customer_id = 1000 (đúng kiểu bigint)");
        explain(c, "SELECT id FROM orders WHERE customer_id = 1000");
    }

    // ================= LIKE =================

    static void like(Connection c) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT datcollate FROM pg_database WHERE datname = current_database()")) {
            rs.next();
            System.out.println("Collation của database: " + rs.getString(1) + "\n");
        }
        String prefix = "SELECT id FROM customers WHERE email LIKE 'user12345%'";
        String contains = "SELECT id FROM customers WHERE email LIKE '%12345@%'";

        title("3a. LIKE 'abc%' với index thường");
        explain(c, prefix);
        run(c, "CREATE INDEX p05_email_pattern ON customers (email text_pattern_ops)");
        title("3a. Sau khi có index text_pattern_ops");
        explain(c, prefix);
        run(c, "DROP INDEX p05_email_pattern");

        title("3b. LIKE '%abc%'");
        explain(c, contains);
        run(c, "CREATE EXTENSION IF NOT EXISTS pg_trgm");
        run(c, "CREATE INDEX p05_email_trgm ON customers USING gin (email gin_trgm_ops)");
        System.out.println("Kích thước index GIN trigram: " + size(c, "p05_email_trgm") + "\n");
        title("3b. Sau khi có index GIN pg_trgm");
        explain(c, contains);
        run(c, "DROP INDEX p05_email_trgm");
    }

    // ================= OR =================

    static void or(Connection c) throws SQLException {
        title("4a. OR, cả hai vế có index");
        explain(c, "SELECT id FROM customers WHERE email = 'user500000@example.com' OR id = 42");
        String q = "SELECT id FROM customers WHERE email = 'user500000@example.com' OR phone = '0900000000'";
        title("4b. OR, vế phone chưa có index");
        explain(c, q);
        run(c, "CREATE INDEX p05_phone ON customers (phone)");
        title("4b. Sau khi có index cho phone");
        explain(c, q);
        run(c, "DROP INDEX p05_phone");
    }

    // ================= Cột ít giá trị =================

    static void lowcard(Connection c) throws SQLException {
        run(c, "CREATE INDEX p05_status ON orders (status)");
        run(c, "ANALYZE orders");
        System.out.println("Index thường trên status: " + size(c, "p05_status") + "\n");
        Db.print(c, "SELECT most_common_vals, most_common_freqs FROM pg_stats WHERE tablename = 'orders' AND attname = 'status'");

        title("5a. DONE (~92%): planner tự chọn");
        explain(c, "SELECT sum(total_amount) FROM orders WHERE status = 'DONE'");
        title("5b. DONE: ép dùng index (enable_seqscan = off, chỉ để so)");
        run(c, "SET enable_seqscan = off");
        explain(c, "SELECT sum(total_amount) FROM orders WHERE status = 'DONE'");
        run(c, "RESET enable_seqscan");
        title("5c. PAID (~0,7%): index thường có ích");
        explain(c, "SELECT sum(total_amount) FROM orders WHERE status = 'PAID'");
        title("5d. CANCELLED (~5%): random_page_cost mặc định (4)");
        explain(c, "SELECT sum(total_amount) FROM orders WHERE status = 'CANCELLED'");
        title("5d. CANCELLED: random_page_cost = 1.1 (ổ SSD)");
        run(c, "SET random_page_cost = 1.1");
        explain(c, "SELECT sum(total_amount) FROM orders WHERE status = 'CANCELLED'");
        run(c, "RESET random_page_cost");
        run(c, "DROP INDEX p05_status");
        System.out.println("Cách sửa: partial index chỉ cho giá trị hiếm, vd orders (created_at) WHERE status = 'PENDING' (P04, 1,8 MB).");
    }

    static void clean(Connection c) throws SQLException {
        for (String idx : new String[]{"p05_lower_email", "p05_email_pattern", "p05_email_trgm", "p05_phone", "p05_status"}) {
            run(c, "DROP INDEX IF EXISTS " + idx);
        }
        System.out.println("Đã xoá các index thử p05_...");
    }

    // ================= tiện ích =================

    private static void title(String s) {
        System.out.println("== " + s);
    }

    private static void explain(Connection c, String sql) throws SQLException {
        System.out.println("   " + sql.replace("\n", "\n   "));
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
            while (rs.next()) System.out.println("   " + rs.getString(1));
        }
        System.out.println();
    }

    /** Chạy một câu lệnh và in thời gian (tạo index trên bảng lớn mất vài giây). */
    private static void run(Connection c, String sql) throws SQLException {
        long t0 = System.nanoTime();
        exec(c, sql);
        double ms = (System.nanoTime() - t0) / 1e6;
        if (ms > 50) System.out.printf("   (%s: %.0f ms)%n", sql, ms);
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static String size(Connection c, String index) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT pg_size_pretty(pg_relation_size('" + index + "'))")) {
            rs.next();
            return rs.getString(1);
        }
    }
}
