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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P10: lost update.
 * Bài toán: flash sale, 1 sản phẩm còn {@code stock} cái, {@code buyers} người bấm "Mua" cùng lúc, mỗi người mua 1 cái.
 * Đúng phải là: đúng {@code stock} người mua được, số còn lại báo hết hàng, tồn kho về 0, số dòng bán = số người mua được.
 *
 * Mỗi người mua = 1 virtual thread với 1 connection riêng. Tất cả mở connection trước, rồi cùng xuất phát một lúc.
 * Giữa lúc đọc tồn kho và lúc ghi, mỗi người "xử lý nghiệp vụ" {@code workMs} ms (tính giá, kiểm tra khuyến mãi...).
 *
 * Lệnh:
 *   all [buyers] [stock] [workMs]   chạy cả 5 cách (mặc định 50 người, tồn kho 20, 5 ms)
 *   naive | atomic | forupdate | optimistic | serializable [buyers] [stock] [workMs]   chạy 1 cách
 *   observe [buyers] [stock] [workMs]   chạy forupdate (mặc định xử lý 300 ms), mỗi giây in ai đang giữ khoá / đang chờ
 *   clean                           xoá 2 bảng nháp
 * Ví dụ Program arguments: "P10 all", "P10 naive", "P10 all 50 20 0", "P10 observe"
 *
 * Số người mua tối đa ~90: mỗi người giữ 1 connection, PostgreSQL mặc định max_connections = 100 (P14).
 */
public class P10_LostUpdate {

    private static final Path RESULT_FILE = Path.of("results", "P10.csv");
    private static final int MAX_ATTEMPTS = 200;

    /** Một cách mua. Trả về true nếu mua được, false nếu hết hàng. */
    interface Buy {
        boolean buy(Connection c, int buyer) throws Exception;
    }

    record Method(String name, String description, Buy buy) {}

    private static final List<Method> METHODS = List.of(
            new Method("naive", "Đọc rồi ghi giá trị tính trong app", P10_LostUpdate::naive),
            new Method("atomic", "UPDATE ... SET stock = stock - 1 WHERE stock > 0", P10_LostUpdate::atomic),
            new Method("forupdate", "SELECT ... FOR UPDATE rồi mới ghi", P10_LostUpdate::forUpdate),
            new Method("optimistic", "Cột version, ghi kèm WHERE version = ?, sai thì thử lại", P10_LostUpdate::optimistic),
            new Method("serializable", "SERIALIZABLE, lỗi 40001 thì thử lại", P10_LostUpdate::serializable));

    private static int workMs;
    private static boolean observe;
    private static final AtomicLong retries = new AtomicLong();

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "all";
        int buyers = args.length > 1 ? Integer.parseInt(args[1]) : 50;
        int stock = args.length > 2 ? Integer.parseInt(args[2]) : 20;
        workMs = args.length > 3 ? Integer.parseInt(args[3]) : (cmd.equals("observe") ? 300 : 5);

        if (cmd.equals("clean")) {
            exec("DROP TABLE IF EXISTS p10_sales, p10_products");
            System.out.println("Đã xoá p10_sales, p10_products");
            return;
        }
        observe = cmd.equals("observe");
        String name = observe ? "forupdate" : cmd;
        List<Method> toRun = cmd.equals("all") ? METHODS
                : METHODS.stream().filter(m -> m.name().equals(name)).toList();
        if (toRun.isEmpty()) {
            System.out.println("Lệnh không hợp lệ: " + cmd + " (all | naive | atomic | forupdate | optimistic | serializable | observe | clean)");
            return;
        }

        System.out.printf("%d người cùng mua 1 sản phẩm còn %d cái, mỗi người xử lý nghiệp vụ %d ms giữa đọc và ghi.%n",
                buyers, stock, workMs);
        System.out.printf("Đúng phải là: %d mua được, %d hết hàng, tồn kho cuối = 0, số dòng bán = %d.%n%n",
                Math.min(buyers, stock), Math.max(0, buyers - stock), Math.min(buyers, stock));
        System.out.printf("%-13s %8s %8s %6s %9s %9s %8s %8s %8s %9s %6s%n", "Cách", "Mua được", "Hết hàng", "Lỗi",
                "Tồn cuối", "Dòng bán", "Bán lố", "Mất cập", "Thử lại", "ms", "Đúng");

        for (Method m : toRun) run(m, buyers, stock);

