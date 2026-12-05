package org.example.problems;

import org.example.core.Bench;
import org.example.core.Db;
import org.example.core.LoadGenerator;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.example.core.LoadGenerator.sleepSeconds;

/**
 * P18: backfill cột orders.shipped_at (thêm ở V009, đang NULL) trong lúc có tải nền.
 * Quy tắc điền: đơn SHIPPED / DONE → shipped_at = created_at + 1 ngày (~93% số đơn).
 *
 * Lệnh:
 *   status                        đếm đã điền / còn lại, tiến độ đã lưu, kích thước bảng, dòng chết
 *   single [toId]                 MỘT câu UPDATE cho mọi đơn id <= toId (mặc định 2 000 000)
 *   batch [size] [sleepMs] [maxSeconds]
 *                                 điền theo lô id (mặc định 10 000 id / lô, nghỉ 50 ms),
 *                                 mỗi lô 1 transaction, lưu tiến độ vào p18_progress trong cùng transaction;
 *                                 maxSeconds > 0: tự dừng sau chừng đó giây để giả lập bị ngắt; chạy lại thì đi tiếp
 *   clean                         xoá bảng tiến độ p18_progress (KHÔNG xoá dữ liệu đã điền)
 * Ví dụ Program arguments: "P18 status", "P18 single", "P18 batch 10000 50 30", "P18 batch"
 */
public class P18_Backfill {

    private static final Path RESULT_FILE = Path.of("results", "P18.csv");
    private static final String JOB = "orders.shipped_at";
    private static final String SET = "shipped_at = created_at + interval '1 day'";
    private static final String MATCH = "status IN ('SHIPPED', 'DONE') AND shipped_at IS NULL";

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "status";
        switch (cmd) {
            case "status" -> status();
            case "single" -> single(args.length > 1 ? Long.parseLong(args[1]) : 2_000_000);
            case "batch" -> batch(args.length > 1 ? Integer.parseInt(args[1]) : 10_000,
                    args.length > 2 ? Integer.parseInt(args[2]) : 50,
                    args.length > 3 ? Integer.parseInt(args[3]) : 0);
            case "clean" -> {
                exec("DROP TABLE IF EXISTS p18_progress");
                System.out.println("Đã xoá p18_progress");
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (status | single [toId] | batch [size] [sleepMs] [maxSeconds] | clean)");
        }
    }

    // ================= status =================

    static void status() throws SQLException {
        ensureProgressTable();
        try (Connection c = Db.connect()) {
            Db.print(c, """
                    SELECT count(*) FILTER (WHERE status IN ('SHIPPED', 'DONE'))                          AS can_dien,
                           count(*) FILTER (WHERE status IN ('SHIPPED', 'DONE') AND shipped_at IS NOT NULL) AS da_dien,
                           count(*) FILTER (WHERE status IN ('SHIPPED', 'DONE') AND shipped_at IS NULL)     AS con_lai,
                           count(*) FILTER (WHERE shipped_at IS NOT NULL
                                              AND shipped_at <> created_at + interval '1 day')              AS sai
                    FROM orders""");
            Db.print(c, "SELECT job, last_id, rows_done, updated_at FROM p18_progress");
            printTable(c);
        }
    }

    // ================= một câu UPDATE =================

    static void single(long toId) throws Exception {
        ensureProgressTable();
        try (Connection ddl = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            printTable(ddl);
            String lsn = queryString(ddl, "SELECT pg_current_wal_lsn()::text");
            sleepSeconds(3);
            String sql = "UPDATE orders SET " + SET + " WHERE id <= " + toId + " AND " + MATCH;
            load.mark("BẮT ĐẦU: " + sql);
            long a = System.nanoTime();
            long n;
            try (Statement st = ddl.createStatement()) {
                n = st.executeUpdate(sql);
            }
            double s = (System.nanoTime() - a) / 1e9;
            double walMb = walMb(ddl, lsn);
            load.mark("XONG: %,d dòng sau %.1f s (%,.0f dòng/s), WAL %.0f MB".formatted(n, s, n / s, walMb));
            exec(ddl, "INSERT INTO p18_progress (job, last_id, rows_done) VALUES ('%s', %d, %d) ON CONFLICT (job) DO UPDATE SET last_id = greatest(p18_progress.last_id, EXCLUDED.last_id), rows_done = p18_progress.rows_done + EXCLUDED.rows_done, updated_at = now()"
                    .formatted(JOB, toId, n));
            sleepSeconds(5);
            Bench.appendCsv(RESULT_FILE, "time,mode,rows,seconds,wal_mb,batch,sleep_ms",
                    "single,%d,%.1f,%.0f,,".formatted(n, s, walMb));
        }
        try (Connection c = Db.connect()) {
            printTable(c);
        }
    }

    // ================= theo lô, chạy tiếp được =================

