package org.example.problems;

import org.example.core.Bench;
import org.example.core.Db;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P11: deadlock.
 * Bài toán: chuyển tiền giữa các tài khoản. Một lần chuyển = 1 transaction gồm 2 câu UPDATE:
 * trừ tài khoản gửi, cộng tài khoản nhận. Giữa 2 câu "xử lý" {@code workMs} ms.
 *
 * Lệnh:
 *   pair [workMs]                              2 người chuyển ngược chiều nhau (1→2 và 2→1) cùng lúc (mặc định 200 ms)
 *   load naive|retry|ordered [threads] [transfers] [accounts] [workMs]
 *                                              nhiều người chuyển ngẫu nhiên giữa ít tài khoản
 *                                              (mặc định 10 luồng × 20 lần, 10 tài khoản, 5 ms)
 *   all [threads] [transfers] [accounts] [workMs]   chạy load với cả 3 cách
 *   clean                                      xoá bảng nháp
 * Ví dụ Program arguments: "P11 pair", "P11 load naive", "P11 all"
 *
 *   naive    khoá theo thứ tự "gửi trước, nhận sau" → có thể deadlock; lỗi thì bỏ
 *   retry    như naive, nhưng gặp lỗi deadlock (40P01) thì chạy lại transaction
 *   ordered  luôn khoá tài khoản có id nhỏ trước → không thể deadlock
 */
public class P11_Deadlock {

    private static final Path RESULT_FILE = Path.of("results", "P11.csv");
    private static final long INITIAL_BALANCE = 1_000;
    private static final int MAX_ATTEMPTS = 20;

    private static int workMs;

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "pair";
        switch (cmd) {
            case "pair" -> {
                workMs = args.length > 1 ? Integer.parseInt(args[1]) : 200;
                pair();
            }
            case "load" -> {
                String mode = args.length > 1 ? args[1] : "naive";
                int threads = args.length > 2 ? Integer.parseInt(args[2]) : 10;
                int transfers = args.length > 3 ? Integer.parseInt(args[3]) : 20;
                int accounts = args.length > 4 ? Integer.parseInt(args[4]) : 10;
                workMs = args.length > 5 ? Integer.parseInt(args[5]) : 5;
                printLoadHeader(threads, transfers, accounts);
                load(mode, threads, transfers, accounts);
            }
            case "all" -> {
                int threads = args.length > 1 ? Integer.parseInt(args[1]) : 10;
                int transfers = args.length > 2 ? Integer.parseInt(args[2]) : 20;
                int accounts = args.length > 3 ? Integer.parseInt(args[3]) : 10;
                workMs = args.length > 4 ? Integer.parseInt(args[4]) : 5;
                printLoadHeader(threads, transfers, accounts);
                for (String mode : List.of("naive", "retry", "ordered")) load(mode, threads, transfers, accounts);
            }
            case "clean" -> {
                exec("DROP TABLE IF EXISTS p11_accounts");
                System.out.println("Đã xoá p11_accounts");
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (pair | load naive|retry|ordered | all | clean)");
        }
    }

    // ================= hai người chuyển ngược chiều =================