        System.out.println("""

                Bán lố  = số người mua được vượt quá tồn kho ban đầu.
                Mất cập = số lần trừ kho bị ghi đè: người mua được - (tồn đầu - tồn cuối).
                2 bảng nháp được giữ lại để xem bằng SQL. Xoá bằng: P10 clean""");
    }

    // ================= chạy một cách =================

    static void run(Method m, int buyers, int stock) throws Exception {
        setup(stock);
        retries.set(0);

        List<Connection> conns = new ArrayList<>();
        for (int i = 0; i < buyers; i++) conns.add(Db.connect());   // mở trước, không tính giờ

        AtomicInteger bought = new AtomicInteger(), soldOut = new AtomicInteger(), errors = new AtomicInteger();
        ConcurrentHashMap<String, Integer> errorKinds = new ConcurrentHashMap<>();
        CountDownLatch ready = new CountDownLatch(buyers), start = new CountDownLatch(1);

        long t0;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < buyers; i++) {
                int buyer = i + 1;
                Connection c = conns.get(i);
                pool.submit(() -> {
                    ready.countDown();
                    start.await();                                   // mọi người xuất phát cùng lúc
                    try {
                        if (m.buy().buy(c, buyer)) bought.incrementAndGet();
                        else soldOut.incrementAndGet();
                    } catch (Exception e) {
                        errors.incrementAndGet();
                        errorKinds.merge(e.getClass().getSimpleName() + ": " + firstLine(e.getMessage()), 1, Integer::sum);
                    }
                    return null;
                });
            }
            ready.await();
            t0 = System.nanoTime();
            start.countDown();
            if (observe) Thread.ofVirtual().start(() -> monitor(t0, pool));
        }                                                            // close() = chờ mọi người xong
        double ms = (System.nanoTime() - t0) / 1e6;
        for (Connection c : conns) c.close();

        int finalStock;
        long sales;
        try (Connection c = Db.connect()) {
            finalStock = (int) queryLong(c, "SELECT stock FROM p10_products WHERE id = 1");
            sales = queryLong(c, "SELECT count(*) FROM p10_sales");
        }
        int b = bought.get();
        int oversold = Math.max(0, b - stock);
        int lost = b - (stock - finalStock);
        boolean ok = b == Math.min(buyers, stock) && finalStock == stock - b && sales == b && errors.get() == 0;

        System.out.printf("%-13s %8d %8d %6d %9d %9d %8d %8d %8d %9.0f %6s%n", m.name(), b, soldOut.get(), errors.get(),
                finalStock, sales, oversold, lost, retries.get(), ms, ok ? "có" : "KHÔNG");
        errorKinds.forEach((k, v) -> System.out.printf("    lỗi x%d: %s%n", v, k));

        try (Connection c = Db.connect()) {
            Bench.appendCsv(RESULT_FILE, "time,scale,method,buyers,stock,work_ms,bought,sold_out,errors,final_stock,sales,retries,ms",
                    "%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.0f".formatted(Bench.detectScale(c).name(), m.name(), buyers, stock,
                            workMs, b, soldOut.get(), errors.get(), finalStock, sales, retries.get(), ms));
        }
    }

    private static void setup(int stock) throws SQLException {
        exec("DROP TABLE IF EXISTS p10_sales, p10_products",
             """
             CREATE TABLE p10_products (
                 id      bigint  PRIMARY KEY,
                 name    text    NOT NULL,
                 stock   integer NOT NULL CHECK (stock >= 0),
                 version integer NOT NULL DEFAULT 0
             )""",
             """
             CREATE TABLE p10_sales (
                 id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                 product_id bigint      NOT NULL REFERENCES p10_products (id),
                 buyer      integer     NOT NULL,
                 created_at timestamptz NOT NULL DEFAULT clock_timestamp()
             )""",
             "INSERT INTO p10_products (id, name, stock) VALUES (1, 'Flash sale', " + stock + ")");
    }

    // ================= 5 cách mua =================

    /** Cách sai: đọc tồn kho, tính trong app, ghi đè giá trị mới. Mỗi câu tự commit. */
    static boolean naive(Connection c, int buyer) throws Exception {
        int stock = (int) queryLong(c, "SELECT stock FROM p10_products WHERE id = 1");
        if (stock <= 0) return false;
        work();
        update(c, "UPDATE p10_products SET stock = ? WHERE id = 1", stock - 1);
        sale(c, buyer);
        return true;
    }

    /** Sửa 1: để database tự trừ và tự kiểm tra trong cùng một câu. */
    static boolean atomic(Connection c, int buyer) throws Exception {
        work();                                                   // nghiệp vụ làm trước, chưa giữ khoá gì
        c.setAutoCommit(false);
        try {
            int n = update(c, "UPDATE p10_products SET stock = stock - 1 WHERE id = 1 AND stock > 0");
            if (n == 0) {
                c.rollback();
                return false;
            }
            sale(c, buyer);
            c.commit();
            return true;
        } catch (Exception e) {
            c.rollback();
            throw e;
        }
    }

    /** Sửa 2: khoá dòng khi đọc, người khác phải chờ tới khi commit. */
    static boolean forUpdate(Connection c, int buyer) throws Exception {
        c.setAutoCommit(false);
        try {
            int stock = (int) queryLong(c, "SELECT stock FROM p10_products WHERE id = 1 FOR UPDATE");
            if (stock <= 0) {
                c.rollback();
                return false;
            }
            work();                                               // đang giữ khoá trong lúc xử lý
            update(c, "UPDATE p10_products SET stock = ? WHERE id = 1", stock - 1);
            sale(c, buyer);
            c.commit();
            return true;
        } catch (Exception e) {
            c.rollback();
            throw e;
        }
    }

    /** Sửa 3: không khoá khi đọc; lúc ghi kiểm tra version còn như lúc đọc không, không thì đọc lại và thử lại. */
    static boolean optimistic(Connection c, int buyer) throws Exception {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            c.setAutoCommit(true);
            int stock, version;
            try (PreparedStatement ps = c.prepareStatement("SELECT stock, version FROM p10_products WHERE id = 1");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                stock = rs.getInt(1);
                version = rs.getInt(2);
            }
            if (stock <= 0) return false;
            work();

            c.setAutoCommit(false);
            try {
                int n = update(c, "UPDATE p10_products SET stock = ?, version = version + 1 WHERE id = 1 AND version = ?",
                        stock - 1, version);
                if (n == 1) {
                    sale(c, buyer);
                    c.commit();
                    return true;
                }
                c.rollback();                                     // có người ghi trước → thử lại
                retries.incrementAndGet();
                backoff();
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
        throw new IllegalStateException("quá " + MAX_ATTEMPTS + " lần thử");
    }

    /** Sửa 4: code giống hệt cách sai, nhưng chạy SERIALIZABLE; database phát hiện xung đột và báo lỗi 40001 để thử lại. */
    static boolean serializable(Connection c, int buyer) throws Exception {
        c.setAutoCommit(false);
        c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                int stock = (int) queryLong(c, "SELECT stock FROM p10_products WHERE id = 1");
                if (stock <= 0) {
                    c.commit();
                    return false;
                }
                work();
                update(c, "UPDATE p10_products SET stock = ? WHERE id = 1", stock - 1);
                sale(c, buyer);
                c.commit();
                return true;
            } catch (SQLException e) {
                c.rollback();
                if (!"40001".equals(e.getSQLState())) throw e;    // 40001 = serialization_failure → thử lại
                retries.incrementAndGet();
                backoff();
            }
        }
        throw new IllegalStateException("quá " + MAX_ATTEMPTS + " lần thử");
    }

    // ================= quan sát hàng chờ khoá =================

    private static final String ACTIVITY_SQL = """
            SELECT state, coalesce(wait_event_type, '') AS wait_event_type, coalesce(wait_event, '') AS wait_event, count(*)
            FROM pg_stat_activity
            WHERE datname = current_database() AND query LIKE '%p10_products%' AND pid <> pg_backend_pid()
            GROUP BY 1, 2, 3 ORDER BY 4 DESC""";

    /** Mỗi giây chụp pg_stat_activity từ một connection riêng, tới khi mọi người mua xong. */
    private static void monitor(long t0, ExecutorService pool) {
        try (Connection c = Db.connect()) {
            while (!pool.isTerminated()) {
                Thread.sleep(1000);
                if (pool.isTerminated()) break;
                System.out.printf("--- giây %.1f ---%n", (System.nanoTime() - t0) / 1e9);
                try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(ACTIVITY_SQL)) {
                    while (rs.next())
                        System.out.printf("    %-20s %-6s %-14s %3d%n", rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4));
                }
            }
        } catch (Exception e) {
            System.out.println("monitor lỗi: " + e.getMessage());
        }
    }

    // ================= tiện ích =================

    private static void work() throws InterruptedException {
        if (workMs > 0) Thread.sleep(workMs);
    }

    /** Chờ ngẫu nhiên 1–5 ms trước khi thử lại, để các người thử lại không va nhau đúng cùng lúc. */
    private static void backoff() throws InterruptedException {
        Thread.sleep(ThreadLocalRandom.current().nextInt(1, 6));
    }

    private static void sale(Connection c, int buyer) throws SQLException {
        update(c, "INSERT INTO p10_sales (product_id, buyer) VALUES (1, ?)", buyer);
    }

    private static int update(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            return ps.executeUpdate();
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

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
