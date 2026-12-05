package org.example.problems;

import org.example.core.Bench;
import org.example.core.Db;
import org.example.seed.DataGenerator;
import org.example.seed.DataGenerator.Customer;
import org.postgresql.PGConnection;
import org.postgresql.copy.PGCopyOutputStream;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * P02: index và foreign key làm ghi chậm.
 * Lệnh:
 *   insert [n]   chép n đơn từ orders sang bảng nháp p02_orders có 0 / 3 / 6 / 10 index, đo thời gian và WAL
 *   order [n]    COPY n khách vào bảng nháp p02_customers: tạo 3 index trước rồi nạp, hay nạp trước rồi tạo index
 *                (mặc định 500 000)
 *   sizes        dung lượng index so với dung lượng bảng
 *   usage        index nào được dùng bao nhiêu lần (pg_stat_user_indexes)
 *   duplicates   index thừa: trùng hoặc là phần đầu của một index khác trên cùng bảng
 *   clean        xoá bảng nháp p02_orders, p02_customers
 * Ví dụ Program arguments: "P02 insert", "P02 order", "P02 sizes", "P02 usage", "P02 duplicates"
 */
public class P02_IndexWriteCost {

    private static final String TABLE = "p02_orders";
    private static final String CUSTOMERS = "p02_customers";
    private static final Path RESULT_FILE = Path.of("results", "P02.csv");
    private static final DataGenerator GEN = new DataGenerator(42);

    /** 3 index: khoá chính + 2 index giống P04. */
    private static final List<String> IDX_3 = List.of(
            "ALTER TABLE p02_orders ADD PRIMARY KEY (id)",
            "CREATE INDEX p02_customer_created ON p02_orders (customer_id, created_at)",
            "CREATE INDEX p02_created ON p02_orders (created_at)");

    /** Thêm 3 index nữa → 6. */
    private static final List<String> IDX_6_EXTRA = List.of(
            "CREATE INDEX p02_status ON p02_orders (status)",
            "CREATE INDEX p02_total ON p02_orders (total_amount)",
            "CREATE INDEX p02_updated ON p02_orders (updated_at)");

    /** Thêm 4 index nữa → 10. Có index cố ý thừa để lệnh duplicates tìm ra. */
    private static final List<String> IDX_10_EXTRA = List.of(
            "CREATE INDEX p02_customer ON p02_orders (customer_id)",                          // phần đầu của p02_customer_created
            "CREATE INDEX p02_status_created ON p02_orders (status, created_at)",            // làm p02_status thành thừa
            "CREATE INDEX p02_created_status ON p02_orders (created_at, status)",
            "CREATE INDEX p02_customer_status ON p02_orders (customer_id, status)");

