package org.example.core;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Điểm vào duy nhất để lấy connection. Mọi bài đều dùng lớp này.
 * Cấu hình đọc từ biến môi trường DB_URL, DB_USER, DB_PASSWORD; mặc định khớp docker-compose.yml.
 */
public final class Db {

    public static final String URL = env("DB_URL", "jdbc:postgresql://localhost:5432/lab");
    public static final String USER = env("DB_USER", "lab");
    public static final String PASSWORD = env("DB_PASSWORD", "lab");

    private Db() {}

    /** Mở một connection MỚI (không pool; P14 bàn chuyện này). */
    public static Connection connect() throws SQLException {
        return DriverManager.getConnection(URL, USER, PASSWORD);
    }

    /** Mở connection với tham số driver thêm, vd "reWriteBatchedInserts=true" (P01). */
    public static Connection connect(String extraParams) throws SQLException {
        return DriverManager.getConnection(URL + (URL.contains("?") ? "&" : "?") + extraParams, USER, PASSWORD);
    }

    /**
     * Cột tên khách hàng đang dùng: full_name (schema ban đầu) hoặc name (sau khi P19 đổi tên, V016).
     * Trong lúc đổi (V013–V015) có cả 2 cột, trigger giữ chúng giống nhau → dùng full_name như app v1.
     */
    public static String customerNameColumn(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = 'customers' AND column_name = 'full_name'""");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1) > 0 ? "full_name" : "name";
        }
    }

    /** Chạy một câu SELECT và in kết quả dạng bảng, tiện để quan sát nhanh. */
    public static void print(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int cols = md.getColumnCount();

            List<String[]> rows = new ArrayList<>();
            String[] header = new String[cols];
            for (int i = 0; i < cols; i++) header[i] = md.getColumnLabel(i + 1);
            rows.add(header);
            while (rs.next()) {
                String[] row = new String[cols];
                for (int i = 0; i < cols; i++) row[i] = String.valueOf(rs.getObject(i + 1));
                rows.add(row);
            }

            int[] width = new int[cols];
            for (String[] r : rows)
                for (int i = 0; i < cols; i++) width[i] = Math.max(width[i], r[i].length());

            for (int r = 0; r < rows.size(); r++) {
                StringBuilder line = new StringBuilder();
                for (int i = 0; i < cols; i++) {
                    if (i > 0) line.append(" | ");
                    line.append(String.format("%-" + width[i] + "s", rows.get(r)[i]));
                }
                System.out.println(line);
                if (r == 0) System.out.println("-".repeat(line.length()));
            }
            System.out.printf("(%d dòng)%n%n", rows.size() - 1);
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }
}
