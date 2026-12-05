package org.example.problems;

import org.example.core.Db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P19: đổi tên cột customers.full_name → name bằng expand/contract, trong lúc "app" đang chạy.
 * Thứ tự (database đang ở V012): rename → FLYWAY migrate 013 → run mixed 10 → backfill → FLYWAY migrate 015
 *   → run mixed 10 → run v2 10 → FLYWAY migrate 016 → run v2 5 → run v1 5 (v1 lỗi 100%: đúng như mong đợi).
 * Sau V016 không còn cột full_name → rename, backfill, run v1, run mixed không chạy được nữa.
 *
 * Giả lập app (mỗi phiên bản 2 luồng, mỗi luồng 1 connection), mỗi thao tác chọn ngẫu nhiên:
 *   70% đọc 1 khách, 25% sửa tên 1 khách, 5% thêm khách mới (email p19-...).
 *   app v1: dùng cột full_name;  app v2: dùng cột name.
 * Mỗi giây in số thao tác thành công / lỗi của từng phiên bản.
 *
 * Lệnh:
 *   rename                 v1 và v2 cùng chạy (đang deploy dần), đổi tên cột thẳng bằng RENAME COLUMN, rồi đổi lại
 *   run v1|v2|mixed [s]    chạy app (mặc định mixed, 10 s); mixed = v1 + v2 cùng lúc
 *   backfill [size]        điền name = full_name theo lô (mặc định 10 000 id), app v1 chạy song song
 *   check                  cột nào đang có, số dòng name NULL / lệch, trigger, ràng buộc NOT NULL
 *   clean                  xoá các khách p19-* đã thêm
 * Ví dụ Program arguments: "P19 rename", "P19 run v1 10", "P19 backfill", "P19 check"
 */
public class P19_ExpandContract {

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "check";
        switch (cmd) {
            case "rename" -> rename();
            case "run" -> {
                String which = args.length > 1 ? args[1] : "mixed";
                int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 10;
                try (Apps apps = Apps.start(which.equals("v2") ? 0 : 2, which.equals("v1") ? 0 : 2)) {
                    apps.sleep(seconds);
                }
                check();
            }
            case "backfill" -> backfill(args.length > 1 ? Integer.parseInt(args[1]) : 10_000);
            case "check" -> check();
            case "clean" -> {
                try (Connection c = Db.connect(); Statement st = c.createStatement()) {
                    System.out.printf("Đã xoá %d khách p19-*%n", st.executeUpdate("DELETE FROM customers WHERE email LIKE 'p19-%'"));
                }
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (rename | run v1|v2|mixed [s] | backfill [size] | check | clean)");
        }
    }

    // ================= đổi tên thẳng =================

    static void rename() throws Exception {
        if (columns().contains("name")) {
            System.out.println("Cột name đã tồn tại (đã chạy V013?) → rename chỉ làm được trước khi expand.");
            return;
        }
        System.out.println("Giả lập đang deploy dần: một nửa máy chạy app v1 (full_name), một nửa đã lên app v2 (name).");
        try (Connection ddl = Db.connect(); Apps apps = Apps.start(2, 2)) {
            apps.sleep(3);
            apps.mark("ALTER TABLE customers RENAME COLUMN full_name TO name");
            exec(ddl, "ALTER TABLE customers RENAME COLUMN full_name TO name");
            apps.sleep(4);
            apps.mark("ALTER TABLE customers RENAME COLUMN name TO full_name   (trả lại như cũ)");
            exec(ddl, "ALTER TABLE customers RENAME COLUMN name TO full_name");
            apps.sleep(2);
        }
    }

    // ================= backfill =================

