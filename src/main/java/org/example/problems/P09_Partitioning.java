package org.example.problems;

import org.example.core.Db;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P09: partitioning theo tháng trên BẢN SAO của orders (không đụng bảng orders thật).
 *
 * Lệnh:
 *   setup               tạo p09_plain (bảng thường) và p09_part (partition theo tháng), copy cùng dữ liệu từ orders,
 *                       cùng bộ index. Mất vài phút, cần ~4 GB ổ trống
 *   sizes               dung lượng, số partition, số dòng ước tính
 *   query [runs]        4 truy vấn trên 2 bảng (mặc định 50 lần / câu); plan đầy đủ ghi vào results/P09_explain.txt
 *   delete [months]     xoá dữ liệu cũ nhất (mặc định 12 tháng): DELETE trên p09_plain vs DETACH + DROP partition
 *   rules               các ràng buộc của bảng partition (chạy trong 1 transaction rồi ROLLBACK, không đổi gì)
 *   convert scan|check  gắn bảng thường p09_plain có sẵn vào bảng partition mới p09_conv thành 1 partition lớn
 *                       scan  = ATTACH thẳng;  check = CHECK ... NOT VALID + VALIDATE trước, rồi mới ATTACH
 *   clean               xoá p09_conv, p09_part, p09_plain
 * Ví dụ Program arguments: "P09 setup", "P09 query", "P09 delete 12", "P09 rules", "P09 convert scan", "P09 convert check"
 */
public class P09_Partitioning {

