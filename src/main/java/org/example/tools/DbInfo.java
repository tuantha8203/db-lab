package org.example.tools;

import org.example.core.Db;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Công cụ DB: kiểm tra kết nối và môi trường trước khi chạy các bài.
 * In phiên bản, các tham số quan trọng, extension, pg_stat_statements, và thời gian mở một connection mới.
 * Ví dụ Program arguments: "DB"
 */
public class DbInfo {

    public static void main(String[] args) throws Exception {
        try (Connection c = Db.connect()) {
            System.out.println("Java       : " + System.getProperty("java.version"));
            System.out.println("PostgreSQL : " + queryString(c, "SELECT version()") + "\n");

            System.out.println("== Tham số");
            Db.print(c, """
                    SELECT name, setting, unit
                    FROM pg_settings
                    WHERE name IN ('shared_buffers', 'work_mem', 'maintenance_work_mem', 'max_connections',
                                   'random_page_cost', 'max_wal_size', 'deadlock_timeout', 'log_lock_waits',
                                   'idle_in_transaction_session_timeout', 'shared_preload_libraries', 'TimeZone')
                    ORDER BY name""");

            System.out.println("== Extension");
            Db.print(c, "SELECT extname, extversion FROM pg_extension ORDER BY extname");

            System.out.println("== pg_stat_statements");
            try {
                System.out.println("Đang ghi " + queryString(c, "SELECT count(*) FROM pg_stat_statements") + " câu truy vấn\n");
            } catch (SQLException e) {
                System.out.println("Chưa dùng được: " + e.getMessage() + "\n");
            }

            System.out.println("== Dung lượng database");
            Db.print(c, "SELECT pg_size_pretty(pg_database_size(current_database())) AS ca_database");
        }

        System.out.println("== Mở connection mới (P14)");
        int n = 20;
        double first = 0, total = 0;
        for (int i = 0; i < n; i++) {
            long t0 = System.nanoTime();
            try (Connection c = Db.connect()) {
                double ms = (System.nanoTime() - t0) / 1e6;
                if (i == 0) first = ms;
                total += ms;
            }
        }
        System.out.printf("Lần đầu %.1f ms, trung bình %d lần %.1f ms%n", first, n, total / n);
    }

    private static String queryString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
