package org.example.problems;

import org.example.core.Db;
import org.example.core.LoadGenerator;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.example.core.LoadGenerator.sleepSeconds;

/**
 * P15: lock khi đổi schema, trên bảng orders thật (mức L, 10 triệu dòng) trong lúc có tải nền.
 * Lệnh:
 *   load [seconds]   chỉ chạy tải nền (mặc định 10 s) để biết mức bình thường
 *   addcol           ADD COLUMN default hằng số (nhanh) vs default volatile (ghi lại cả bảng)
 *   altertype        ADD COLUMN integer rồi ALTER TYPE bigint (ghi lại cả bảng)
 *   queue            1 câu SELECT dài 20 s đang chạy → ALTER chờ lock → mọi câu sau bị chặn
 *   timeout          như queue, nhưng ALTER đặt lock_timeout = 2s và thử lại
 *   clean            xoá các cột p15_* nếu còn sót, VACUUM ANALYZE orders
 * Ví dụ Program arguments: "P15 load", "P15 addcol"
 *
 * Mọi cột thêm vào đều tên p15_* và được xoá ở cuối mỗi lệnh. ALTER chạy thẳng (không qua Flyway) vì là thí nghiệm.
 * Ghi lại cả bảng orders cần thêm ~1,3 GB đĩa tạm thời và sinh ~1,3 GB WAL.
 */
