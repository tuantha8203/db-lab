package org.example.problems;

import org.example.core.Bench;
import org.example.core.Db;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P13: transaction mở lâu làm bảng phình (bloat).
 * Bảng nháp p13_counters chỉ có 100 dòng. 4 luồng UPDATE liên tục các dòng ngẫu nhiên (mỗi câu tự commit).
 * Mỗi UPDATE tạo một phiên bản mới của dòng, phiên bản cũ thành "dead tuple" chờ được dọn.
 *
 * Lệnh:
 *   run none|idle|timeout [seconds]   chạy 1 kịch bản (mặc định idle, 40 giây)
 *   all [seconds]                     chạy cả 3 kịch bản
 *   clean                             xoá bảng nháp
 * Ví dụ Program arguments: "P13 run idle", "P13 run none 30", "P13 all"
 *
 *   none     không có transaction nào mở lâu
 *   idle     một phiên BEGIN (REPEATABLE READ), đọc 1 dòng rồi để đó, không commit (giống app quên commit)
 *   timeout  như idle, nhưng phiên đó đặt idle_in_transaction_session_timeout = 10s
 */
public class P13_Bloat {

    private static final Path RESULT_FILE = Path.of("results", "P13.csv");
    private static final int ROWS = 100;
    private static final int WORKERS = 4;
    private static final int REPORT_EVERY_S = 5;

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "run";
        switch (cmd) {
            case "run" -> run(args.length > 1 ? args[1] : "idle", args.length > 2 ? Integer.parseInt(args[2]) : 40);
            case "all" -> {
                int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 40;
                for (String mode : List.of("none", "idle", "timeout")) run(mode, seconds);
            }
            case "clean" -> {
                exec("DROP TABLE IF EXISTS p13_counters");
                System.out.println("Đã xoá p13_counters");
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (run none|idle|timeout [seconds] | all | clean)");
        }
    }

