package org.example.problems;

import org.example.core.Bench;
import org.example.core.Db;
import org.example.core.SimplePool;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

/**
 * P14: connection.
 * Lệnh:
 *   open [n]                          n request nối tiếp (mặc định 200): mở connection mới mỗi request vs dùng lại 1 connection
 *   nopool [threads] [requests]       nhiều request cùng lúc, mỗi request mở connection mới (mặc định 150 × 5)
 *   pool [size] [threads] [requests]  cùng tải đó qua SimplePool (mặc định 10, 150 × 5)
 *   sizes [threads] [requests]        truy vấn tốn CPU, pool 2 / 5 / 20 / 80 (mặc định 200 × 20)
 * Ví dụ Program arguments: "P14 open", "P14 nopool", "P14 pool 10", "P14 sizes"
 *
 * Mỗi "request" = 1 virtual thread lấy connection, chạy 1 câu, trả connection.
 * Pool lớn nhất là 80, không phải 100: PostgreSQL mặc định max_connections = 100, còn chừa chỗ cho console, monitor.
 */
public class P14_Connection {

    private static final Path RESULT_FILE = Path.of("results", "P14.csv");
    private static final long BORROW_TIMEOUT_MS = 30_000;

    /** Truy vấn nhẹ: tra 1 khách theo khoá chính. */
    /** Câu nhẹ: lấy tên 1 khách (cột full_name hay name tuỳ đã chạy P19 chưa). */
    private static String LIGHT_SQL = "SELECT name FROM customers WHERE id = ?";
    /** Truy vấn tốn CPU: cộng 20 000 đơn liền nhau trong 500 000 đơn mới nhất (nằm sẵn trong cache sau khi khởi động). */
    private static final String HEAVY_SQL = "SELECT sum(total_amount) FROM orders WHERE id BETWEEN ? AND ? + 19999";

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "open";
        try (Connection c = Db.connect()) {
            LIGHT_SQL = "SELECT " + Db.customerNameColumn(c) + " FROM customers WHERE id = ?";
        }
        switch (cmd) {
            case "open" -> open(arg(args, 1, 200));
            case "nopool" -> {
                header();
                load("không pool", 0, arg(args, 1, 150), arg(args, 2, 5), false);
            }
            case "pool" -> {
                header();
                load("pool " + arg(args, 1, 10), arg(args, 1, 10), arg(args, 2, 150), arg(args, 3, 5), false);
            }
            case "sizes" -> {
                int threads = arg(args, 1, 200), requests = arg(args, 2, 20);
                warmUp();
                header();
                for (int size : List.of(2, 5, 20, 80)) load("pool " + size, size, threads, requests, true);
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (open | nopool | pool [size] | sizes)");
        }
    }

    // ================= mở mới vs dùng lại, nối tiếp =================

    static void open(int n) throws Exception {
        long maxId = maxCustomerId();
        List<Double> openMs = new ArrayList<>(), queryMs = new ArrayList<>(), totalNew = new ArrayList<>(), totalReuse = new ArrayList<>();

        for (int i = 0; i < n + 10; i++) {                       // 10 lần đầu để khởi động, không tính
            long t0 = System.nanoTime();
            try (Connection c = Db.connect()) {
                long t1 = System.nanoTime();
                lightQuery(c, maxId);
                long t2 = System.nanoTime();
                if (i >= 10) {
                    openMs.add((t1 - t0) / 1e6);
                    queryMs.add((t2 - t1) / 1e6);
                }
            }
            if (i >= 10) totalNew.add((System.nanoTime() - t0) / 1e6);   // gồm cả đóng connection
        }
        try (Connection c = Db.connect()) {
            for (int i = 0; i < n + 10; i++) {
                long t0 = System.nanoTime();
                lightQuery(c, maxId);
                if (i >= 10) totalReuse.add((System.nanoTime() - t0) / 1e6);
            }
        }

        System.out.printf("%d request nối tiếp, mỗi request: %s%n%n", n, LIGHT_SQL);
        System.out.printf("%-38s %9s %9s %9s %9s%n", "", "tb ms", "p50 ms", "p95 ms", "max ms");
        printStats("Mở connection mới mỗi request (tổng)", totalNew);
        printStats("  trong đó: mở connection", openMs);
        printStats("  trong đó: chạy câu SQL", queryMs);
        printStats("Dùng lại 1 connection", totalReuse);
        System.out.printf("%nMở mới chậm hơn dùng lại: %.0f×%n", avg(totalNew) / avg(totalReuse));
    }

    // ================= nhiều request cùng lúc =================

    static void header() {
        System.out.printf("%-11s %8s %8s %7s %9s %9s %9s %9s %9s  %s%n", "Cách", "Request", "Lỗi", "ms",
                "req/s", "tb ms", "p95 ms", "chờ ms", "chạy ms", "lỗi gặp");
    }

