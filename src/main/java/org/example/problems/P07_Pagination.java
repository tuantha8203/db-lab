package org.example.problems;

import org.example.core.Bench;
import org.example.core.Db;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P07: phân trang và đếm trên bảng lớn.
 * Lệnh:
 *   offset          lấy 1 trang 20 đơn ở các độ sâu khác nhau, OFFSET so với keyset
 *   walk [khách]    duyệt hết đơn của 1 khách, mỗi trang 100 đơn, OFFSET so với keyset (mặc định khách 1)
 *   change          thêm / xoá 5 đơn giữa trang 1 và trang 2, OFFSET so với keyset
 *   ties            100 000 dòng cùng created_at, keyset 1 cột so với keyset cặp (created_at, id)
 *   count           các cách đếm số đơn
 * Ví dụ Program arguments: "P07 offset", "P07 walk 1", "P07 change", "P07 ties", "P07 count"
 */
public class P07_Pagination {

    private static final Path RESULT_FILE = Path.of("results", "P07.csv");
    private static final String CSV_HEADER = "time,scale,test,param,offset_ms,keyset_ms";

    private static final String PAGE_OFFSET = """
            SELECT id, customer_id, status, total_amount, created_at
            FROM orders ORDER BY id DESC LIMIT 20 OFFSET ?""";
    private static final String PAGE_KEYSET = """
            SELECT id, customer_id, status, total_amount, created_at
            FROM orders WHERE id < ? ORDER BY id DESC LIMIT 20""";

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "offset";
        switch (cmd) {
            case "offset" -> offset();
            case "walk" -> walk(args.length > 1 ? Long.parseLong(args[1]) : 1);
            case "change" -> change();
            case "ties" -> ties();
            case "count" -> count();
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (offset | walk [khách] | change | ties | count)");
        }
    }

    // ================= một trang ở độ sâu khác nhau =================

    static void offset() throws Exception {
        try (Connection c = Db.connect()) {
            String scale = Bench.detectScale(c).name();
            long total = queryLong(c, "SELECT count(*) FROM orders");
            List<Long> depths = new ArrayList<>(List.of(0L, 1_000L, 10_000L, 100_000L, 1_000_000L, total / 2, total * 9 / 10));
            depths.removeIf(d -> d >= total);

            System.out.printf("orders: %,d đơn, mỗi trang 20 đơn, mới nhất trước (ORDER BY id DESC)%n%n", total);
            System.out.printf("%12s %8s %14s %14s %10s %8s%n", "Bỏ qua", "Trang", "OFFSET ms", "Keyset ms", "Chênh", "Khớp");

            for (long depth : depths) {
                // OFFSET: bỏ qua depth đơn đầu tiên
                List<Long> byOffset = null;
                List<Double> tOffset = new ArrayList<>();
                for (int run = 0; run < 4; run++) {              // lần đầu khởi động, không tính
                    long t0 = System.nanoTime();
                    byOffset = page(c, PAGE_OFFSET, depth);
                    if (run > 0) tOffset.add((System.nanoTime() - t0) / 1e6);
                }
                // Keyset: trang trước kết thúc ở đơn có id = (id đầu trang này + 1), nên lấy "id < đó"
                long cursor = byOffset.getFirst() + 1;
                List<Long> byKeyset = null;
                List<Double> tKeyset = new ArrayList<>();
                for (int run = 0; run < 4; run++) {
                    long t0 = System.nanoTime();
                    byKeyset = page(c, PAGE_KEYSET, cursor);
                    if (run > 0) tKeyset.add((System.nanoTime() - t0) / 1e6);
                }
                double mo = median(tOffset), mk = median(tKeyset);
                System.out.printf("%,12d %,8d %14.2f %14.2f %9.0fx %8s%n",
                        depth, depth / 20 + 1, mo, mk, mo / mk, byOffset.equals(byKeyset) ? "có" : "KHÔNG");
                Bench.appendCsv(RESULT_FILE, CSV_HEADER, "%s,page,%d,%.2f,%.2f".formatted(scale, depth, mo, mk));
            }
            System.out.println("\nKeyset lần đầu dùng id < " + (total + 1) + " hoặc bỏ điều kiện WHERE.");
        }
    }

    private static List<Long> page(Connection c, String sql, long param) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, param);
            List<Long> ids = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) ids.add(rs.getLong(1));
            }
            return ids;
        }
    }

    // ================= duyệt hết danh sách =================

    private static final int WALK_PAGE = 100;
    private static final long WALK_BUDGET_MS = 30_000;

    private static final String WALK_OFFSET = """
            SELECT id, created_at FROM orders WHERE customer_id = ?
            ORDER BY created_at DESC, id DESC LIMIT %d OFFSET ?""".formatted(WALK_PAGE);
    private static final String WALK_FIRST = """
            SELECT id, created_at FROM orders WHERE customer_id = ?
            ORDER BY created_at DESC, id DESC LIMIT %d""".formatted(WALK_PAGE);
    private static final String WALK_NEXT = """
            SELECT id, created_at FROM orders WHERE customer_id = ? AND (created_at, id) < (?, ?)
            ORDER BY created_at DESC, id DESC LIMIT %d""".formatted(WALK_PAGE);

    static void walk(long customerId) throws Exception {
        try (Connection c = Db.connect()) {
            String scale = Bench.detectScale(c).name();
            long exact = queryLong(c, "SELECT count(*) FROM orders WHERE customer_id = " + customerId);
            long pages = (exact + WALK_PAGE - 1) / WALK_PAGE;
            System.out.printf("Khách %d có %,d đơn = %,d trang (mỗi trang %d đơn). OFFSET dừng sau %d giây.%n%n",
                    customerId, exact, pages, WALK_PAGE, WALK_BUDGET_MS / 1000);

            // ---- Keyset: nhớ (created_at, id) của dòng cuối trang trước ----
            long rows = 0, pagesDone = 0;
            double firstMs = 0, lastMs = 0;
            OffsetDateTime lastTs = null;
            long lastId = 0;
            long t0 = System.nanoTime();
            while (true) {
                long p0 = System.nanoTime();
                int n = 0;
                try (PreparedStatement ps = c.prepareStatement(lastTs == null ? WALK_FIRST : WALK_NEXT)) {
                    ps.setLong(1, customerId);
                    if (lastTs != null) {
                        ps.setObject(2, lastTs);
                        ps.setLong(3, lastId);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            lastId = rs.getLong(1);
                            lastTs = rs.getObject(2, OffsetDateTime.class);
                            n++;
                        }
                    }
                }
                double ms = (System.nanoTime() - p0) / 1e6;
                if (pagesDone == 0) firstMs = ms;
                if (n == 0) break;
                lastMs = ms;
                rows += n;
                pagesDone++;
                if (n < WALK_PAGE) break;
            }
            double keysetMs = (System.nanoTime() - t0) / 1e6;
            print("Keyset", pagesDone, pages, rows, keysetMs, firstMs, lastMs);

            // ---- OFFSET: bỏ qua (số trang đã đi × 100) dòng ----
            rows = 0;
            pagesDone = 0;
            t0 = System.nanoTime();
            while ((System.nanoTime() - t0) / 1e6 < WALK_BUDGET_MS) {
                long p0 = System.nanoTime();
                int n = 0;
                try (PreparedStatement ps = c.prepareStatement(WALK_OFFSET)) {
                    ps.setLong(1, customerId);
                    ps.setLong(2, pagesDone * WALK_PAGE);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) n++;
                    }
                }
                double ms = (System.nanoTime() - p0) / 1e6;
                if (pagesDone == 0) firstMs = ms;
                if (n == 0) break;
                lastMs = ms;
                rows += n;
                pagesDone++;
                if (n < WALK_PAGE) break;
            }
            double offsetMs = (System.nanoTime() - t0) / 1e6;
            print("OFFSET", pagesDone, pages, rows, offsetMs, firstMs, lastMs);

            Bench.appendCsv(RESULT_FILE, CSV_HEADER, "%s,walk_c%d_pages%d_of%d,%d,%.0f,%.0f"
                    .formatted(scale, customerId, pagesDone, pages, exact, offsetMs, keysetMs));
        }
    }

    private static void print(String name, long done, long pages, long rows, double totalMs, double firstMs, double lastMs) {
        System.out.printf("%-7s xong %,6d/%,d trang, %,9d đơn, tổng %,10.0f ms | trang đầu %8.2f ms, trang cuối %8.2f ms%n",
                name, done, pages, rows, totalMs, firstMs, lastMs);
    }

    // ================= dữ liệu thay đổi giữa hai trang =================

    static void change() throws Exception {
        try (Connection c = Db.connect()) {
            exec(c, "DELETE FROM orders WHERE note = 'p07'");           // dọn lần chạy trước (nếu bị ngắt)
            System.out.println("A. Thêm 5 đơn mới sau khi xem trang 1");
            List<Long> p1 = page(c, PAGE_OFFSET, 0);
            exec(c, "INSERT INTO orders (customer_id, status, total_amount, note) "
                    + "SELECT 1, 'PENDING', 100000, 'p07' FROM generate_series(1, 5)");
            reportChange(p1, page(c, PAGE_OFFSET, 20), page(c, PAGE_KEYSET, p1.getLast()));

            System.out.println("\nB. Xoá 5 đơn đó sau khi xem trang 1");
            p1 = page(c, PAGE_OFFSET, 0);
            exec(c, "DELETE FROM orders WHERE note = 'p07'");
            reportChange(p1, page(c, PAGE_OFFSET, 20), page(c, PAGE_KEYSET, p1.getLast()));
        }
    }

    /** trùng = id trang 2 đã có ở trang 1; bỏ sót = id đúng ra phải ở trang 2 mà OFFSET nhảy qua, trang sau cũng không có. */
    private static void reportChange(List<Long> p1, List<Long> offset, List<Long> keyset) {
        long minOffset = offset.stream().mapToLong(Long::longValue).min().orElse(Long.MAX_VALUE);
        System.out.printf("   Trang 1                : id %,d → %,d%n", p1.getFirst(), p1.getLast());
        for (var e : List.of(java.util.Map.entry("Trang 2 bằng OFFSET 20", offset), java.util.Map.entry("Trang 2 bằng keyset", keyset))) {
            List<Long> p2 = e.getValue();
            long dup = p2.stream().filter(p1::contains).count();
            long missed = keyset.stream().filter(id -> id > minOffset && !p2.contains(id)).count();
            if (p2 == keyset) missed = 0;
            System.out.printf("   %-23s: id %,d → %,d   trùng trang 1: %d   bỏ sót: %d%n",
                    e.getKey(), p2.getFirst(), p2.getLast(), dup, missed);
        }
    }

    // ================= khoá sắp xếp có giá trị trùng =================

    static void ties() throws Exception {
        try (Connection c = Db.connect()) {
            exec(c, "DROP TABLE IF EXISTS p07_import");
            exec(c, """
                    CREATE TABLE p07_import (
                        id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        customer_id bigint      NOT NULL,
                        created_at  timestamptz NOT NULL DEFAULT now()
                    )""");
            exec(c, "INSERT INTO p07_import (customer_id) SELECT g FROM generate_series(1, 100000) g");  // 1 lệnh → cùng now()
            exec(c, "ANALYZE p07_import");
            Db.print(c, "SELECT count(*) AS so_dong, count(DISTINCT created_at) AS so_gia_tri_created_at FROM p07_import");

            System.out.println("A. Keyset chỉ theo created_at");
            List<Long> p1 = ids(c, "SELECT id FROM p07_import ORDER BY created_at DESC LIMIT 20");
            List<Long> p2 = ids(c, """
                    SELECT id FROM p07_import
                    WHERE created_at < (SELECT max(created_at) FROM p07_import)
                    ORDER BY created_at DESC LIMIT 20""");
            System.out.printf("   trang 1: %d dòng, trang 2: %d dòng%n%n", p1.size(), p2.size());

            System.out.println("B. Keyset theo cặp (created_at, id) + index (created_at, id)");
            exec(c, "CREATE INDEX p07_import_created_id ON p07_import (created_at, id)");
            exec(c, "ANALYZE p07_import");
            p1 = ids(c, "SELECT id FROM p07_import ORDER BY created_at DESC, id DESC LIMIT 20");
            String next = """
                    SELECT id FROM p07_import
                    WHERE (created_at, id) < ((SELECT max(created_at) FROM p07_import), %d)
                    ORDER BY created_at DESC, id DESC LIMIT 20""".formatted(p1.getLast());
            p2 = ids(c, next);
            System.out.printf("   trang 1: id %,d → %,d; trang 2: %d dòng, id %,d → %,d%n%n",
                    p1.getFirst(), p1.getLast(), p2.size(), p2.getFirst(), p2.getLast());
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + next)) {
                while (rs.next()) System.out.println("   " + rs.getString(1));
            }
            exec(c, "DROP TABLE p07_import");
        }
    }

    private static List<Long> ids(Connection c, String sql) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getLong(1));
        }
        return out;
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    // ================= đếm =================

    static void count() throws Exception {
        try (Connection c = Db.connect()) {
            System.out.printf("%-48s %14s %10s%n", "Cách", "Kết quả", "ms");
            timed(c, "1. count(*) cả bảng (chính xác)", "SELECT count(*) FROM orders");
            timed(c, "2. pg_class.reltuples (ước lượng)",
                    "SELECT reltuples::bigint FROM pg_class WHERE oid = 'orders'::regclass");
            timed(c, "3. count(*) WHERE status = 'DONE' (chính xác)",
                    "SELECT count(*) FROM orders WHERE status = 'DONE'");
            timed(c, "4. EXPLAIN ... WHERE status = 'DONE' (ước lượng)",
                    "EXPLAIN SELECT 1 FROM orders WHERE status = 'DONE'");
            timed(c, "5. Đếm tối đa 10 001 đơn DONE (\"10 000+\")",
                    "SELECT count(*) FROM (SELECT 1 FROM orders WHERE status = 'DONE' LIMIT 10001) t");
            timed(c, "6. count(*) WHERE customer_id = 1 (chính xác)",
                    "SELECT count(*) FROM orders WHERE customer_id = 1");
            timed(c, "7. EXPLAIN ... WHERE customer_id = 1 (ước lượng)",
                    "EXPLAIN SELECT 1 FROM orders WHERE customer_id = 1");
        }
    }

    private static final Pattern PLAN_ROWS = Pattern.compile("rows=(\\d+)");

    /** Chạy 1 lần khởi động + 3 lần đo, in trung vị. Với EXPLAIN thì lấy số rows= ở dòng đầu của plan. */
    private static void timed(Connection c, String name, String sql) throws SQLException {
        String result = null;
        List<Double> times = new ArrayList<>();
        for (int run = 0; run < 4; run++) {
            long t0 = System.nanoTime();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                rs.next();
                String first = rs.getString(1);
                if (sql.startsWith("EXPLAIN")) {
                    Matcher m = PLAN_ROWS.matcher(first);
                    result = m.find() ? m.group(1) : first;
                } else {
                    result = first;
                }
            }
            if (run > 0) times.add((System.nanoTime() - t0) / 1e6);
        }
        System.out.printf("%-48s %,14d %10.2f%n", name, Long.parseLong(result), median(times));
    }

    // ================= tiện ích =================

    private static long queryLong(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static double median(List<Double> xs) {
        List<Double> s = new ArrayList<>(xs);
        Collections.sort(s);
        return s.get(s.size() / 2);
    }
}