    /** 3 index phụ cho lệnh order. */
    private static final String[] DEMO_INDEXES = {
            "CREATE INDEX p02_customers_email ON p02_customers (email)",
            "CREATE INDEX p02_customers_country_city ON p02_customers (country, city)",
            "CREATE INDEX p02_customers_created_at ON p02_customers (created_at)",
    };

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "insert";
        switch (cmd) {
            case "insert" -> insert(args.length > 1 ? Integer.parseInt(args[1]) : 1_000_000);
            case "order" -> order(args.length > 1 ? Integer.parseInt(args[1]) : 500_000);
            case "sizes" -> sizes();
            case "usage" -> usage();
            case "duplicates" -> duplicates();
            case "clean" -> {
                exec("DROP TABLE IF EXISTS " + TABLE, "DROP TABLE IF EXISTS " + CUSTOMERS);
                System.out.println("Đã xoá " + TABLE + ", " + CUSTOMERS);
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd
                    + " (insert [n] | order [n] | sizes | usage | duplicates | clean)");
        }
    }

    // ================= GP0: ghi chậm đi bao nhiêu theo số index =================

    static void insert(int n) throws Exception {
        System.out.printf("Chép %,d đơn từ orders sang %s (một câu INSERT ... SELECT)%n%n", n, TABLE);
        System.out.printf("%-8s %12s %12s %10s %10s %10s %10s%n",
                "Số index", "Thời gian ms", "Dòng/giây", "Chậm hơn", "WAL MB", "Bảng MB", "Index MB");

        double baseMs = 0;
        for (int k : List.of(0, 3, 6, 10)) {
            exec("DROP TABLE IF EXISTS " + TABLE, "CREATE TABLE " + TABLE + " (LIKE orders INCLUDING DEFAULTS)");
            for (String sql : indexesFor(k)) exec(sql);
            exec("CHECKPOINT"); // ghi hết trang bẩn cũ ra đĩa, để lần đo nào cũng bắt đầu như nhau

            try (Connection c = Db.connect()) {
                String lsnBefore = queryString(c, "SELECT pg_current_wal_lsn()::text");
                long t0 = System.nanoTime();
                try (PreparedStatement ps =
                             c.prepareStatement("INSERT INTO " + TABLE + " SELECT * FROM orders WHERE id <= ?")) {
                    ps.setLong(1, n);
                    ps.executeUpdate();
                }
                double ms = (System.nanoTime() - t0) / 1e6;
                double walMb = queryDouble(c,
                        "SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), '" + lsnBefore + "'::pg_lsn) / 1048576.0");
                double tableMb = queryDouble(c, "SELECT pg_relation_size('" + TABLE + "') / 1048576.0");
                double indexMb = queryDouble(c, "SELECT pg_indexes_size('" + TABLE + "') / 1048576.0");

                if (k == 0) baseMs = ms;
                System.out.printf("%-8d %,12.0f %,12.0f %9.1fx %,10.0f %,10.0f %,10.0f%n",
                        k, ms, n * 1000.0 / ms, ms / baseMs, walMb, tableMb, indexMb);
                Bench.appendCsv(RESULT_FILE, "time,test,rows,indexes,ms,wal_mb,table_mb,index_mb",
                        "insert,%d,%d,%.0f,%.0f,%.0f,%.0f".formatted(n, k, ms, walMb, tableMb, indexMb));
            }
        }
        System.out.println("\nBảng " + TABLE + " (10 index) được giữ lại cho lệnh duplicates. Xoá bằng: P02 clean");
    }

    private static List<String> indexesFor(int k) {
        List<String> list = new ArrayList<>();
        if (k >= 3) list.addAll(IDX_3);
        if (k >= 6) list.addAll(IDX_6_EXTRA);
        if (k >= 10) list.addAll(IDX_10_EXTRA);
        return list;
    }

    // ================= GP1: tạo index trước hay sau khi nạp =================

    static void order(int n) throws Exception {
        System.out.printf("COPY %,d khách vào %s (chỉ có khoá chính), so với khi có thêm 3 index phụ%n%n", n, CUSTOMERS);
        exec("DROP TABLE IF EXISTS " + CUSTOMERS,
                "CREATE TABLE " + CUSTOMERS + " (LIKE customers INCLUDING DEFAULTS)",
                "ALTER TABLE " + CUSTOMERS + " ADD PRIMARY KEY (id)");

        // Đối chứng: không có index phụ
        exec("TRUNCATE " + CUSTOMERS);
        long base = time(() -> copyCustomers(n));
        checkCustomers(n);
        System.out.printf("   COPY vào bảng chưa có index phụ  : %,8d ms%n", base);

        // A: tạo index trước, rồi nạp
        exec("TRUNCATE " + CUSTOMERS);
        exec(DEMO_INDEXES);
        long a = time(() -> copyCustomers(n));
        checkCustomers(n);
        System.out.printf("A. Index có sẵn, rồi COPY          : %,8d ms%n", a);

        // B: nạp vào bảng chưa có index phụ, rồi mới tạo index
        dropDemoIndexes();
        exec("TRUNCATE " + CUSTOMERS);
        long b1 = time(() -> copyCustomers(n));
        long b2 = time(() -> exec(DEMO_INDEXES));
        checkCustomers(n);
        System.out.printf("B. COPY trước, tạo index sau       : %,8d ms  (COPY %,d ms + tạo index %,d ms)%n",
                b1 + b2, b1, b2);

        dropDemoIndexes();
        Bench.appendCsv(RESULT_FILE, "time,test,rows,indexes,ms,wal_mb,table_mb,index_mb",
                "order_none,%d,0,%d,,,".formatted(n, base));
        Bench.appendCsv(RESULT_FILE, "time,test,rows,indexes,ms,wal_mb,table_mb,index_mb",
                "order_before,%d,3,%d,,,".formatted(n, a));
        Bench.appendCsv(RESULT_FILE, "time,test,rows,indexes,ms,wal_mb,table_mb,index_mb",
                "order_after,%d,3,%d,,,".formatted(n, b1 + b2));
        System.out.println("\nBảng " + CUSTOMERS + " được giữ lại. Xoá bằng: P02 clean");
    }

    private static void copyCustomers(int n) throws Exception {
        String nameCol;
        try (Connection c = Db.connect()) {
            nameCol = Db.customerNameColumn(c);
        }
        String sql = "COPY " + CUSTOMERS + " (id, email, " + nameCol + ", city, country, created_at) FROM STDIN (FORMAT csv)";
        try (Connection c = Db.connect();
             Writer out = new BufferedWriter(new OutputStreamWriter(
                     new PGCopyOutputStream(c.unwrap(PGConnection.class), sql), StandardCharsets.UTF_8), 1 << 16)) {
            for (int i = 1; i <= n; i++) {
                Customer cu = GEN.customer(i, n);
                out.write(cu.id() + "," + cu.email() + "," + cu.fullName() + "," + cu.city() + ","
                        + cu.country() + "," + cu.createdAt() + "\n");
            }
        }
    }

    private static void dropDemoIndexes() throws SQLException {
        exec("DROP INDEX IF EXISTS p02_customers_email",
                "DROP INDEX IF EXISTS p02_customers_country_city",
                "DROP INDEX IF EXISTS p02_customers_created_at");
    }

    private static void checkCustomers(int n) throws SQLException {
        try (Connection c = Db.connect()) {
            long count = (long) queryDouble(c, "SELECT count(*) FROM " + CUSTOMERS);
            if (count != n) throw new IllegalStateException("Mong đợi " + n + " dòng, thực tế " + count);
        }
    }

    @FunctionalInterface
    interface Step {
        void run() throws Exception;
    }

    private static long time(Step step) throws Exception {
        long t0 = System.nanoTime();
        step.run();
        return (System.nanoTime() - t0) / 1_000_000;
    }

    // ================= Phát hiện: dung lượng =================

    static void sizes() throws Exception {
        try (Connection c = Db.connect()) {
            Db.print(c, """
                    SELECT relname                                        AS bang,
                           pg_size_pretty(pg_relation_size(relid))        AS du_lieu,
                           pg_size_pretty(pg_indexes_size(relid))         AS index,
                           round(100.0 * pg_indexes_size(relid) / nullif(pg_relation_size(relid), 0)) AS index_pct
                    FROM pg_stat_user_tables
                    WHERE relname IN ('customers', 'products', 'orders', 'order_items', 'p02_orders')
                    ORDER BY pg_total_relation_size(relid) DESC
                    """);
            Db.print(c, """
                    SELECT pg_size_pretty(sum(pg_relation_size(relid)))  AS tong_du_lieu,
                           pg_size_pretty(sum(pg_indexes_size(relid)))   AS tong_index
                    FROM pg_stat_user_tables
                    WHERE relname IN ('customers', 'products', 'orders', 'order_items')
                    """);
        }
    }

    // ================= GP2, GP3: index không dùng, index thừa =================

    static void usage() throws Exception {
        try (Connection c = Db.connect()) {
            Db.print(c, """
                    SELECT s.relname                                      AS bang,
                           s.indexrelname                                 AS index,
                           s.idx_scan                                     AS so_lan_dung,
                           pg_size_pretty(pg_relation_size(s.indexrelid)) AS kich_thuoc,
                           x.indisunique                                  AS unique_,
                           x.indisprimary                                 AS khoa_chinh
                    FROM pg_stat_user_indexes s
                    JOIN pg_index x ON x.indexrelid = s.indexrelid
                    WHERE s.relname IN ('customers', 'products', 'orders', 'order_items')
                    ORDER BY s.idx_scan, pg_relation_size(s.indexrelid) DESC
                    """);
            Db.print(c, "SELECT stats_reset FROM pg_stat_database WHERE datname = current_database()");
        }
    }

    static void duplicates() throws Exception {
        try (Connection c = Db.connect()) {
            Db.print(c, """
                    SELECT a.indrelid::regclass            AS bang,
                           a.indexrelid::regclass          AS index_thua,
                           b.indexrelid::regclass          AS da_co_index,
                           pg_size_pretty(pg_relation_size(a.indexrelid)) AS kich_thuoc_thua
                    FROM pg_index a
                    JOIN pg_index b ON b.indrelid = a.indrelid AND b.indexrelid <> a.indexrelid
                    JOIN pg_class ca ON ca.oid = a.indexrelid
                    JOIN pg_class cb ON cb.oid = b.indexrelid
                    WHERE ca.relam = cb.relam                                    -- cùng loại (btree với btree)
                      AND a.indpred IS NULL AND b.indpred IS NULL                -- bỏ qua partial index
                      AND a.indexprs IS NULL AND b.indexprs IS NULL              -- bỏ qua index trên biểu thức
                      AND NOT a.indisunique                                      -- index UNIQUE còn làm nhiệm vụ chặn trùng
                      AND (b.indkey::text LIKE a.indkey::text || ' %'            -- cột của a là phần đầu của b
                           OR (b.indkey::text = a.indkey::text AND a.indexrelid > b.indexrelid))  -- hoặc trùng hẳn
                    ORDER BY 1, 2
                    """);
        }
    }

    // ================= tiện ích =================

    private static void exec(String... sqls) throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement()) {
            for (String sql : sqls) st.execute(sql);
        }
    }

    private static String queryString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static double queryDouble(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getDouble(1);
        }
    }
}