    static void backfill(int size) throws Exception {
        if (!columns().contains("name")) {
            System.out.println("Chưa có cột name → chạy V013 (expand) trước.");
            return;
        }
        try (Connection c = Db.connect(); Apps apps = Apps.start(2, 0)) {
            long maxId = queryLong(c, "SELECT max(id) FROM customers");
            long last = queryLong(c, "SELECT coalesce(min(id) - 1, 0) FROM customers WHERE name IS NULL");
            apps.mark("Backfill name = full_name từ id > %,d tới %,d, lô %,d id (app v1 vẫn chạy)".formatted(last, maxId, size));
            long t0 = System.nanoTime(), lastReport = t0, rows = 0;
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE customers SET name = full_name WHERE id > ? AND id <= ? AND name IS NULL")) {
                while (last < maxId) {
                    long to = Math.min(last + size, maxId);
                    ps.setLong(1, last);
                    ps.setLong(2, to);
                    rows += ps.executeUpdate();                     // autocommit: mỗi lô 1 transaction
                    last = to;
                    if (System.nanoTime() - lastReport > 3_000_000_000L) {
                        apps.mark("đã tới id %,d (%.0f%%), %,d dòng".formatted(last, 100.0 * last / maxId, rows));
                        lastReport = System.nanoTime();
                    }
                    Thread.sleep(20);
                }
            }
            apps.mark("Backfill XONG: %,d dòng sau %.1f s".formatted(rows, (System.nanoTime() - t0) / 1e9));
            apps.sleep(2);
        }
        check();
    }

    // ================= check =================

    static void check() throws SQLException {
        List<String> cols = columns();
        try (Connection c = Db.connect()) {
            System.out.println("\nCột đang có: " + cols);
            if (cols.contains("full_name") && cols.contains("name")) {
                Db.print(c, """
                        SELECT count(*) AS tong,
                               count(*) FILTER (WHERE name IS NULL) AS name_null,
                               count(*) FILTER (WHERE name IS NOT NULL AND name IS DISTINCT FROM full_name) AS lech
                        FROM customers""");
            }
            Db.print(c, """
                    SELECT 'trigger' AS loai, tgname::text AS ten, '' AS trang_thai
                    FROM pg_trigger WHERE tgrelid = 'customers'::regclass AND NOT tgisinternal
                    UNION ALL
                    SELECT 'constraint', conname::text, 'convalidated=' || convalidated
                    FROM pg_constraint WHERE conrelid = 'customers'::regclass AND conname = 'customers_name_not_null'""");
            System.out.println("Khách p19-* đã thêm: " + queryLong(c, "SELECT count(*) FROM customers WHERE email LIKE 'p19-%'"));
        }
    }

    // ================= giả lập app =================

    /** Các luồng app v1 / v2 chạy nền, mỗi giây in 1 dòng thống kê. */
    static final class Apps implements AutoCloseable {
        private final List<Connection> conns = new ArrayList<>();
        private final List<Thread> threads = new ArrayList<>();
        private final AtomicLong[] ok = {new AtomicLong(), new AtomicLong()}, err = {new AtomicLong(), new AtomicLong()};
        private final AtomicLong[] totalOk = {new AtomicLong(), new AtomicLong()}, totalErr = {new AtomicLong(), new AtomicLong()};
        private final AtomicLong v2Null = new AtomicLong(), totalV2Null = new AtomicLong();   // v2 đọc ra name = NULL
        private final Map<String, Integer> errorKinds = new ConcurrentHashMap<>();
        private final long t0 = System.nanoTime();
        private volatile boolean running = true;
        private final long maxId;

        private Apps(int v1, int v2) throws SQLException {
            try (Connection c = Db.connect()) {
                maxId = queryLong(c, "SELECT max(id) FROM customers WHERE email NOT LIKE 'p19-%'");
            }
            System.out.printf("App: %d luồng v1 (full_name) + %d luồng v2 (name). Mỗi giây: thao tác thành công / lỗi.%n", v1, v2);
            System.out.printf("%6s %10s %10s %10s %10s %10s%n", "giây", "v1 ok", "v1 lỗi", "v2 ok", "v2 lỗi", "v2 NULL");
            for (int i = 0; i < v1 + v2; i++) {
                Connection c = Db.connect();
                conns.add(c);
                int version = i < v1 ? 0 : 1;
                threads.add(Thread.ofVirtual().start(() -> work(c, version)));
            }
            threads.add(Thread.ofVirtual().start(this::report));
        }

        static Apps start(int v1, int v2) throws SQLException {
            return new Apps(v1, v2);
        }

        private void work(Connection c, int version) {
            String col = version == 0 ? "full_name" : "name";
            String tag = version == 0 ? "v1" : "v2";
            ThreadLocalRandom r = ThreadLocalRandom.current();
            while (running) {
                int p = r.nextInt(100);
                long id = 1 + r.nextLong(maxId);
                try {
                    if (p < 70) {
                        try (PreparedStatement ps = c.prepareStatement("SELECT id, " + col + " FROM customers WHERE id = ?")) {
                            ps.setLong(1, id);
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    if (version == 1 && rs.getString(2) == null) {    // v2 đọc phải dòng chưa backfill
                                        v2Null.incrementAndGet();
                                        totalV2Null.incrementAndGet();
                                    }
                                }
                            }
                        }
                    } else if (p < 95) {
                        try (PreparedStatement ps = c.prepareStatement("UPDATE customers SET " + col + " = ? WHERE id = ?")) {
                            ps.setString(1, "Khách " + id + " (" + tag + ")");
                            ps.setLong(2, id);
                            ps.executeUpdate();
                        }
                    } else {
                        try (PreparedStatement ps = c.prepareStatement("INSERT INTO customers (email, " + col
                                + ", city, country) VALUES (?, ?, 'Hà Nội', 'Việt Nam')")) {
                            ps.setString(1, "p19-" + UUID.randomUUID() + "@example.com");
                            ps.setString(2, "Khách mới (" + tag + ")");
                            ps.executeUpdate();
                        }
                    }
                    ok[version].incrementAndGet();
                    totalOk[version].incrementAndGet();
                } catch (SQLException e) {
                    if (!running) return;
                    err[version].incrementAndGet();
                    totalErr[version].incrementAndGet();
                    errorKinds.merge(tag + " " + e.getSQLState() + " " + firstLine(e.getMessage()), 1, Integer::sum);
                    try { Thread.sleep(20); } catch (InterruptedException ignored) { return; }
                }
            }
        }

        private void report() {
            long next = t0;
            while (running) {
                next += 1_000_000_000L;
                try {
                    Thread.sleep(Math.max(0, (next - System.nanoTime()) / 1_000_000));
                } catch (InterruptedException e) {
                    return;
                }
                if (!running) return;
                synchronized (System.out) {
                    System.out.printf("%6.0f %10d %10d %10d %10d %10d%n", (System.nanoTime() - t0) / 1e9,
                            ok[0].getAndSet(0), err[0].getAndSet(0), ok[1].getAndSet(0), err[1].getAndSet(0), v2Null.getAndSet(0));
                }
            }
        }

        void mark(String event) {
            synchronized (System.out) {
                System.out.printf("%6.1f  >>> %s%n", (System.nanoTime() - t0) / 1e9, event);
            }
        }

        void sleep(double seconds) throws InterruptedException {
            Thread.sleep((long) (seconds * 1000));
        }

        @Override
        public void close() {
            running = false;
            for (Thread t : threads) {
                try { t.join(5_000); } catch (InterruptedException ignored) { }
            }
            for (Connection c : conns) {
                try { c.close(); } catch (SQLException ignored) { }
            }
            System.out.printf("Tổng: v1 %,d ok / %,d lỗi; v2 %,d ok / %,d lỗi / %,d lần đọc ra name NULL%n",
                    totalOk[0].get(), totalErr[0].get(), totalOk[1].get(), totalErr[1].get(), totalV2Null.get());
            errorKinds.forEach((k, v) -> System.out.printf("    lỗi x%d: %s%n", v, k));
        }
    }

    // ================= tiện ích =================

    private static List<String> columns() throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Connection c = Db.connect(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'customers' AND column_name IN ('full_name', 'name')
                ORDER BY column_name""")) {
            while (rs.next()) cols.add(rs.getString(1));
        }
        return cols;
    }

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

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
