package org.example.problems;

import org.example.core.Bench;
import org.example.core.Db;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P08: N+1 query.
 * Bài toán: màn hình "đơn gần đây của khách" hiện N đơn mới nhất, mỗi đơn kèm các dòng hàng và tên sản phẩm.
 * Lệnh:
 *   compare [n]   lấy n đơn (mặc định 50) bằng 3 cách: N+1, JOIN, = ANY(?); đếm số câu và đo thời gian
 *   sizes         lặp lại với n = 10, 50, 200, 1000
 *   stats         N+1 nhìn từ phía database (pg_stat_statements)
 * Ví dụ Program arguments: "P08 compare", "P08 compare 200", "P08 sizes", "P08 stats"
 */
public class P08_NPlusOne {

    private static final long CUSTOMER = 1;
    private static final double REMOTE_RTT_MS = 1.0;          // giả định khi app và database ở 2 máy khác nhau
    private static final Path RESULT_FILE = Path.of("results", "P08.csv");

    record Item(long productId, String productName, int quantity, BigDecimal unitPrice) {}

    record Order(long id, String status, BigDecimal total, OffsetDateTime createdAt, List<Item> items) {}

    /** Một cách lấy dữ liệu. */
    interface Loader {
        List<Order> load(Connection c, int n) throws SQLException;
    }

    record Method(String name, Loader loader) {}

    private static final List<Method> METHODS = List.of(
            new Method("N+1", P08_NPlusOne::nPlusOne),
            new Method("JOIN", P08_NPlusOne::join),
            new Method("ANY", P08_NPlusOne::any));