    static void batch(int size, int sleepMs, int maxSeconds) throws Exception {
        ensureProgressTable();
        try (Connection c = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            long maxId = queryLong(c, "SELECT max(id) FROM orders");
            long last = queryLong(c, "SELECT coalesce((SELECT last_id FROM p18_progress WHERE job = '" + JOB + "'), 0)");
            printTable(c);
            load.mark("Tiếp tục từ id > %,d (tiến độ đã lưu), tới %,d; lô %,d id, nghỉ %d ms%s".formatted(last, maxId, size,
                    sleepMs, maxSeconds > 0 ? ", tự dừng sau " + maxSeconds + " s (giả lập bị ngắt)" : ""));
            String lsn = queryString(c, "SELECT pg_current_wal_lsn()::text");

            String update = "UPDATE orders SET " + SET + " WHERE id > ? AND id <= ? AND " + MATCH;
            String progress = """
                    INSERT INTO p18_progress (job, last_id, rows_done) VALUES (?, ?, ?)
                    ON CONFLICT (job) DO UPDATE SET last_id = EXCLUDED.last_id,
                        rows_done = p18_progress.rows_done + EXCLUDED.rows_done, updated_at = now()""";

            long t0 = System.nanoTime(), lastReport = t0, rows = 0, batches = 0;
            double maxBatchMs = 0;
            boolean interrupted = false;
            c.setAutoCommit(false);
            try (PreparedStatement up = c.prepareStatement(update); PreparedStatement pr = c.prepareStatement(progress)) {
                while (last < maxId) {
                    if (maxSeconds > 0 && System.nanoTime() - t0 > maxSeconds * 1_000_000_000L) {
                        interrupted = true;
                        break;
                    }
                    long to = Math.min(last + size, maxId);
                    long b0 = System.nanoTime();
                    up.setLong(1, last);
                    up.setLong(2, to);
                    int n = up.executeUpdate();
                    pr.setString(1, JOB);
                    pr.setLong(2, to);
                    pr.setLong(3, n);
                    pr.executeUpdate();
                    c.commit();                                   // lô + tiến độ cùng commit
                    double bms = (System.nanoTime() - b0) / 1e6;
                    maxBatchMs = Math.max(maxBatchMs, bms);
                    last = to;
                    rows += n;
                    batches++;
                    if (System.nanoTime() - lastReport > 5_000_000_000L) {
                        double el = (System.nanoTime() - t0) / 1e9;
                        load.mark("đã tới id %,d (%.1f%%) | %,d lô, %,d dòng, %,.0f dòng/s | lô gần nhất %.0f ms, lô lâu nhất %.0f ms"
                                .formatted(last, 100.0 * last / maxId, batches, rows, rows / el, bms, maxBatchMs));
                        lastReport = System.nanoTime();
                    }
                    if (sleepMs > 0) Thread.sleep(sleepMs);
                }
            } finally {
                c.setAutoCommit(true);
            }
            double s = (System.nanoTime() - t0) / 1e9;
            double walMb = walMb(c, lsn);
            load.mark("%s: %,d lô, %,d dòng trong %.1f s (%,.0f dòng/s), lô lâu nhất %.0f ms, WAL %.0f MB".formatted(
                    interrupted ? "DỪNG (giả lập bị ngắt) ở id " + String.format("%,d", last) : "XONG", batches, rows, s, rows / s,
                    maxBatchMs, walMb));
            sleepSeconds(3);
            Bench.appendCsv(RESULT_FILE, "time,mode,rows,seconds,wal_mb,batch,sleep_ms",
                    "%s,%d,%.1f,%.0f,%d,%d".formatted(interrupted ? "batch_interrupted" : "batch", rows, s, walMb, size, sleepMs));
        }
        try (Connection c = Db.connect()) {
            printTable(c);
        }
    }

    // ================= tiện ích =================

    private static void ensureProgressTable() throws SQLException {
        exec("""
                CREATE TABLE IF NOT EXISTS p18_progress (
                    job        text PRIMARY KEY,
                    last_id    bigint      NOT NULL,
                    rows_done  bigint      NOT NULL DEFAULT 0,
                    updated_at timestamptz NOT NULL DEFAULT now()
                )""");
    }

    private static void printTable(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("""
                SELECT pg_relation_size('orders') / 1048576.0, pg_indexes_size('orders') / 1048576.0,
                       n_live_tup, n_dead_tup, autovacuum_count
                FROM pg_stat_user_tables WHERE relname = 'orders'""")) {
            rs.next();
            System.out.printf("orders: bảng %.0f MB, index %.0f MB, dòng sống ~%,d, dòng chết ~%,d, autovacuum đã chạy %d lần%n",
                    rs.getDouble(1), rs.getDouble(2), rs.getLong(3), rs.getLong(4), rs.getLong(5));
        }
    }

    private static double walMb(Connection c, String lsnBefore) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), '" + lsnBefore + "'::pg_lsn) / 1048576.0")) {
            rs.next();
            return rs.getDouble(1);
        }
    }

    private static long queryLong(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String queryString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = Db.connect()) {
            exec(c, sql);
        }
    }
}