    static void pair() throws Exception {
        setup(2);
        System.out.printf("Tài khoản 1 và 2 mỗi tài khoản %,d. Cùng lúc: A chuyển 1→2 (100), B chuyển 2→1 (50).%n", INITIAL_BALANCE);
        System.out.printf("Mỗi người: UPDATE tài khoản gửi → chờ %d ms → UPDATE tài khoản nhận → COMMIT.%n%n", workMs);

        String[] names = {"A (1→2)", "B (2→1)"};
        long[][] moves = {{1, 2, 100}, {2, 1, 50}};
        String[] outcome = new String[2];
        double[] ms = new double[2];

        List<Connection> conns = List.of(Db.connect(), Db.connect());
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 2; i++) {
                int k = i;
                pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    long t0 = System.nanoTime();
                    try {
                        transfer(conns.get(k), moves[k][0], moves[k][1], moves[k][2], false);
                        outcome[k] = "COMMIT thành công";
                    } catch (SQLException e) {
                        outcome[k] = "LỖI " + e.getSQLState() + "\n" + indent(e.getMessage());
                    }
                    ms[k] = (System.nanoTime() - t0) / 1e6;
                    return null;
                });
            }
            ready.await();
            start.countDown();
        }
        for (Connection c : conns) c.close();

        for (int i = 0; i < 2; i++) System.out.printf("%s: %,.0f ms, %s%n%n", names[i], ms[i], outcome[i]);
        printBalances();
        System.out.println("Xem log của PostgreSQL: docker logs dblab-pg 2>&1 | grep -B 2 -A 12 \"deadlock detected\" | tail -n 30");
    }

    // ================= nhiều người chuyển ngẫu nhiên =================

    static void printLoadHeader(int threads, int transfers, int accounts) {
        System.out.printf("%d luồng × %d lần chuyển ngẫu nhiên giữa %d tài khoản, chờ %d ms giữa 2 câu UPDATE.%n",
                threads, transfers, accounts, workMs);
        System.out.printf("Tổng tiền phải luôn bằng %,d.%n%n", accounts * INITIAL_BALANCE);
        System.out.printf("%-8s %10s %10s %10s %10s %10s %12s %10s%n",
                "Cách", "Thành công", "Thất bại", "Deadlock", "Thử lại", "ms", "Tổng tiền", "Đúng");
    }

    static void load(String mode, int threads, int transfers, int accounts) throws Exception {
        if (!List.of("naive", "retry", "ordered").contains(mode)) {
            System.out.println("Cách không hợp lệ: " + mode + " (naive | retry | ordered)");
            return;
        }
        setup(accounts);
        AtomicInteger ok = new AtomicInteger(), failed = new AtomicInteger(),
                deadlocks = new AtomicInteger(), retries = new AtomicInteger();

        List<Connection> conns = new ArrayList<>();
        for (int i = 0; i < threads; i++) conns.add(Db.connect());
        CountDownLatch ready = new CountDownLatch(threads), start = new CountDownLatch(1);

        long t0;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                Connection c = conns.get(i);
                pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    ThreadLocalRandom r = ThreadLocalRandom.current();
                    for (int n = 0; n < transfers; n++) {
                        long from = 1 + r.nextInt(accounts), to;
                        do to = 1 + r.nextInt(accounts); while (to == from);
                        long amount = 1 + r.nextInt(10);
                        for (int attempt = 1; ; attempt++) {
                            try {
                                transfer(c, from, to, amount, mode.equals("ordered"));
                                ok.incrementAndGet();
                                break;
                            } catch (SQLException e) {
                                if ("40P01".equals(e.getSQLState())) deadlocks.incrementAndGet();
                                if (mode.equals("retry") && "40P01".equals(e.getSQLState()) && attempt < MAX_ATTEMPTS) {
                                    retries.incrementAndGet();
                                    Thread.sleep(r.nextInt(1, 11));       // chờ ngẫu nhiên rồi thử lại
                                    continue;
                                }
                                failed.incrementAndGet();
                                break;
                            }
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
        for (Connection c : conns) c.close();

        long total;
        String scale;
        try (Connection c = Db.connect()) {
            total = queryLong(c, "SELECT sum(balance) FROM p11_accounts");
            scale = Bench.detectScale(c).name();
        }
        boolean correct = total == accounts * INITIAL_BALANCE;
        System.out.printf("%-8s %10d %10d %10d %10d %,10.0f %,12d %10s%n", mode, ok.get(), failed.get(),
                deadlocks.get(), retries.get(), ms, total, correct ? "có" : "KHÔNG");
        Bench.appendCsv(RESULT_FILE, "time,scale,mode,threads,transfers,accounts,work_ms,ok,failed,deadlocks,retries,ms,total",
                "%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%.0f,%d".formatted(scale, mode, threads, transfers, accounts, workMs,
                        ok.get(), failed.get(), deadlocks.get(), retries.get(), ms, total));
    }

    // ================= một lần chuyển tiền =================

    /**
     * Trừ {@code from}, cộng {@code to} trong 1 transaction.
     * ordered = false: UPDATE tài khoản gửi trước (thứ tự phụ thuộc chiều chuyển → 2 chiều ngược nhau khoá ngược thứ tự).
     * ordered = true : UPDATE tài khoản có id nhỏ trước, bất kể chiều chuyển.
     */
    static void transfer(Connection c, long from, long to, long amount, boolean ordered) throws Exception {
        long first = ordered ? Math.min(from, to) : from;
        long second = first == from ? to : from;
        c.setAutoCommit(false);
        try {
            move(c, first, first == from ? -amount : amount);
            if (workMs > 0) Thread.sleep(workMs);
            move(c, second, second == from ? -amount : amount);
            c.commit();
        } catch (Exception e) {
            c.rollback();
            throw e;
        }
    }

    private static void move(Connection c, long account, long delta) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE p11_accounts SET balance = balance + ? WHERE id = ?")) {
            ps.setLong(1, delta);
            ps.setLong(2, account);
            ps.executeUpdate();
        }
    }

    // ================= tiện ích =================

    private static void setup(int accounts) throws SQLException {
        exec("DROP TABLE IF EXISTS p11_accounts",
             "CREATE TABLE p11_accounts (id bigint PRIMARY KEY, balance bigint NOT NULL)",
             "INSERT INTO p11_accounts SELECT g, " + INITIAL_BALANCE + " FROM generate_series(1, " + accounts + ") g");
    }

    private static void printBalances() throws SQLException {
        try (Connection c = Db.connect()) {
            Db.print(c, "SELECT id, balance FROM p11_accounts ORDER BY id");
            System.out.printf("Tổng tiền: %,d (phải bằng %,d)%n%n",
                    queryLong(c, "SELECT sum(balance) FROM p11_accounts"), 2 * INITIAL_BALANCE);
        }
    }

    private static long queryLong(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void exec(String... sqls) throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement()) {
            for (String sql : sqls) st.execute(sql);
        }
    }

    private static String indent(String s) {
        return s == null ? "" : "    " + s.replace("\n", "\n    ");
    }
}
