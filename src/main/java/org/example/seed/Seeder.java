package org.example.seed;

import org.example.core.Db;
import org.example.seed.DataGenerator.*;
import org.postgresql.PGConnection;
import org.postgresql.copy.PGCopyOutputStream;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;

/**
 * Lệnh SEED S|M|L: xoá và nạp lại toàn bộ dữ liệu ở một mức bằng COPY (cách nhanh nhất, P01).
 * Thứ tự: xoá dữ liệu cũ → customers → products → orders → order_items → đặt lại sequence → VACUUM ANALYZE.
 */
public final class Seeder {

    private static final DataGenerator GEN = new DataGenerator(42);
    private static final Path RESULT_FILE = Path.of("results", "SEED.csv");
    private static final String[] TABLES = {"customers", "products", "orders", "order_items"};

    private Seeder() {}

    @FunctionalInterface
    interface Rows {
        void writeTo(Writer out) throws IOException;
    }

    public static void seed(Scale scale) throws Exception {
        System.out.printf("Nạp mức %s: %,d khách, %,d sản phẩm, %,d đơn (~%,d dòng order_items)%n%n",
                scale, scale.customers, scale.products, scale.orders, scale.orders * 3L);
        String nameCol;
        try (Connection c = Db.connect()) {
            nameCol = Db.customerNameColumn(c);
        }
        long t0 = System.nanoTime();

        step(scale, "Xoá dữ liệu cũ", () -> exec("TRUNCATE customers, products, orders, order_items RESTART IDENTITY"));

        step(scale, "customers", () -> copy("COPY customers (id, email, " + nameCol + ", city, country, created_at) FROM STDIN (FORMAT csv)", out -> {
            for (long id = 1; id <= scale.customers; id++) {
                Customer c = GEN.customer(id, scale.customers);
                out.write(id + "," + c.email() + "," + c.fullName() + "," + c.city() + "," + c.country() + "," + c.createdAt() + "\n");
            }
        }));

        // Giá sản phẩm giữ lại trong bộ nhớ để tính unit_price và total_amount (L: 50 000 số long, rất nhỏ)
        long[] priceCents = new long[scale.products + 1];
        step(scale, "products", () -> copy("COPY products (id, sku, name, category, price, stock) FROM STDIN (FORMAT csv)", out -> {
            for (long id = 1; id <= scale.products; id++) {
                Product p = GEN.product(id);
                priceCents[(int) id] = p.priceCents();
                out.write(id + "," + p.sku() + "," + p.name() + "," + p.category() + "," + money(p.priceCents()) + "," + p.stock() + "\n");
            }
        }));

        // total_amount = tổng các dòng của đơn → sinh items của đơn để cộng (items tất định nên lần sau sinh lại y hệt)
        step(scale, "orders", () -> copy("COPY orders (id, customer_id, status, total_amount, created_at, updated_at) FROM STDIN (FORMAT csv)", out -> {
            for (long id = 1; id <= scale.orders; id++) {
                Order o = GEN.order(id, scale);
                long total = 0;
                for (Item it : GEN.items(id, scale)) total += priceCents[(int) it.productId()] * it.quantity();
                out.write(id + "," + o.customerId() + "," + o.status() + "," + money(total) + "," + o.createdAt() + "," + o.updatedAt() + "\n");
            }
        }));

        step(scale, "order_items", () -> copy("COPY order_items (id, order_id, product_id, quantity, unit_price) FROM STDIN (FORMAT csv)", out -> {
            long itemId = 0;
            for (long orderId = 1; orderId <= scale.orders; orderId++) {
                for (Item it : GEN.items(orderId, scale)) {
                    itemId++;
                    out.write(itemId + "," + orderId + "," + it.productId() + "," + it.quantity() + "," + money(priceCents[(int) it.productId()]) + "\n");
                }
            }
        }));

        step(scale, "Đặt lại sequence", Seeder::resetSequences);
        step(scale, "VACUUM ANALYZE", () -> {
            for (String t : TABLES) exec("VACUUM (ANALYZE) " + t);
        });

        long totalMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("%nTổng thời gian: %,d ms%n%n", totalMs);
        appendResult(scale, "TOTAL", totalMs);
        printSizes();
    }

    // ---------- các bước ----------

    @FunctionalInterface
    interface Step {
        void run() throws Exception;
    }

    private static void step(Scale scale, String name, Step step) throws Exception {
        long t0 = System.nanoTime();
        step.run();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("  %-20s %,10d ms%n", name, ms);
        appendResult(scale, name, ms);
    }

    /** Một lệnh COPY ... FROM STDIN, dữ liệu do {@code rows} ghi ra. */
    private static void copy(String sql, Rows rows) throws Exception {
        try (Connection c = Db.connect();
             Writer out = new BufferedWriter(new OutputStreamWriter(
                     new PGCopyOutputStream(c.unwrap(PGConnection.class), sql), StandardCharsets.UTF_8), 1 << 16)) {
            rows.writeTo(out);
        }
    }

    /**
     * Ta tự ghi giá trị id khi COPY, nên sequence của cột identity vẫn đứng ở 1.
     * Không đặt lại thì lần INSERT tiếp theo (không ghi id) sẽ lấy id = 1 → lỗi trùng khoá chính (P01).
     */
    private static void resetSequences() throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement()) {
            for (String t : TABLES) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT setval(pg_get_serial_sequence('" + t + "', 'id'), max(id)) FROM " + t)) {
                    rs.next();
                }
            }
        }
    }

    private static void printSizes() throws SQLException {
        try (Connection c = Db.connect()) {
            Db.print(c, """
                    SELECT relname                                        AS bang,
                           to_char(n_live_tup, 'FM999G999G999')           AS so_dong,
                           pg_size_pretty(pg_relation_size(relid))        AS du_lieu,
                           pg_size_pretty(pg_indexes_size(relid))         AS index,
                           pg_size_pretty(pg_total_relation_size(relid))  AS tong
                    FROM pg_stat_user_tables
                    WHERE relname IN ('customers', 'products', 'orders', 'order_items')
                    ORDER BY pg_total_relation_size(relid) DESC
                    """);
            Db.print(c, "SELECT pg_size_pretty(pg_database_size(current_database())) AS ca_database");
        }
    }

    // ---------- tiện ích ----------

    /** 12345678 xu → "123456.78" */
    private static String money(long cents) {
        return cents / 100 + "." + String.format("%02d", cents % 100);
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static void appendResult(Scale scale, String step, long ms) throws IOException {
        Files.createDirectories(RESULT_FILE.getParent());
        boolean newFile = !Files.exists(RESULT_FILE);
        String line = (newFile ? "time,scale,step,ms\n" : "")
                + LocalDateTime.now().withNano(0) + "," + scale + "," + step + "," + ms + "\n";
        Files.writeString(RESULT_FILE, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
