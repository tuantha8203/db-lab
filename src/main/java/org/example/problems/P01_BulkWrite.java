package org.example.problems;

import org.example.core.Db;
import org.example.seed.DataGenerator;
import org.example.seed.DataGenerator.Customer;
import org.postgresql.PGConnection;
import org.postgresql.copy.PGCopyOutputStream;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.*;
import java.time.LocalDateTime;

/**
 * P01: ghi nhiều dòng chậm.
 * Ghi vào bảng nháp p01_customers (cùng cột với customers, chỉ có khoá chính) → không đụng dữ liệu đã seed.
 * Lệnh:
 *   methods [n]  so sánh 5 cách ghi n khách hàng (mặc định 20 000): từng dòng autocommit, 1 transaction,
 *                JDBC batch, batch + reWriteBatchedInserts, COPY
 *   clean        xoá bảng nháp p01_customers
 * Ví dụ Program arguments: "P01 methods", "P01 methods 100000"
 */
public class P01_BulkWrite {

    private static final String TABLE = "p01_customers";
    /** Cột tên khách là full_name hay name tuỳ đã chạy P19 chưa → câu SQL dựng lúc chạy. */
    private static String INSERT_SQL;
    private static String COPY_SQL;
    private static final int BATCH_SIZE = 1_000;
    private static final Path RESULT_FILE = Path.of("results", "P01.csv");

    private static final DataGenerator GEN = new DataGenerator(42);

    @FunctionalInterface
    interface Step {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "methods";
        switch (cmd) {
            case "methods" -> runMethods(args.length > 1 ? Integer.parseInt(args[1]) : 20_000);
            case "clean" -> {
                exec("DROP TABLE IF EXISTS " + TABLE);
                System.out.println("Đã xoá " + TABLE);
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (methods [n] | clean)");
        }
    }

    static void runMethods(int n) throws Exception {
        String nameCol;
        try (Connection c = Db.connect()) {
            nameCol = Db.customerNameColumn(c);
        }
        INSERT_SQL = "INSERT INTO p01_customers (id, email, " + nameCol + ", city, country, created_at) VALUES (?, ?, ?, ?, ?, ?)";
        COPY_SQL = "COPY p01_customers (id, email, " + nameCol + ", city, country, created_at) FROM STDIN (FORMAT csv)";
        // Bảng nháp: cùng cột với customers, chỉ có khoá chính (giống customers lúc mới tạo ở V001)
        exec("DROP TABLE IF EXISTS " + TABLE,
                "CREATE TABLE " + TABLE + " (LIKE customers INCLUDING DEFAULTS)",
                "ALTER TABLE " + TABLE + " ADD PRIMARY KEY (id)");
        System.out.printf("Ghi %,d khách hàng vào %s bằng 5 cách%n%n", n, TABLE);
        measure("GP0. Từng dòng, autocommit", n, () -> rowByRow(n, true));
        measure("GP1. Từng dòng, 1 transaction", n, () -> rowByRow(n, false));
        measure("GP2. JDBC batch " + BATCH_SIZE, n, () -> batch(n, false));
        measure("GP3. JDBC batch + reWriteBatchedInserts", n, () -> batch(n, true));
        measure("GP4. COPY", n, () -> copy(n));
        System.out.println("\nĐã ghi thêm vào " + RESULT_FILE + ". Bảng nháp giữ lại; xoá bằng: P01 clean");
    }

    /** Mỗi dòng một câu INSERT, một lượt đi về. autocommit = true thì mỗi dòng còn là một lần commit. */
    static void rowByRow(int n, boolean autocommit) throws SQLException {
        try (Connection c = Db.connect(); PreparedStatement ps = c.prepareStatement(INSERT_SQL)) {
            c.setAutoCommit(autocommit);
            for (int i = 1; i <= n; i++) {
                bind(ps, GEN.customer(i, n));
                ps.executeUpdate();
            }
            if (!autocommit) c.commit();
        }
    }

    /** Gom BATCH_SIZE câu INSERT rồi gửi một lần. rewrite = true: driver gộp thành INSERT ... VALUES (...), (...), ... */
    static void batch(int n, boolean rewrite) throws SQLException {
        try (Connection c = rewrite ? Db.connect("reWriteBatchedInserts=true") : Db.connect();
             PreparedStatement ps = c.prepareStatement(INSERT_SQL)) {
            c.setAutoCommit(false);
            for (int i = 1; i <= n; i++) {
                bind(ps, GEN.customer(i, n));
                ps.addBatch();
                if (i % BATCH_SIZE == 0) ps.executeBatch();
            }
            ps.executeBatch();
            c.commit();
        }
    }

    /** COPY: gửi một luồng dữ liệu CSV, không có câu INSERT nào. */
    static void copy(int n) throws Exception {
        try (Connection c = Db.connect();
             Writer out = new BufferedWriter(new OutputStreamWriter(
                     new PGCopyOutputStream(c.unwrap(PGConnection.class), COPY_SQL),
                     StandardCharsets.UTF_8), 1 << 16)) {
            for (int i = 1; i <= n; i++) {
                Customer cu = GEN.customer(i, n);
                // Dữ liệu sinh ra không chứa dấu phẩy hay dấu ngoặc kép nên không cần escape
                out.write(cu.id() + "," + cu.email() + "," + cu.fullName() + "," + cu.city() + ","
                        + cu.country() + "," + cu.createdAt() + "\n");
            }
        } // đóng writer → kết thúc COPY → PostgreSQL commit (connection đang autocommit)
    }

    private static void bind(PreparedStatement ps, Customer cu) throws SQLException {
        ps.setLong(1, cu.id());
        ps.setString(2, cu.email());
        ps.setString(3, cu.fullName());
        ps.setString(4, cu.city());
        ps.setString(5, cu.country());
        ps.setObject(6, cu.createdAt());
    }

    // ================= đo đạc =================

    private static void measure(String name, int n, Step step) throws Exception {
        exec("TRUNCATE " + TABLE);                    // không tính vào thời gian
        long t0 = System.nanoTime();
        step.run();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check(n);
        System.out.printf("%-42s %,8d ms   %,12.0f dòng/giây%n", name, ms, n * 1000.0 / Math.max(ms, 1));
        appendResult(name, n, ms);
    }

    /** Đếm lại số dòng để chắc chắn cách nào cũng ghi đủ. */
    private static void check(int n) throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM " + TABLE)) {
            rs.next();
            long count = rs.getLong(1);
            if (count != n) throw new IllegalStateException("Mong đợi " + n + " dòng, thực tế " + count);
        }
    }

    private static void exec(String... sqls) throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement()) {
            for (String sql : sqls) st.execute(sql);
        }
    }

    private static void appendResult(String name, int n, long ms) throws Exception {
        Files.createDirectories(RESULT_FILE.getParent());
        boolean newFile = !Files.exists(RESULT_FILE);
        String line = (newFile ? "time,method,rows,ms\n" : "")
                + LocalDateTime.now().withNano(0) + "," + name + "," + n + "," + ms + "\n";
        Files.writeString(RESULT_FILE, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