    /**
     * {@code threads} virtual thread, mỗi thread làm {@code requests} request liên tiếp.
     * poolSize = 0: mỗi request mở connection mới rồi đóng.
     * Thời gian 1 request = chờ lấy connection (hoặc mở mới) + chạy câu SQL.
     */
    static void load(String name, int poolSize, int threads, int requests, boolean heavy) throws Exception {
        long maxId = maxCustomerId();
        ConcurrentLinkedQueue<Double> total = new ConcurrentLinkedQueue<>(), waits = new ConcurrentLinkedQueue<>(),
                execs = new ConcurrentLinkedQueue<>();
        Map<String, Integer> errors = new ConcurrentHashMap<>();
        CountDownLatch ready = new CountDownLatch(threads), start = new CountDownLatch(1);

        SimplePool pool = poolSize > 0 ? new SimplePool(poolSize) : null;
        long t0;
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int t = 0; t < threads; t++) {
                ex.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int r = 0; r < requests; r++) {
                        long a = System.nanoTime();
                        try {
                            double execMs;
                            long waited;
                            if (pool != null) {
                                try (SimplePool.Lease lease = pool.borrow(BORROW_TIMEOUT_MS)) {
                                    waited = lease.waitedNanos();
                                    long b = System.nanoTime();
                                    if (heavy) heavyQuery(lease.conn()); else lightQuery(lease.conn(), maxId);
                                    execMs = (System.nanoTime() - b) / 1e6;
                                }
                            } else {
                                try (Connection c = Db.connect()) {
                                    waited = System.nanoTime() - a;          // "chờ" = thời gian mở connection
                                    long b = System.nanoTime();
                                    if (heavy) heavyQuery(c); else lightQuery(c, maxId);
                                    execMs = (System.nanoTime() - b) / 1e6;
                                }
                            }
                            waits.add(waited / 1e6);
                            execs.add(execMs);
                            total.add((System.nanoTime() - a) / 1e6);
                        } catch (SQLException e) {
                            String key = (e.getSQLState() == null ? "" : e.getSQLState() + " ") + firstLine(e.getMessage());
                            errors.merge(key, 1, Integer::sum);
                        }
                    }
                    return null;
                });
            }
            ready.await();
            t0 = System.nanoTime();
            start.countDown();
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        if (pool != null) pool.close();

        List<Double> tot = new ArrayList<>(total);
        int ok = tot.size();
        int err = errors.values().stream().mapToInt(Integer::intValue).sum();
        System.out.printf("%-11s %8d %8d %,7.0f %,9.0f %9.2f %9.2f %9.2f %9.2f  %s%n", name, ok + err, err, ms,
                ok * 1000.0 / ms, avg(tot), pct(tot, 95), avg(new ArrayList<>(waits)), avg(new ArrayList<>(execs)),
                errors.isEmpty() ? "" : errors.toString());
        try (Connection c = Db.connect()) {
            Bench.appendCsv(RESULT_FILE, "time,scale,name,pool,threads,requests,heavy,ok,errors,ms,rps,avg_ms,p95_ms,wait_ms,exec_ms",
                    "%s,%s,%d,%d,%d,%b,%d,%d,%.0f,%.0f,%.2f,%.2f,%.2f,%.2f".formatted(Bench.detectScale(c).name(), name,
                            poolSize, threads, requests, heavy, ok, err, ms, ok * 1000.0 / ms, avg(tot), pct(tot, 95),
                            avg(new ArrayList<>(waits)), avg(new ArrayList<>(execs))));
        }
    }

    // ================= truy vấn =================

    private static void lightQuery(Connection c, long maxId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(LIGHT_SQL)) {
            ps.setLong(1, 1 + ThreadLocalRandom.current().nextLong(maxId));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }

    private static long maxOrderId = -1;

    private static void heavyQuery(Connection c) throws SQLException {
        long from = maxOrderId - 500_000 + ThreadLocalRandom.current().nextLong(480_000);
        try (PreparedStatement ps = c.prepareStatement(HEAVY_SQL)) {
            ps.setLong(1, from);
            ps.setLong(2, from);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }

    /** Đọc 500 000 đơn mới nhất một lượt để chúng nằm trong cache, và đo 1 câu nặng chạy một mình mất bao lâu. */
    private static void warmUp() throws SQLException {
        try (Connection c = Db.connect()) {
            maxOrderId = queryLong(c, "SELECT max(id) FROM orders");
            queryLong(c, "SELECT sum(total_amount) FROM orders WHERE id > " + (maxOrderId - 500_000));
            List<Double> t = new ArrayList<>();
            for (int i = 0; i < 30; i++) {
                long a = System.nanoTime();
                heavyQuery(c);
                t.add((System.nanoTime() - a) / 1e6);
            }
            System.out.printf("Câu nặng: %s%nChạy một mình: tb %.2f ms. Container có 2 CPU.%n%n", HEAVY_SQL, avg(t));
        }
    }

    // ================= tiện ích =================

    private static long maxCustomerId() throws SQLException {
        try (Connection c = Db.connect()) {
            return queryLong(c, "SELECT max(id) FROM customers");
        }
    }

    private static long queryLong(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void printStats(String name, List<Double> xs) {
        System.out.printf("%-38s %9.3f %9.3f %9.3f %9.3f%n", name, avg(xs), pct(xs, 50), pct(xs, 95), Collections.max(xs));
    }

    private static double avg(List<Double> xs) {
        return xs.isEmpty() ? 0 : xs.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    private static double pct(List<Double> xs, int p) {
        if (xs.isEmpty()) return 0;
        List<Double> s = new ArrayList<>(xs);
        Collections.sort(s);
        return s.get(Math.min(s.size() - 1, (int) Math.ceil(p / 100.0 * s.size()) - 1));
    }

    private static int arg(String[] args, int i, int def) {
        return args.length > i ? Integer.parseInt(args[i]) : def;
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