    static void run(String mode, int seconds) throws Exception {
        if (!List.of("none", "idle", "timeout").contains(mode)) {
            System.out.println("Kịch bản không hợp lệ: " + mode + " (none | idle | timeout)");
            return;
        }
        exec("DROP TABLE IF EXISTS p13_counters",
             "CREATE TABLE p13_counters (id integer PRIMARY KEY, value bigint NOT NULL DEFAULT 0)",
             "INSERT INTO p13_counters (id) SELECT g FROM generate_series(1, " + ROWS + ") g",
             "VACUUM ANALYZE p13_counters");

        System.out.printf("%n===== Kịch bản: %s =====%n", mode);
        System.out.printf("Bảng %d dòng, %d luồng UPDATE liên tục trong %d giây.%n", ROWS, WORKERS, seconds);

        // ---- phiên giữ transaction ----
        Connection holder = null;
        int holderPid = 0;
        if (!mode.equals("none")) {
            holder = Db.connect();
            if (mode.equals("timeout")) exec(holder, "SET idle_in_transaction_session_timeout = '10s'");
            holderPid = (int) queryLong(holder, "SELECT pg_backend_pid()");
            holder.setAutoCommit(false);
            holder.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            queryLong(holder, "SELECT value FROM p13_counters WHERE id = 1");   // bắt đầu transaction, chụp snapshot
            System.out.printf("Phiên giữ transaction: pid %d, đã BEGIN + SELECT, không commit%s.%n", holderPid,
                    mode.equals("timeout") ? " (idle_in_transaction_session_timeout = 10s)" : "");
        }
        System.out.println();
        System.out.printf("%5s %10s %8s %8s %10s %8s %9s %9s %8s %7s  %s%n", "Giây", "UPDATE", "/giây", "Sống",
                "Chết", "Dọn tự", "Bảng MB", "Index MB", "sum ms", "HOT %", "Phiên giữ transaction");

        // ---- 4 luồng UPDATE ----
        AtomicLong updates = new AtomicLong();
        List<Connection> conns = new ArrayList<>();
        for (int i = 0; i < WORKERS; i++) {
            Connection c = Db.connect();
            exec(c, "SET synchronous_commit = off");             // commit không chờ đĩa → UPDATE nhanh hơn, phình nhanh hơn
            conns.add(c);
        }
        long t0 = System.nanoTime();
        long deadline = t0 + seconds * 1_000_000_000L;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
             Connection mon = Db.connect()) {
            for (Connection c : conns) {
                pool.submit(() -> {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE p13_counters SET value = value + 1 WHERE id = ?")) {
                        while (System.nanoTime() < deadline) {
                            ps.setInt(1, 1 + ThreadLocalRandom.current().nextInt(ROWS));
                            ps.executeUpdate();
                            updates.incrementAndGet();
                        }
                    }
                    return null;
                });
            }
            long lastUpdates = 0;
            for (int s = REPORT_EVERY_S; s <= seconds; s += REPORT_EVERY_S) {
                Thread.sleep(Math.max(0, (t0 + s * 1_000_000_000L - System.nanoTime()) / 1_000_000));   // nano-giây → mili-giây
                long u = updates.get();
                printRow(mon, s, u, (u - lastUpdates) / REPORT_EVERY_S, holderPid);
                lastUpdates = u;
            }
        }
        for (Connection c : conns) c.close();

        // ---- sau khi dừng UPDATE ----
        System.out.printf("%nTổng %,d UPDATE. Dừng UPDATE.%n", updates.get());
        String scale;
        try (Connection c = Db.connect()) {
            scale = Bench.detectScale(c).name();
            System.out.println("\n> VACUUM (VERBOSE) p13_counters" + (holder != null ? "   -- phiên giữ transaction vẫn đang mở" : ""));
            vacuumVerbose(c);
            printSizes(c);

            if (holder != null) {
                try {
                    holder.rollback();
                    holder.close();
                    System.out.println("\n> Đóng phiên giữ transaction (ROLLBACK), rồi VACUUM (VERBOSE) lại");
                } catch (SQLException e) {
                    try { holder.close(); } catch (SQLException ignored) { }
                    System.out.println("\n> Phiên giữ transaction đã bị server ngắt: " + firstLine(e.getMessage()));
                    System.out.println("> VACUUM (VERBOSE) lại");
                }
                vacuumVerbose(c);
                printSizes(c);
            }

            System.out.println("\n> VACUUM FULL p13_counters   -- viết lại cả bảng, khoá ACCESS EXCLUSIVE trong lúc chạy");
            long v0 = System.nanoTime();
            exec(c, "VACUUM FULL p13_counters");
            System.out.printf("  %,.0f ms%n", (System.nanoTime() - v0) / 1e6);
            printSizes(c);

            double[] size = sizesMb(c);
            Bench.appendCsv(RESULT_FILE, "time,scale,mode,seconds,updates,table_mb_after_full,index_mb_after_full",
                    "%s,%s,%d,%d,%.2f,%.2f".formatted(scale, mode, seconds, updates.get(), size[0], size[1]));
        }
    }

    // ================= quan sát =================

    private static void printRow(Connection c, int s, long u, long perSec, int holderPid) throws SQLException {
        long live = 0, dead = 0, autovac = 0;
        double hotPct = 0;
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("""
                SELECT n_live_tup, n_dead_tup, autovacuum_count,
                       round(100.0 * n_tup_hot_upd / nullif(n_tup_upd, 0), 1)
                FROM pg_stat_user_tables WHERE relname = 'p13_counters'""")) {
            if (rs.next()) {
                live = rs.getLong(1);
                dead = rs.getLong(2);
                autovac = rs.getLong(3);
                hotPct = rs.getDouble(4);
            }
        }
        double[] size = sizesMb(c);
        long q0 = System.nanoTime();
        queryLong(c, "SELECT sum(value) FROM p13_counters");
        double sumMs = (System.nanoTime() - q0) / 1e6;

        String holder = "—";
        if (holderPid != 0) {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT state, extract(epoch FROM now() - xact_start)::int, backend_xmin::text
                    FROM pg_stat_activity WHERE pid = ?""")) {
                ps.setInt(1, holderPid);
                try (ResultSet rs = ps.executeQuery()) {
                    holder = rs.next()
                            ? "%s, mở %d s, backend_xmin %s".formatted(rs.getString(1), rs.getInt(2), rs.getString(3))
                            : "không còn (đã bị ngắt)";
                }
            }
        }
        System.out.printf("%5d %,10d %,8d %,8d %,10d %8d %9.2f %9.2f %8.2f %7.1f  %s%n",
                s, u, perSec, live, dead, autovac, size[0], size[1], sumMs, hotPct, holder);
    }

    private static void vacuumVerbose(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("VACUUM (VERBOSE) p13_counters");
            for (SQLWarning w = st.getWarnings(); w != null; w = w.getNextWarning()) {
                for (String line : w.getMessage().split("\n")) {
                    String l = line.strip();
                    if (l.startsWith("tuples:") || l.startsWith("removable cutoff:") || l.startsWith("pages:"))
                        System.out.println("  " + l);
                }
            }
        }
    }

    private static void printSizes(Connection c) throws SQLException {
        double[] size = sizesMb(c);
        long q0 = System.nanoTime();
        queryLong(c, "SELECT sum(value) FROM p13_counters");
        System.out.printf("  bảng %.2f MB, index %.2f MB, SELECT sum(value) %.2f ms%n", size[0], size[1],
                (System.nanoTime() - q0) / 1e6);
    }

    private static double[] sizesMb(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT pg_relation_size('p13_counters') / 1048576.0, pg_indexes_size('p13_counters') / 1048576.0")) {
            rs.next();
            return new double[]{rs.getDouble(1), rs.getDouble(2)};
        }
    }

    // ================= tiện ích =================

    private static long queryLong(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static void exec(String... sqls) throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement()) {
            for (String sql : sqls) st.execute(sql);
        }
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
