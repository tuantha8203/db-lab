package org.example.problems;

import org.example.core.Db;
import org.example.core.LoadGenerator;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;

import static org.example.core.LoadGenerator.sleepSeconds;

/**
 * P16: tạo index trên bảng orders thật (mức L, 10 triệu dòng) trong lúc có tải nền.
 * Lệnh:
 *   plain        CREATE INDEX thường trên orders (total_amount)
 *   concurrent   CREATE INDEX CONCURRENTLY, in từng giai đoạn (pg_stat_progress_create_index)
 *   waiting      một transaction REPEATABLE READ đọc bảng KHÁC (customers) đang mở → CONCURRENTLY phải chờ
 *   fail         CREATE UNIQUE INDEX CONCURRENTLY trên cột có giá trị trùng → lỗi, để lại index INVALID
 *   clean        xoá các index p16_* nếu còn sót
 * Ví dụ Program arguments: "P16 plain", "P16 concurrent"
 *
 * Index thí nghiệm tên p16_*, xoá cuối mỗi lệnh. Chạy thẳng (không qua Flyway); phần qua Flyway là V010 (FLYWAY migrate).
 * Cột total_amount không bị tải nền sửa, nên index mới không làm mất HOT update của tải nền.
 */
public class P16_IndexOnline {

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "plain";
        switch (cmd) {
            case "plain" -> build("CREATE INDEX p16_total ON orders (total_amount)", "p16_total");
            case "concurrent" -> build("CREATE INDEX CONCURRENTLY p16_total ON orders (total_amount)", "p16_total");
            case "waiting" -> waiting();
            case "fail" -> fail();
            case "clean" -> {
                dropIndex("p16_total");
                dropIndex("p16_uniq");
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (plain | concurrent | waiting | fail | clean)");
        }
    }

    // ================= CREATE INDEX thường và CONCURRENTLY =================

    static void build(String sql, String index) throws Exception {
        dropIndex(index);
        try (Connection ddl = Db.connect(); Connection mon = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(3);
            Thread progress = progress(mon, load);
            load.mark("BẮT ĐẦU: " + sql);
            long a = System.nanoTime();
            exec(ddl, sql);
            load.mark("XONG sau %.1f s | %s".formatted((System.nanoTime() - a) / 1e9, indexInfo(ddl, index)));
            progress.interrupt();
            sleepSeconds(3);
        }
        dropIndex(index);
    }

    // ================= chờ transaction cũ =================

    static void waiting() throws Exception {
        String index = "p16_total";
        dropIndex(index);
        try (Connection holder = Db.connect(); Connection ddl = Db.connect(); Connection mon = Db.connect();
             LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(2);
            holder.setAutoCommit(false);
            holder.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            exec(holder, "SELECT count(*) FROM customers WHERE id <= 10");     // bảng KHÁC, không đụng orders
            load.mark("Phiên khác: BEGIN REPEATABLE READ + SELECT trên customers (KHÔNG phải orders), để mở 15 s");

            Thread closer = Thread.ofVirtual().start(() -> {
                try {
                    sleepSeconds(17);
                    holder.commit();
                    load.mark("Phiên khác: COMMIT");
                } catch (Exception e) {
                    load.mark("Phiên khác lỗi: " + e.getMessage());
                }
            });

            sleepSeconds(2);
            Thread progress = progress(mon, load);
            String sql = "CREATE INDEX CONCURRENTLY " + index + " ON orders (total_amount)";
            load.mark("BẮT ĐẦU: " + sql);
            long a = System.nanoTime();
            exec(ddl, sql);
            load.mark("XONG sau %.1f s | %s".formatted((System.nanoTime() - a) / 1e9, indexInfo(ddl, index)));
            progress.interrupt();
            closer.join();
            sleepSeconds(2);
        }
        dropIndex(index);
    }

    // ================= thất bại để lại INVALID =================

    static void fail() throws Exception {
        String index = "p16_uniq";
        dropIndex(index);
        try (Connection ddl = Db.connect(); Connection mon = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(3);
            String sql = "CREATE UNIQUE INDEX CONCURRENTLY " + index + " ON orders (customer_id)";   // 1 khách nhiều đơn → trùng
            Thread progress = progress(mon, load);
            load.mark("BẮT ĐẦU: " + sql);
            long a = System.nanoTime();
            try {
                exec(ddl, sql);
                load.mark("XONG (không ngờ)");
            } catch (SQLException e) {
                load.mark("LỖI sau %.1f s: %s %s".formatted((System.nanoTime() - a) / 1e9, e.getSQLState(), firstLine(e.getMessage())));
            }
            progress.interrupt();
            load.mark("Sau lỗi: " + indexInfo(ddl, index));

            // Bẫy: IF NOT EXISTS thấy tên đã có → bỏ qua, KHÔNG báo lỗi, index vẫn INVALID
            String retry = "CREATE INDEX CONCURRENTLY IF NOT EXISTS " + index + " ON orders (customer_id)";
            load.mark("Thử lại: " + retry);
            try (Statement st = ddl.createStatement()) {
                st.execute(retry);
                for (SQLWarning w = st.getWarnings(); w != null; w = w.getNextWarning())
                    load.mark("NOTICE: " + w.getMessage());
            }
            load.mark("Sau khi 'thử lại thành công': " + indexInfo(ddl, index));
            sleepSeconds(3);
        }
        dropIndex(index);
    }

    // ================= quan sát =================

    /** Mỗi 0,5 s đọc pg_stat_progress_create_index, in ra khi giai đoạn đổi. */
    private static Thread progress(Connection mon, LoadGenerator load) {
        return Thread.ofVirtual().start(() -> {
            String last = "";
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    try (Statement st = mon.createStatement(); ResultSet rs = st.executeQuery("""
                            SELECT phase, blocks_total, blocks_done, lockers_total, lockers_done,
                                   (SELECT count(*) FROM pg_stat_activity a
                                     WHERE a.pid <> p.pid AND a.backend_xmin IS NOT NULL
                                       AND a.datname = current_database()) AS other_snapshots
                            FROM pg_stat_progress_create_index p
                            WHERE relid = 'orders'::regclass""")) {
                        if (rs.next()) {
                            String phase = rs.getString(1);
                            if (!phase.equals(last)) {
                                load.mark("giai đoạn: %s (blocks %d, lockers %d/%d)".formatted(phase, rs.getLong(2),
                                        rs.getLong(5), rs.getLong(4)));
                                last = phase;
                            }
                        }
                    }
                    Thread.sleep(500);
                }
            } catch (InterruptedException ignored) {
            } catch (SQLException e) {
                load.mark("progress lỗi: " + e.getMessage());
            }
        });
    }

    private static String indexInfo(Connection c, String index) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("""
                SELECT i.indisvalid, i.indisready, pg_size_pretty(pg_relation_size(i.indexrelid))
                FROM pg_index i JOIN pg_class x ON x.oid = i.indexrelid
                WHERE x.relname = '%s'""".formatted(index))) {
            if (!rs.next()) return index + ": không tồn tại";
            return "%s: indisvalid=%s, indisready=%s, kích thước %s".formatted(index, rs.getBoolean(1), rs.getBoolean(2),
                    rs.getString(3));
        }
    }

    // ================= tiện ích =================

    private static void dropIndex(String index) throws SQLException {
        try (Connection c = Db.connect()) {
            exec(c, "DROP INDEX CONCURRENTLY IF EXISTS " + index);
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