    private static final String COLS = "id, customer_id, status, total_amount, created_at";
    private static final DateTimeFormatter YM = DateTimeFormatter.ofPattern("uuuuMM");
    private static final Path EXPLAIN_FILE = Path.of("results", "P09_explain.txt");
    private static final String INSERT_2030 =
            "INSERT INTO p09_part SELECT -1, customer_id, status, total_amount, timestamptz '2030-01-15 00:00+00' FROM p09_part LIMIT 1";

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "sizes";
        switch (cmd) {
            case "setup" -> setup();
            case "sizes" -> sizes();
            case "query" -> query(args.length > 1 ? Integer.parseInt(args[1]) : 50);
            case "delete" -> delete(args.length > 1 ? Integer.parseInt(args[1]) : 12);
            case "rules" -> rules();
            case "convert" -> convert(args.length > 1 ? args[1] : "scan");
            case "clean" -> {
                try (Connection c = conn()) {
                    exec(c, "DROP TABLE IF EXISTS p09_conv, p09_part, p09_plain CASCADE");
                }
                System.out.println("Đã xoá p09_conv, p09_part, p09_plain");
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd
                    + " (setup | sizes | query [runs] | delete [months] | rules | convert scan|check | clean)");
        }
    }

    // ================= setup =================

    static void setup() throws SQLException {
        try (Connection c = conn()) {
            exec(c, "DROP TABLE IF EXISTS p09_conv, p09_part, p09_plain CASCADE");
            exec(c, "SET maintenance_work_mem = '128MB'");
            OffsetDateTime min = queryTime(c, "SELECT min(created_at) FROM orders");
            OffsetDateTime max = queryTime(c, "SELECT max(created_at) FROM orders");
            YearMonth first = ym(min), last = ym(max).plusMonths(2);
            System.out.printf("orders.created_at: %s → %s%n", min, max);

            exec(c, "CREATE TABLE p09_plain AS SELECT " + COLS + " FROM orders WITH NO DATA");
            exec(c, "ALTER TABLE p09_plain ALTER COLUMN id SET NOT NULL, ALTER COLUMN created_at SET NOT NULL");
            exec(c, "CREATE TABLE p09_part (LIKE p09_plain) PARTITION BY RANGE (created_at)");
            int n = 0;
            for (YearMonth m = first; !m.isAfter(last); m = m.plusMonths(1), n++) {
                createMonth(c, "p09_part", m);
            }
            System.out.printf("p09_part: %d partition theo tháng, %s → %s (dư 2 tháng phía trước)%n%n", n, first, last);

            timed(c, "Nạp p09_plain (bảng thường)", "INSERT INTO p09_plain SELECT " + COLS + " FROM orders");
            timed(c, "Nạp p09_part (partition)", "INSERT INTO p09_part SELECT " + COLS + " FROM orders");
            timed(c, "p09_plain: PRIMARY KEY (id)", "ALTER TABLE p09_plain ADD PRIMARY KEY (id)");
            timed(c, "p09_plain: index (customer_id, created_at)",
                    "CREATE INDEX p09_plain_customer_idx ON p09_plain (customer_id, created_at)");
            timed(c, "p09_plain: index (created_at)", "CREATE INDEX p09_plain_created_idx ON p09_plain (created_at)");
            timed(c, "p09_part: PRIMARY KEY (id, created_at)", "ALTER TABLE p09_part ADD PRIMARY KEY (id, created_at)");
            timed(c, "p09_part: index (customer_id, created_at)",
                    "CREATE INDEX p09_part_customer_idx ON p09_part (customer_id, created_at)");
            timed(c, "p09_part: index (created_at)", "CREATE INDEX p09_part_created_idx ON p09_part (created_at)");
            timed(c, "VACUUM ANALYZE p09_plain", "VACUUM ANALYZE p09_plain");
            timed(c, "VACUUM ANALYZE p09_part", "VACUUM ANALYZE p09_part");
            System.out.println();
        }
        sizes();
    }

    static void sizes() throws SQLException {
        try (Connection c = conn()) {
            Db.print(c, """
                    SELECT r.root AS bang,
                           count(*) FILTER (WHERE pt.isleaf)                          AS so_bang_chua_du_lieu,
                           round(sum(pg_relation_size(pt.relid)) / 1048576.0)          AS bang_mb,
                           round(sum(pg_indexes_size(pt.relid)) / 1048576.0)           AS index_mb,
                           sum(greatest(k.reltuples, 0)) FILTER (WHERE pt.isleaf)::bigint AS so_dong_uoc_tinh
                    FROM (VALUES ('p09_plain'), ('p09_part'), ('p09_conv')) AS r(root)
                    JOIN pg_class rc ON rc.relname = r.root AND rc.relnamespace = 'public'::regnamespace
                    CROSS JOIN LATERAL (SELECT relid, isleaf FROM pg_partition_tree(rc.oid)
                                        UNION                                   -- bảng thường: pg_partition_tree rỗng
                                        SELECT rc.oid::regclass, rc.relkind = 'r') AS pt
                    JOIN pg_class k ON k.oid = pt.relid
                    GROUP BY r.root
                    ORDER BY r.root""");
        }
    }

    // ================= truy vấn =================

    record Q(String name, String sql, Function<Random, List<Object>> params) {}

    static void query(int runs) throws Exception {
        try (Connection c = conn()) {
            List<Object[]> sample = new ArrayList<>();          // {id, created_at}
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT id, created_at FROM p09_plain TABLESAMPLE SYSTEM (0.5) REPEATABLE (42) LIMIT 1000")) {
                while (rs.next()) sample.add(new Object[]{rs.getLong(1), rs.getObject(2, OffsetDateTime.class)});
            }
            List<Long> customers = longs(c,
                    "SELECT DISTINCT customer_id FROM p09_plain TABLESAMPLE SYSTEM (0.5) REPEATABLE (7) LIMIT 1000");
            YearMonth first = ym(queryTime(c, "SELECT min(created_at) FROM p09_plain"));
            YearMonth last = ym(queryTime(c, "SELECT max(created_at) FROM p09_plain"));
            YearMonth mid = first.plusMonths(ChronoUnit.MONTHS.between(first, last) / 2);
            OffsetDateTime lo = start(mid), hi = start(mid.plusMonths(1));
            int nParts = partitions(c, "p09_part").size();
            System.out.printf("p09_part có %d partition. Mỗi câu chạy %d lần (sau 5 lần khởi động), cùng bộ tham số cho 2 bảng.%n%n",
                    nParts, runs);

            List<Q> qs = List.of(
                    new Q("A. Tổng 1 tháng " + mid + " (có khoá partition)",
                            "SELECT count(*), sum(total_amount) FROM %s WHERE created_at >= ? AND created_at < ?",
                            r -> List.of(lo, hi)),
                    new Q("B. 20 đơn mới nhất của 1 khách (không có khoá)",
                            "SELECT id, status, total_amount, created_at FROM %s WHERE customer_id = ? ORDER BY created_at DESC LIMIT 20",
                            r -> List.of(customers.get(r.nextInt(customers.size())))),
                    new Q("C. Tìm 1 đơn theo id (không có khoá)",
                            "SELECT id, status, total_amount, created_at FROM %s WHERE id = ?",
                            r -> List.of(sample.get(r.nextInt(sample.size()))[0])),
                    new Q("D. Tìm 1 đơn theo id + tháng của đơn (có khoá)",
                            "SELECT id, status, total_amount, created_at FROM %s WHERE id = ? AND created_at >= ? AND created_at < ?",
                            r -> {
                                Object[] x = sample.get(r.nextInt(sample.size()));
                                YearMonth m = ym((OffsetDateTime) x[1]);
                                return List.of(x[0], start(m), start(m.plusMonths(1)));
                            }));

            System.out.printf("%-48s %-12s %9s %9s %9s %11s %7s %9s%n",
                    "Truy vấn", "Bảng", "p50 ms", "p95 ms", "plan ms", "part. quét", "bỏ qua", "buffers");
            StringBuilder out = new StringBuilder("\n==== P09 query " + OffsetDateTime.now() + " ====\n");
            for (Q q : qs) {
                for (String table : List.of("p09_plain", "p09_part")) {
                    String sql = q.sql().formatted(table);
                    double[] t = bench(c, sql, q.params(), runs);
                    String plan = explain(c, sql, q.params().apply(new Random(1)));
                    out.append("\n--- ").append(q.name()).append(" | ").append(table).append('\n').append(plan);
                    PlanInfo p = PlanInfo.parse(plan);
                    boolean part = table.equals("p09_part");
                    System.out.printf("%-48s %-12s %9.2f %9.2f %9.2f %11s %7s %,9d%n",
                            part ? "" : q.name(), table, t[0], t[1], p.planMs(),
                            part ? String.valueOf(p.partitions()) : "-", part ? String.valueOf(p.removed()) : "-", p.buffers());
                }
            }
            Files.writeString(EXPLAIN_FILE, out, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            System.out.println("\npart. quét = số partition có trong plan; bỏ qua = 'Subplans Removed' (cắt lúc chạy)");
            System.out.println("Plan đầy đủ: " + EXPLAIN_FILE);
        }
    }

    record PlanInfo(double planMs, double execMs, int partitions, int removed, long buffers) {
        private static final Pattern PART = Pattern.compile(" on (p09_part_p\\d{6})");
        private static final Pattern REMOVED = Pattern.compile("Subplans Removed: (\\d+)");
        private static final Pattern BUF = Pattern.compile("Buffers: shared(?: hit=(\\d+))?(?: read=(\\d+))?");
        private static final Pattern PLAN = Pattern.compile("Planning Time: ([\\d.]+) ms");
        private static final Pattern EXEC = Pattern.compile("Execution Time: ([\\d.]+) ms");

        static PlanInfo parse(String plan) {
            Set<String> parts = new LinkedHashSet<>();
            Matcher m = PART.matcher(plan);
            while (m.find()) parts.add(m.group(1));
            int removed = 0;
            m = REMOVED.matcher(plan);
            while (m.find()) removed += Integer.parseInt(m.group(1));
            long buffers = 0;
            m = BUF.matcher(plan);
            if (m.find()) {
                buffers = (m.group(1) == null ? 0 : Long.parseLong(m.group(1)))
                        + (m.group(2) == null ? 0 : Long.parseLong(m.group(2)));
            }
            return new PlanInfo(num(PLAN, plan), num(EXEC, plan), parts.size(), removed, buffers);
        }

        private static double num(Pattern p, String s) {
            Matcher m = p.matcher(s);
            return m.find() ? Double.parseDouble(m.group(1)) : 0;
        }
    }

    private static double[] bench(Connection c, String sql, Function<Random, List<Object>> params, int runs) throws SQLException {
        Random r = new Random(42);
        double[] ms = new double[runs];
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = -5; i < runs; i++) {
                List<Object> p = params.apply(r);
                for (int k = 0; k < p.size(); k++) ps.setObject(k + 1, p.get(k));
                long t = System.nanoTime();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) { /* đọc hết */ }
                }
                if (i >= 0) ms[i] = (System.nanoTime() - t) / 1e6;
            }
        }
        Arrays.sort(ms);
        return new double[]{ms[runs / 2], ms[Math.max(0, (int) Math.ceil(runs * 0.95) - 1)]};
    }

    private static String explain(Connection c, String sql, List<Object> params) throws SQLException {
        String lit = sql;
        for (Object v : params) {
            String s = v instanceof OffsetDateTime t ? "timestamptz '" + t + "'" : v.toString();
            lit = lit.replaceFirst("\\?", Matcher.quoteReplacement(s));
        }
        StringBuilder sb = new StringBuilder();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + lit)) {
            while (rs.next()) sb.append(rs.getString(1)).append('\n');
        }
        return sb.toString();
    }

    // ================= xoá dữ liệu cũ =================

    static void delete(int months) throws Exception {
        try (Connection c = conn()) {
            List<String> parts = partitions(c, "p09_part");
            YearMonth first = monthOf(parts.getFirst());
            YearMonth cutoff = first.plusMonths(months);
            List<String> old = parts.stream().filter(p -> monthOf(p).isBefore(cutoff)).toList();
            OffsetDateTime cut = start(cutoff);
            System.out.printf("Xoá mọi đơn trước %s: %d tháng cũ nhất (%s → %s)%n%n", cut, old.size(), first, cutoff.minusMonths(1));

            // ---- bảng thường: DELETE rồi VACUUM
            double plainBefore = totalMb(c, "p09_plain");
            String lsn = lsn(c);
            long t = System.nanoTime();
            int nDel;
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM p09_plain WHERE created_at < ?")) {
                ps.setObject(1, cut);
                nDel = ps.executeUpdate();
            }
            double sDel = secs(t), walDel = walMb(c, lsn);
            double plainAfterDel = totalMb(c, "p09_plain");
            System.out.printf("DELETE xong sau %.1f s, đang VACUUM...%n", sDel);

            lsn = lsn(c);
            t = System.nanoTime();
            exec(c, "VACUUM p09_plain");
            double sVac = secs(t), walVac = walMb(c, lsn);
            double plainAfterVac = totalMb(c, "p09_plain");

            // ---- bảng partition: DETACH CONCURRENTLY + DROP
            long nPart = queryLong(c, "SELECT count(*) FROM p09_part WHERE created_at < timestamptz '" + cut + "'");
            double partBefore = totalMb(c, "p09_part");
            lsn = lsn(c);
            t = System.nanoTime();
            for (String p : old) {
                exec(c, "ALTER TABLE p09_part DETACH PARTITION " + p + " CONCURRENTLY");
                exec(c, "DROP TABLE " + p);
            }
            double sDrop = secs(t), walDrop = walMb(c, lsn);
            double partAfter = totalMb(c, "p09_part");

            System.out.printf("%n%-44s %12s %11s %10s %24s%n", "Cách", "dòng xoá", "thời gian", "WAL MB", "dung lượng (cả index)");
            System.out.printf("%-44s %,12d %9.1f s %10.0f %14.0f → %,.0f MB%n",
                    "DELETE FROM p09_plain", nDel, sDel, walDel, plainBefore, plainAfterDel);
            System.out.printf("%-44s %12s %9.1f s %10.0f %14s → %,.0f MB%n",
                    "  + VACUUM p09_plain", "", sVac, walVac, "", plainAfterVac);
            System.out.printf("%-44s %,12d %9.2f s %10.2f %14.0f → %,.0f MB%n",
                    "DETACH CONCURRENTLY + DROP " + old.size() + " partition", nPart, sDrop, walDrop, partBefore, partAfter);
        }
        sizes();
    }

    // ================= ràng buộc của bảng partition =================

    static void rules() throws SQLException {
        try (Connection c = conn()) {
            List<String> parts = partitions(c, "p09_part");
            String midPart = parts.get(parts.size() / 2);
            long id = queryLong(c, "SELECT id FROM " + midPart + " LIMIT 1");
            c.setAutoCommit(false);
            try {
                System.out.println("1) Bảng partition theo created_at, PRIMARY KEY chỉ có id");
                attempt(c, "CREATE TABLE p09_bad (id bigint PRIMARY KEY, created_at timestamptz NOT NULL) PARTITION BY RANGE (created_at)");

                System.out.println("\n2) Ghi đơn có created_at = 2030-01-15, không có partition nào chứa");
                attempt(c, INSERT_2030);

                System.out.println("\n3) Ghi lại đơn id " + id + " (" + midPart + "), chỉ đổi created_at sang tháng sau");
                attempt(c, "INSERT INTO p09_plain SELECT id, customer_id, status, total_amount, created_at + interval '1 month' FROM p09_plain WHERE id = " + id);
                attempt(c, "INSERT INTO p09_part SELECT id, customer_id, status, total_amount, created_at + interval '1 month' FROM p09_part WHERE id = " + id);
                Db.print(c, "SELECT tableoid::regclass AS partition, id, created_at FROM p09_part WHERE id = " + id + " ORDER BY created_at");

                System.out.println("\n4) Bảng con có FOREIGN KEY trỏ vào p09_part");
                attempt(c, "CREATE TABLE p09_items (order_id bigint REFERENCES p09_part (id))");
                attempt(c, "CREATE TABLE p09_items (order_id bigint, order_created_at timestamptz, "
                        + "FOREIGN KEY (order_id, order_created_at) REFERENCES p09_part (id, created_at))");

                System.out.println("\n5) Partition DEFAULT hứng dòng không khớp partition nào");
                attempt(c, "CREATE TABLE p09_part_default PARTITION OF p09_part DEFAULT");
                attempt(c, INSERT_2030);
                Db.print(c, "SELECT tableoid::regclass AS partition, id, created_at FROM p09_part WHERE id = -1");
                System.out.println("   Giờ tạo partition cho tháng 2030-01:");
                attempt(c, "CREATE TABLE p09_part_p203001 PARTITION OF p09_part "
                        + "FOR VALUES FROM ('2030-01-01 00:00+00') TO ('2030-02-01 00:00+00')");
            } finally {
                c.rollback();
                c.setAutoCommit(true);
            }
            System.out.println("\nĐã ROLLBACK: p09_part, p09_plain trở lại như cũ");
        }
    }

    private static void attempt(Connection c, String sql) throws SQLException {
        System.out.println("   " + sql);
        Savepoint sp = c.setSavepoint();
        try (Statement st = c.createStatement()) {
            st.execute(sql);
            int n = st.getUpdateCount();
            c.releaseSavepoint(sp);
            System.out.println("   ✔ chạy được" + (n > 0 ? " (" + n + " dòng)" : ""));
        } catch (SQLException e) {
            c.rollback(sp);
            System.out.println("   ✘ lỗi " + e.getSQLState() + ": " + e.getMessage().replace("\n", "\n      "));
        }
    }

    // ================= chuyển bảng có sẵn thành partition =================

    static void convert(String mode) throws Exception {
        boolean check = switch (mode) {
            case "scan" -> false;
            case "check" -> true;
            default -> throw new IllegalArgumentException("convert scan | convert check");
        };
        try (Connection c = conn(); Connection mon = conn()) {
            // dọn lần chạy trước
            if (queryLong(c, "SELECT count(*) FROM pg_class WHERE relname = 'p09_conv'") > 0) {
                if (queryLong(c, "SELECT count(*) FROM pg_inherits WHERE inhrelid = 'p09_plain'::regclass") > 0) {
                    exec(c, "ALTER TABLE p09_conv DETACH PARTITION p09_plain");
                }
                exec(c, "DROP TABLE p09_conv");
            }
            exec(c, "ALTER TABLE p09_plain DROP CONSTRAINT IF EXISTS p09_plain_range");

            OffsetDateTime min = queryTime(c, "SELECT min(created_at) FROM p09_plain");
            OffsetDateTime max = queryTime(c, "SELECT max(created_at) FROM p09_plain");
            YearMonth lo = ym(min), hi = ym(max).plusMonths(1);
            long minId = queryLong(c, "SELECT min(id) FROM p09_plain"), maxId = queryLong(c, "SELECT max(id) FROM p09_plain");
            System.out.printf("p09_plain: %,.0f MB (cả index), created_at %s → %s%n", totalMb(c, "p09_plain"), min, max);
            System.out.printf("Tạo bảng partition mới p09_conv; gắn p09_plain làm 1 partition FOR VALUES FROM ('%s') TO ('%s')%n",
                    start(lo), start(hi));
            System.out.println("Một luồng đọc p09_plain theo id liên tục (giả lập app) trong suốt quá trình.\n");
            exec(c, "CREATE TABLE p09_conv (LIKE p09_plain) PARTITION BY RANGE (created_at)");

            String range = "created_at IS NOT NULL AND created_at >= timestamptz '%s' AND created_at < timestamptz '%s'"
                    .formatted(start(lo), start(hi));
            System.out.printf("%-46s %11s %9s %9s %14s%n", "Bước", "thời gian", "seq scan", "lượt đọc", "đọc chậm nhất");
            try (Reader reader = new Reader(minId, maxId)) {
                step(c, mon, reader, "(chưa làm gì, chỉ có app đọc)", null);
                if (check) {
                    step(c, mon, reader, "ADD CONSTRAINT p09_plain_range ... NOT VALID",
                            "ALTER TABLE p09_plain ADD CONSTRAINT p09_plain_range CHECK (" + range + ") NOT VALID");
                    step(c, mon, reader, "VALIDATE CONSTRAINT p09_plain_range",
                            "ALTER TABLE p09_plain VALIDATE CONSTRAINT p09_plain_range");
                }
                step(c, mon, reader, "ATTACH PARTITION p09_plain",
                        "ALTER TABLE p09_conv ATTACH PARTITION p09_plain FOR VALUES FROM ('%s') TO ('%s')"
                                .formatted(start(lo), start(hi)));
                step(c, mon, reader, "(sau khi gắn)", null);
            }

            // từ giờ mỗi tháng mới là 1 partition nhỏ
            createMonth(c, "p09_conv", hi);
            exec(c, "INSERT INTO p09_conv SELECT -1, customer_id, status, total_amount, timestamptz '"
                    + start(hi).plusDays(1) + "' FROM p09_plain LIMIT 1");
            System.out.println("\nĐơn mới của tháng " + hi + " tự vào partition mới:");
            Db.print(c, "SELECT tableoid::regclass AS nam_o, id, created_at FROM p09_conv WHERE id = -1");
            exec(c, "DELETE FROM p09_conv WHERE id = -1");
            Db.print(c, """
                    SELECT k.relname AS partition, pg_get_expr(k.relpartbound, k.oid) AS khoang
                    FROM pg_inherits i JOIN pg_class k ON k.oid = i.inhrelid
                    WHERE i.inhparent = 'p09_conv'::regclass ORDER BY 1""");
        }
    }

    private static void step(Connection c, Connection mon, Reader reader, String label, String sql) throws Exception {
        long seq0 = seqScan(mon);
        Reader.Stats s = reader.begin();
        long t = System.nanoTime();
        if (sql == null) Thread.sleep(2000);
        else exec(c, sql);
        double sec = secs(t);
        reader.pause();
        exec(c, "SELECT pg_stat_force_next_flush()");
        Thread.sleep(1500);                       // chờ thống kê được ghi + câu đọc đang kẹt chạy xong
        System.out.printf("%-46s %9.2f s %9d %9d %11.0f ms%n",
                label, sec, seqScan(mon) - seq0, s.count.get(), s.maxNs.get() / 1e6);
    }

    /** Luồng giả lập app: liên tục đọc 1 đơn theo id. */
    static final class Reader implements AutoCloseable {
        static final class Stats {
            final AtomicLong count = new AtomicLong();
            final AtomicLong maxNs = new AtomicLong();
        }

        private volatile Stats cur = new Stats();
        private volatile boolean running = true;
        private final Thread thread;

        Reader(long minId, long maxId) {
            thread = Thread.ofPlatform().daemon().start(() -> {
                try (Connection c = Db.connect();
                     PreparedStatement ps = c.prepareStatement("SELECT status FROM p09_plain WHERE id = ?")) {
                    while (running) {
                        Stats s = cur;                    // tính vào bước lúc câu đọc BẮT ĐẦU
                        ps.setLong(1, ThreadLocalRandom.current().nextLong(minId, maxId + 1));
                        long t = System.nanoTime();
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) { /* đọc hết */ }
                        }
                        long d = System.nanoTime() - t;
                        s.count.incrementAndGet();
                        s.maxNs.accumulateAndGet(d, Math::max);
                        Thread.sleep(10);
                    }
                } catch (Exception e) {
                    if (running) System.out.println("Luồng đọc lỗi: " + e.getMessage());
                }
            });
        }

        Stats begin() {
            Stats s = new Stats();
            cur = s;
            return s;
        }

        void pause() {
            cur = new Stats();
        }

        @Override
        public void close() throws InterruptedException {
            running = false;
            thread.join(5000);
        }
    }

    // ================= tiện ích =================

    private static Connection conn() throws SQLException {
        Connection c = Db.connect();
        exec(c, "SET TIME ZONE 'UTC'");           // ranh giới tháng tính theo UTC
        return c;
    }

    private static void createMonth(Connection c, String parent, YearMonth m) throws SQLException {
        exec(c, "CREATE TABLE %s_p%s PARTITION OF %s FOR VALUES FROM ('%s') TO ('%s')"
                .formatted(parent, m.format(YM), parent, start(m), start(m.plusMonths(1))));
    }

    private static List<String> partitions(Connection c, String parent) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT k.relname FROM pg_inherits i JOIN pg_class k ON k.oid = i.inhrelid "
                        + "WHERE i.inhparent = '" + parent + "'::regclass ORDER BY k.relname")) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private static YearMonth monthOf(String partition) {
        return YearMonth.parse(partition.substring(partition.length() - 6), YM);
    }

    private static YearMonth ym(OffsetDateTime t) {
        return YearMonth.from(t.withOffsetSameInstant(ZoneOffset.UTC));
    }

    private static OffsetDateTime start(YearMonth m) {
        return m.atDay(1).atStartOfDay().atOffset(ZoneOffset.UTC);
    }

    private static long timed(Connection c, String label, String sql) throws SQLException {
        long t = System.nanoTime();
        int n;
        try (Statement st = c.createStatement()) {
            n = st.executeUpdate(sql);
        }
        System.out.printf("%-46s %8.1f s%s%n", label, secs(t), n > 0 ? String.format("   %,d dòng", n) : "");
        return n;
    }

    private static double totalMb(Connection c, String root) throws SQLException {
        return queryDouble(c, "SELECT coalesce(sum(pg_total_relation_size(r)), 0) / 1048576.0 FROM ("
                + "SELECT relid AS r FROM pg_partition_tree('" + root + "') "
                + "UNION SELECT '" + root + "'::regclass) s");     // bảng thường: pg_partition_tree rỗng
    }

    private static long seqScan(Connection mon) throws SQLException {
        return queryLong(mon, "SELECT coalesce(seq_scan, 0) FROM pg_stat_user_tables WHERE relname = 'p09_plain'");
    }

    private static String lsn(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pg_current_wal_lsn()::text")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static double walMb(Connection c, String lsnBefore) throws SQLException {
        return queryDouble(c, "SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), '" + lsnBefore + "'::pg_lsn) / 1048576.0");
    }

    private static double secs(long t0) {
        return (System.nanoTime() - t0) / 1e9;
    }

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

    private static double queryDouble(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getDouble(1);
        }
    }

    private static OffsetDateTime queryTime(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getObject(1, OffsetDateTime.class);
        }
    }

    private static List<Long> longs(Connection c, String sql) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getLong(1));
        }
        return out;
    }
}