    /** Số câu SQL đã gửi tới database (mỗi câu = 1 round-trip). */
    private static int queries;

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "compare";
        switch (cmd) {
            case "compare" -> compare(args.length > 1 ? Integer.parseInt(args[1]) : 50);
            case "sizes" -> sizes();
            case "stats" -> stats();
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (compare [n] | sizes | stats)");
        }
    }

    // ================= 3 cách lấy dữ liệu =================

    private static final String SQL_ORDERS = """
            SELECT /* P08 orders */ id, status, total_amount, created_at
            FROM orders WHERE customer_id = ?
            ORDER BY created_at DESC, id DESC LIMIT ?""";

    // ---- Cách 1: N+1. Giống code ORM lazy loading: lấy đơn, rồi từng đơn lấy item, rồi từng item lấy sản phẩm ----

    private static final String SQL_ITEMS_ONE = """
            SELECT /* P08 items_one */ product_id, quantity, unit_price
            FROM order_items WHERE order_id = ? ORDER BY id""";
    private static final String SQL_PRODUCT_ONE = """
            SELECT /* P08 product_one */ name FROM products WHERE id = ?""";

    static List<Order> nPlusOne(Connection c, int n) throws SQLException {
        List<Order> result = new ArrayList<>();
        for (Order o : loadOrders(c, n)) {                                   // 1 câu
            List<Item> items = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(SQL_ITEMS_ONE)) { // + 1 câu cho mỗi đơn
                ps.setLong(1, o.id());
                queries++;
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long productId = rs.getLong(1);
                        items.add(new Item(productId, productName(c, productId), rs.getInt(2), rs.getBigDecimal(3)));
                    }
                }
            }
            result.add(withItems(o, items));
        }
        return result;
    }

    private static String productName(Connection c, long productId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(SQL_PRODUCT_ONE)) {    // + 1 câu cho mỗi item
            ps.setLong(1, productId);
            queries++;
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    // ---- Cách 2: JOIN. 1 câu; LIMIT trên đơn (subquery) TRƯỚC khi JOIN ----

    private static final String SQL_JOIN = """
            SELECT /* P08 join */ o.id, o.status, o.total_amount, o.created_at,
                   oi.product_id, p.name, oi.quantity, oi.unit_price
            FROM (SELECT id, status, total_amount, created_at
                  FROM orders WHERE customer_id = ?
                  ORDER BY created_at DESC, id DESC LIMIT ?) o
            JOIN order_items oi ON oi.order_id = o.id
            JOIN products p ON p.id = oi.product_id
            ORDER BY o.created_at DESC, o.id DESC, oi.id""";

    static List<Order> join(Connection c, int n) throws SQLException {
        Map<Long, Order> orders = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(SQL_JOIN)) {
            ps.setLong(1, CUSTOMER);
            ps.setInt(2, n);
            queries++;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    // Mỗi dòng = 1 item; thông tin đơn lặp lại ở mọi dòng của cùng đơn
                    Order o = orders.computeIfAbsent(rs.getLong(1), id -> {
                        try {
                            return new Order(id, rs.getString(2), rs.getBigDecimal(3),
                                    rs.getObject(4, OffsetDateTime.class), new ArrayList<>());
                        } catch (SQLException e) {
                            throw new RuntimeException(e);
                        }
                    });
                    o.items().add(new Item(rs.getLong(5), rs.getString(6), rs.getInt(7), rs.getBigDecimal(8)));
                }
            }
        }
        return new ArrayList<>(orders.values());
    }

    // ---- Cách 3: = ANY(?). 3 câu: đơn, item của mọi đơn, sản phẩm của mọi item ----

    private static final String SQL_ITEMS_ANY = """
            SELECT /* P08 items_any */ order_id, product_id, quantity, unit_price
            FROM order_items WHERE order_id = ANY (?) ORDER BY order_id, id""";
    private static final String SQL_PRODUCTS_ANY = """
            SELECT /* P08 products_any */ id, name FROM products WHERE id = ANY (?)""";

    static List<Order> any(Connection c, int n) throws SQLException {
        List<Order> orders = loadOrders(c, n);                               // câu 1

        // câu 2: item của tất cả đơn
        Map<Long, List<long[]>> rawItems = new HashMap<>();                  // order_id -> [product_id, quantity]
        Map<Long, List<BigDecimal>> prices = new HashMap<>();
        Set<Long> productIds = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement(SQL_ITEMS_ANY)) {
            ps.setArray(1, longArray(c, orders.stream().map(Order::id).toList()));
            queries++;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long orderId = rs.getLong(1), productId = rs.getLong(2);
                    rawItems.computeIfAbsent(orderId, k -> new ArrayList<>()).add(new long[]{productId, rs.getInt(3)});
                    prices.computeIfAbsent(orderId, k -> new ArrayList<>()).add(rs.getBigDecimal(4));
                    productIds.add(productId);
                }
            }
        }

        // câu 3: tên của tất cả sản phẩm (mỗi sản phẩm 1 lần dù xuất hiện ở nhiều item)
        Map<Long, String> names = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(SQL_PRODUCTS_ANY)) {
            ps.setArray(1, longArray(c, new ArrayList<>(productIds)));
            queries++;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) names.put(rs.getLong(1), rs.getString(2));
            }
        }

        // ghép trong Java
        List<Order> result = new ArrayList<>();
        for (Order o : orders) {
            List<Item> items = new ArrayList<>();
            List<long[]> raw = rawItems.getOrDefault(o.id(), List.of());
            List<BigDecimal> pr = prices.getOrDefault(o.id(), List.of());
            for (int i = 0; i < raw.size(); i++) {
                long productId = raw.get(i)[0];
                items.add(new Item(productId, names.get(productId), (int) raw.get(i)[1], pr.get(i)));
            }
            result.add(withItems(o, items));
        }
        return result;
    }

    private static List<Order> loadOrders(Connection c, int n) throws SQLException {
        List<Order> orders = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(SQL_ORDERS)) {
            ps.setLong(1, CUSTOMER);
            ps.setInt(2, n);
            queries++;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    orders.add(new Order(rs.getLong(1), rs.getString(2), rs.getBigDecimal(3),
                            rs.getObject(4, OffsetDateTime.class), List.of()));
                }
            }
        }
        return orders;
    }

    private static Order withItems(Order o, List<Item> items) {
        return new Order(o.id(), o.status(), o.total(), o.createdAt(), items);
    }

    private static Array longArray(Connection c, List<Long> ids) throws SQLException {
        return c.createArrayOf("bigint", ids.toArray(new Long[0]));
    }

    // ================= so 3 cách =================

    record Measure(String method, int n, int orders, int items, int queries, double medianMs) {}

    static Measure measure(Connection c, Method m, int n, List<Order> expected) throws SQLException {
        List<Order> got = null;
        List<Double> times = new ArrayList<>();
        int q = 0;
        for (int run = 0; run < 7; run++) {                   // 2 lần khởi động, 5 lần đo
            queries = 0;
            long t0 = System.nanoTime();
            got = m.loader().load(c, n);
            double ms = (System.nanoTime() - t0) / 1e6;
            q = queries;
            if (run >= 2) times.add(ms);
        }
        if (expected != null && !expected.equals(got))
            throw new IllegalStateException(m.name() + " trả kết quả KHÁC cách N+1");
        int items = got.stream().mapToInt(o -> o.items().size()).sum();
        return new Measure(m.name(), n, got.size(), items, q, median(times));
    }

    static void compare(int n) throws Exception {
        try (Connection c = Db.connect()) {
            String scale = Bench.detectScale(c).name();
            double rtt = roundTripMs(c);
            System.out.printf("Khách %d, %d đơn mới nhất kèm item và tên sản phẩm. Round-trip SELECT 1: %.3f ms%n%n",
                    CUSTOMER, n, rtt);
            System.out.printf("%-6s %6s %6s %8s %10s %12s %22s%n",
                    "Cách", "Đơn", "Item", "Số câu", "ms", "ms / câu", "Ước tính RTT 1 ms");

            List<Order> expected = null;
            for (Method m : METHODS) {
                Measure r = measure(c, m, n, expected);
                if (expected == null) expected = m.loader().load(c, n);
                double remote = r.medianMs() + r.queries() * (REMOTE_RTT_MS - rtt);
                System.out.printf("%-6s %6d %6d %8d %10.2f %12.3f %19.0f ms%n",
                        r.method(), r.orders(), r.items(), r.queries(), r.medianMs(), r.medianMs() / r.queries(), remote);
                Bench.appendCsv(RESULT_FILE, "time,scale,method,n,orders,items,queries,ms,remote_ms",
                        "%s,%s,%d,%d,%d,%d,%.2f,%.0f".formatted(scale, r.method(), n, r.orders(), r.items(),
                                r.queries(), r.medianMs(), remote));
            }
            System.out.println("\n3 cách trả về cùng kết quả (đã so từng đơn, từng item).");
            System.out.printf("Ước tính RTT 1 ms = ms đo được + số câu × (1 ms - %.3f ms).%n", rtt);
        }
    }

    // ================= tăng số đơn =================

    static void sizes() throws Exception {
        try (Connection c = Db.connect()) {
            double rtt = roundTripMs(c);
            System.out.printf("Round-trip SELECT 1: %.3f ms. Cột (RTT 1 ms) là ước tính khi database ở máy khác.%n%n", rtt);
            System.out.printf("%6s %6s | %8s %10s %12s | %10s %12s | %10s %12s%n", "Đơn", "Item",
                    "N+1 câu", "N+1 ms", "(RTT 1 ms)", "JOIN ms", "(RTT 1 ms)", "ANY ms", "(RTT 1 ms)");
            for (int n : List.of(10, 50, 200, 1000)) {
                Measure a = measure(c, METHODS.get(0), n, null);
                List<Order> expected = METHODS.get(0).loader().load(c, n);
                Measure b = measure(c, METHODS.get(1), n, expected);
                Measure d = measure(c, METHODS.get(2), n, expected);
                System.out.printf("%6d %6d | %8d %10.2f %12.0f | %10.2f %12.1f | %10.2f %12.1f%n", n, a.items(),
                        a.queries(), a.medianMs(), remote(a, rtt),
                        b.medianMs(), remote(b, rtt), d.medianMs(), remote(d, rtt));
            }
        }
    }

    private static double remote(Measure m, double rtt) {
        return m.medianMs() + m.queries() * (REMOTE_RTT_MS - rtt);
    }

    // ================= nhìn từ phía database =================

    private static final String STATS_SQL = """
            SELECT queryid, calls, rows, total_exec_time + total_plan_time AS server_ms, query
            FROM pg_stat_statements
            WHERE query LIKE '%/* P08 %' AND query NOT LIKE '%pg_stat_statements%' AND toplevel""";

    record Stat(long calls, long rows, double serverMs, String query) {}

    static void stats() throws Exception {
        try (Connection c = Db.connect()) {
            for (Method m : METHODS) m.loader().load(c, 50);          // khởi động

            Map<String, Double> appMs = new LinkedHashMap<>();
            Map<Long, Stat> before = snapshot(c);
            for (Method m : METHODS) {
                queries = 0;
                long t0 = System.nanoTime();
                m.loader().load(c, 50);
                appMs.put(m.name(), (System.nanoTime() - t0) / 1e6);
            }
            Map<Long, Stat> after = snapshot(c);

            System.out.println("Mỗi cách chạy 1 lần với 50 đơn. Số liệu = pg_stat_statements sau − trước.\n");
            System.out.printf("%-14s %8s %8s %12s %14s%n", "Câu", "calls", "rows", "server ms", "rows / call");
            for (Map.Entry<Long, Stat> e : after.entrySet()) {
                Stat a = e.getValue(), b = before.getOrDefault(e.getKey(), new Stat(0, 0, 0, a.query()));
                long calls = a.calls() - b.calls();
                if (calls == 0) continue;
                long rows = a.rows() - b.rows();
                String name = a.query().replaceAll("(?s).*/\\* P08 (\\w+) \\*/.*", "$1");
                System.out.printf("%-14s %8d %8d %12.3f %14.1f%n", name, calls, rows, a.serverMs() - b.serverMs(),
                        (double) rows / calls);
            }
            System.out.println();
            appMs.forEach((k, v) -> System.out.printf("Thời gian phía app %-5s %8.2f ms%n", k, v));
        }
    }

    private static Map<Long, Stat> snapshot(Connection c) throws SQLException {
        Map<Long, Stat> map = new LinkedHashMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(STATS_SQL + " ORDER BY calls DESC")) {
            while (rs.next())
                map.put(rs.getLong(1), new Stat(rs.getLong(2), rs.getLong(3), rs.getDouble(4), rs.getString(5)));
        }
        return map;
    }

    // ================= tiện ích =================

    /** Thời gian 1 round-trip: gửi SELECT 1 và nhận kết quả, trung vị 500 lần. */
    private static double roundTripMs(Connection c) throws SQLException {
        List<Double> times = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT 1")) {
            for (int i = 0; i < 600; i++) {
                long t0 = System.nanoTime();
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                }
                if (i >= 100) times.add((System.nanoTime() - t0) / 1e6);
            }
        }
        return median(times);
    }

    private static double median(List<Double> xs) {
        List<Double> s = new ArrayList<>(xs);
        Collections.sort(s);
        return s.get(s.size() / 2);
    }
}