public class P15_SchemaLock {

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "load";
        switch (cmd) {
            case "load" -> {
                try (LoadGenerator load = LoadGenerator.start(2, 2)) {
                    sleepSeconds(args.length > 1 ? Integer.parseInt(args[1]) : 10);
                }
            }
            case "addcol" -> addColumn();
            case "altertype" -> alterType();
            case "queue" -> queue(false);
            case "timeout" -> queue(true);
            case "clean" -> clean();
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (load | addcol | altertype | queue | timeout | clean)");
        }
    }

    // ================= ADD COLUMN =================

    static void addColumn() throws Exception {
        try (Connection ddl = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(3);
            timedAlter(ddl, load, "ALTER TABLE orders ADD COLUMN p15_flag boolean NOT NULL DEFAULT false");
            sleepSeconds(3);
            timedAlter(ddl, load, "ALTER TABLE orders ADD COLUMN p15_token uuid DEFAULT gen_random_uuid()");
            sleepSeconds(3);
        }
        dropColumns("p15_flag", "p15_token");
    }

    // ================= ALTER TYPE =================

    static void alterType() throws Exception {
        try (Connection ddl = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(3);
            timedAlter(ddl, load, "ALTER TABLE orders ADD COLUMN p15_priority integer NOT NULL DEFAULT 0");
            sleepSeconds(3);
            timedAlter(ddl, load, "ALTER TABLE orders ALTER COLUMN p15_priority TYPE bigint");
            sleepSeconds(3);
        }
        dropColumns("p15_priority");
    }

    /** Chạy 1 câu ALTER, đo thời gian, xem bảng có bị ghi lại không (relfilenode đổi = file mới). */
    private static void timedAlter(Connection ddl, LoadGenerator load, String sql) throws SQLException {
        long fileBefore = queryLong(ddl, "SELECT relfilenode FROM pg_class WHERE relname = 'orders'");
        load.mark("BẮT ĐẦU: " + sql);
        long a = System.nanoTime();
        exec(ddl, sql);
        double s = (System.nanoTime() - a) / 1e9;
        long fileAfter = queryLong(ddl, "SELECT relfilenode FROM pg_class WHERE relname = 'orders'");
        double mb = queryLong(ddl, "SELECT pg_relation_size('orders')") / 1048576.0;
        load.mark("XONG sau %.3f s | relfilenode %d → %d (%s) | bảng %.0f MB".formatted(s, fileBefore, fileAfter,
                fileBefore == fileAfter ? "giữ nguyên file" : "GHI LẠI CẢ BẢNG", mb));
    }

    // ================= hàng đợi lock =================

    static void queue(boolean withTimeout) throws Exception {
        String alter = "ALTER TABLE orders ADD COLUMN p15_note text";   // bình thường chỉ sửa metadata, ~ms
        try (Connection longConn = Db.connect(); Connection ddl = Db.connect(); Connection mon = Db.connect();
             LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(3);

            // Một câu đọc dài (báo cáo, export...) giữ ACCESS SHARE trên orders 20 s
            Thread longQuery = Thread.ofVirtual().start(() -> {
                try (Statement st = longConn.createStatement()) {
                    st.execute("SELECT pg_sleep(20) FROM orders WHERE id = 1");
                } catch (SQLException e) {
                    load.mark("SELECT dài lỗi: " + e.getMessage());
                }
                load.mark("SELECT dài XONG, nhả lock");
            });
            load.mark("BẮT ĐẦU SELECT dài 20 s trên orders (giữ ACCESS SHARE)");
            sleepSeconds(2);

            if (withTimeout) exec(ddl, "SET lock_timeout = '2s'");
            Thread snapshot = Thread.ofVirtual().start(() -> {
                try {
                    sleepSeconds(withTimeout ? 1 : 4);
                    printLockWaits(mon, load, withTimeout ? 1 : 4);
                } catch (Exception ignored) {
                }
            });

            long a = System.nanoTime();
            for (int attempt = 1; ; attempt++) {
                load.mark("ALTER lần %d: %s%s".formatted(attempt, alter, withTimeout ? "  (lock_timeout 2s)" : ""));
                try {
                    exec(ddl, alter);
                    load.mark("ALTER XONG ở lần %d, sau %.1f s kể từ lần đầu".formatted(attempt, (System.nanoTime() - a) / 1e9));
                    break;
                } catch (SQLException e) {
                    if (!"55P03".equals(e.getSQLState()) || attempt >= 20) throw e;   // 55P03 = lock_not_available
                    load.mark("ALTER lần %d bỏ cuộc: %s → nghỉ 3 s rồi thử lại".formatted(attempt, firstLine(e.getMessage())));
                    sleepSeconds(3);
                }
            }
            longQuery.join();
            snapshot.join();
            sleepSeconds(3);
        }
        dropColumns("p15_note");
    }

    /** Ai đang chờ lock trên orders, chờ ai. */
    private static void printLockWaits(Connection mon, LoadGenerator load, int afterS) throws SQLException {
        StringBuilder sb = new StringBuilder("Ảnh chụp pg_stat_activity (giây thứ " + afterS + " sau khi ALTER bắt đầu):");
        try (Statement st = mon.createStatement(); ResultSet rs = st.executeQuery("""
                SELECT state, coalesce(wait_event_type, '') AS wt, coalesce(wait_event, '') AS we,
                       left(regexp_replace(query, '\\s+', ' ', 'g'), 45) AS q, count(*) AS n,
                       max(cardinality(pg_blocking_pids(pid))) AS bi_chan_boi
                FROM pg_stat_activity
                WHERE datname = current_database() AND pid <> pg_backend_pid() AND query ILIKE '%orders%'
                  AND state <> 'idle'
                GROUP BY 1, 2, 3, 4 ORDER BY n DESC""")) {
            while (rs.next())
                sb.append("%n         %-7s %-5s %-9s x%-2d bị chặn bởi %d pid | %s".formatted(rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getInt(5), rs.getInt(6), rs.getString(4)));
        }
        load.mark(sb.toString());
    }

    // ================= dọn dẹp =================

    static void clean() throws SQLException {
        dropColumns("p15_flag", "p15_token", "p15_priority", "p15_note");
        try (Connection c = Db.connect()) {
            System.out.println("VACUUM (ANALYZE) orders ...");
            long a = System.nanoTime();
            exec(c, "VACUUM (ANALYZE) orders");
            System.out.printf("xong sau %.1f s%n", (System.nanoTime() - a) / 1e9);
        }
    }

    private static void dropColumns(String... cols) throws SQLException {
        try (Connection c = Db.connect()) {
            for (String col : cols) exec(c, "ALTER TABLE orders DROP COLUMN IF EXISTS " + col);
        }
        System.out.println("Đã xoá cột: " + String.join(", ", cols));
    }

    // ================= tiện ích =================

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static long queryLong(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
