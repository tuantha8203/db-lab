package org.example.core;

import org.example.core.Queries.Query;
import org.example.seed.DataGenerator.Scale;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Đo thời gian chạy truy vấn, lấy EXPLAIN, ghi kết quả. Dùng chung cho các bài. */
public final class Bench {

    private Bench() {}

    /** Kết quả đo một truy vấn. */
    public record Result(String id, int runs, double minMs, double medianMs, double maxMs, long rows) {}

    /**
     * Chạy 1 lần khởi động (không tính), rồi đo tối đa {@code maxRuns} lần.
     * Dừng sớm nếu tổng thời gian đo đã vượt {@code budgetMs} (truy vấn chậm ở mức L không cần chạy nhiều lần).
     */
    public static Result measure(Connection c, Query q, int maxRuns, long budgetMs) throws SQLException {
        execute(c, q);                                   // khởi động: nạp dữ liệu vào cache, JVM tối ưu code
        List<Double> times = new ArrayList<>();
        long rows = 0;
        double spent = 0;
        while (times.size() < maxRuns && (times.isEmpty() || spent < budgetMs)) {
            long t0 = System.nanoTime();
            rows = execute(c, q);
            double ms = (System.nanoTime() - t0) / 1e6;
            times.add(ms);
            spent += ms;
        }
        Collections.sort(times);
        double median = times.get(times.size() / 2);
        return new Result(q.id(), times.size(), times.getFirst(), median, times.getLast(), rows);
    }

    /** Chạy truy vấn, đọc hết kết quả về app, trả về số dòng. */
    public static long execute(Connection c, Query q) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(q.sql())) {
            q.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                long n = 0;
                while (rs.next()) n++;
                return n;
            }
        }
    }

    /** EXPLAIN (ANALYZE, BUFFERS): chạy thật truy vấn và trả về plan kèm số liệu thật. */
    public static String explain(Connection c, Query q) throws SQLException {
        StringBuilder sb = new StringBuilder();
        try (PreparedStatement ps = c.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) " + q.sql())) {
            q.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) sb.append(rs.getString(1)).append('\n');
            }
        }
        return sb.toString();
    }

    /** Đoán mức dữ liệu đang có dựa vào số sản phẩm (bảng nhỏ, đếm nhanh). */
    public static Scale detectScale(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM products")) {
            rs.next();
            long n = rs.getLong(1);
            for (Scale s : Scale.values()) if (s.products == n) return s;
            throw new IllegalStateException("Không nhận ra mức dữ liệu (products = " + n + "). Chạy SEED S|M|L trước.");
        }
    }

    /** Ghi thêm một dòng vào file CSV (tạo file kèm dòng tiêu đề nếu chưa có); cột đầu là thời điểm ghi. */
    public static void appendCsv(Path file, String header, String line) throws IOException {
        Files.createDirectories(file.getParent());
        boolean newFile = !Files.exists(file);
        Files.writeString(file, (newFile ? header + "\n" : "") + LocalDateTime.now().withNano(0) + "," + line + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public static void writeFile(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
