package org.example.problems;

import org.example.core.Db;
import org.example.core.LoadGenerator;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.example.core.LoadGenerator.sleepSeconds;

/**
 * P17: thêm ràng buộc trên bảng orders thật (mức L, 10 triệu dòng) trong lúc có tải nền.
 * Lệnh:
 *   check     CHECK (total_amount >= 0): thêm thẳng vs NOT VALID rồi VALIDATE
 *   fk        khoá ngoại orders.customer_id → customers: xoá FK đang có, thêm lại thẳng, rồi NOT VALID + VALIDATE
 *   notnull   SET NOT NULL thẳng vs mẹo CHECK (... IS NOT NULL) NOT VALID → VALIDATE → SET NOT NULL;
 *             thử thêm cú pháp NOT NULL ... NOT VALID (mới ở PostgreSQL 18)
 *   clean     xoá ràng buộc / cột p17_* nếu còn sót, đảm bảo FK orders → customers còn và đã VALIDATE
 * Ví dụ Program arguments: "P17 check", "P17 fk"
 *
 * Mỗi bước in: thời gian, và trạng thái ràng buộc (convalidated) sau bước đó.
 */
public class P17_Constraints {

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "check";
        switch (cmd) {
            case "check" -> check();
            case "fk" -> fk();
            case "notnull" -> notNull();
            case "clean" -> clean();
            default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (check | fk | notnull | clean)");
        }
    }

    // ================= CHECK =================

    static void check() throws Exception {
        String name = "p17_total_nonneg";
        exec("ALTER TABLE orders DROP CONSTRAINT IF EXISTS " + name);
        try (Connection ddl = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(3);
            step(ddl, load, "ALTER TABLE orders ADD CONSTRAINT " + name + " CHECK (total_amount >= 0)", name);
            sleepSeconds(3);
            step(ddl, load, "ALTER TABLE orders DROP CONSTRAINT " + name, name);
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders ADD CONSTRAINT " + name + " CHECK (total_amount >= 0) NOT VALID", name);
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders VALIDATE CONSTRAINT " + name, name);
            sleepSeconds(3);
        }
        exec("ALTER TABLE orders DROP CONSTRAINT IF EXISTS " + name);
        System.out.println("Đã xoá " + name + " (ràng buộc thật được thêm bằng Flyway: V011, V012)");
    }

    // ================= FOREIGN KEY =================

    static void fk() throws Exception {
        String name = fkName();
        try (Connection ddl = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(3);
            step(ddl, load, "ALTER TABLE orders DROP CONSTRAINT " + name, name);
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders ADD CONSTRAINT " + name
                    + " FOREIGN KEY (customer_id) REFERENCES customers (id)", name);
            sleepSeconds(3);
            step(ddl, load, "ALTER TABLE orders DROP CONSTRAINT " + name, name);
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders ADD CONSTRAINT " + name
                    + " FOREIGN KEY (customer_id) REFERENCES customers (id) NOT VALID", name);
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders VALIDATE CONSTRAINT " + name, name);
            sleepSeconds(3);
        } finally {
            ensureFk(name);
        }
    }

    /** Tên FK orders.customer_id → customers (V001 để PostgreSQL tự đặt, thường là orders_customer_id_fkey). */
    private static String fkName() throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("""
                SELECT conname FROM pg_constraint
                WHERE conrelid = 'orders'::regclass AND contype = 'f' AND confrelid = 'customers'::regclass""")) {
            return rs.next() ? rs.getString(1) : "orders_customer_id_fkey";
        }
    }

    /** Dù lệnh có lỗi giữa chừng, cuối cùng FK phải còn và đã VALIDATE. */
    private static void ensureFk(String name) throws SQLException {
        try (Connection c = Db.connect()) {
            String state = constraintState(c, name);
            if (state.contains("không tồn tại")) {
                exec(c, "ALTER TABLE orders ADD CONSTRAINT " + name + " FOREIGN KEY (customer_id) REFERENCES customers (id) NOT VALID");
                exec(c, "ALTER TABLE orders VALIDATE CONSTRAINT " + name);
            } else if (state.contains("convalidated=false")) {
                exec(c, "ALTER TABLE orders VALIDATE CONSTRAINT " + name);
            }
            System.out.println("FK sau cùng: " + constraintState(c, name));
        }
    }

    // ================= NOT NULL =================

    static void notNull() throws Exception {
        String col = "p17_source", chk = "p17_source_chk", nn = "p17_source_nn";
        exec("ALTER TABLE orders DROP COLUMN IF EXISTS " + col);
        try (Connection ddl = Db.connect(); LoadGenerator load = LoadGenerator.start(2, 2)) {
            sleepSeconds(3);
            step(ddl, load, "ALTER TABLE orders ADD COLUMN " + col + " text DEFAULT 'web'", null);   // metadata (P15)
            sleepSeconds(2);

            load.mark("--- Cách A: SET NOT NULL thẳng ---");
            step(ddl, load, "ALTER TABLE orders ALTER COLUMN " + col + " SET NOT NULL", null);
            sleepSeconds(3);
            step(ddl, load, "ALTER TABLE orders ALTER COLUMN " + col + " DROP NOT NULL", null);
            sleepSeconds(2);

            load.mark("--- Cách B: CHECK (... IS NOT NULL) NOT VALID → VALIDATE → SET NOT NULL ---");
            step(ddl, load, "ALTER TABLE orders ADD CONSTRAINT " + chk + " CHECK (" + col + " IS NOT NULL) NOT VALID", chk);
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders VALIDATE CONSTRAINT " + chk, chk);
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders ALTER COLUMN " + col + " SET NOT NULL", null);   // dùng CHECK, bỏ qua quét bảng
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders DROP CONSTRAINT " + chk, null);
            sleepSeconds(2);
            step(ddl, load, "ALTER TABLE orders ALTER COLUMN " + col + " DROP NOT NULL", null);
            sleepSeconds(2);

            load.mark("--- Cách C (PostgreSQL 18): ADD CONSTRAINT ... NOT NULL ... NOT VALID → VALIDATE ---");
            try {
                step(ddl, load, "ALTER TABLE orders ADD CONSTRAINT " + nn + " NOT NULL " + col + " NOT VALID", nn);
                sleepSeconds(2);
                step(ddl, load, "ALTER TABLE orders VALIDATE CONSTRAINT " + nn, nn);
            } catch (SQLException e) {
                load.mark("Cách C không chạy được: " + e.getSQLState() + " " + firstLine(e.getMessage()));
            }
            sleepSeconds(3);
        }
        exec("ALTER TABLE orders DROP COLUMN IF EXISTS " + col);
        System.out.println("Đã xoá cột " + col);
    }

    // ================= dọn dẹp =================

    static void clean() throws SQLException {
        exec("ALTER TABLE orders DROP CONSTRAINT IF EXISTS p17_total_nonneg",
             "ALTER TABLE orders DROP COLUMN IF EXISTS p17_source");
        ensureFk(fkName());
    }

    // ================= tiện ích =================

    /** Chạy 1 câu ALTER, đo thời gian, in trạng thái ràng buộc sau đó. */
    private static void step(Connection ddl, LoadGenerator load, String sql, String constraint) throws SQLException {
        load.mark("BẮT ĐẦU: " + sql);
        long a = System.nanoTime();
        exec(ddl, sql);
        double s = (System.nanoTime() - a) / 1e9;
        load.mark("XONG sau %.3f s%s".formatted(s, constraint == null ? "" : " | " + constraintState(ddl, constraint)));
    }

    private static String constraintState(Connection c, String name) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("""
                SELECT contype, convalidated FROM pg_constraint
                WHERE conrelid = 'orders'::regclass AND conname = '%s'""".formatted(name))) {
            if (!rs.next()) return name + ": không tồn tại";
            return "%s: loại %s, convalidated=%s".formatted(name, rs.getString(1), rs.getBoolean(2));
        }
    }

    private static void exec(String... sqls) throws SQLException {
        try (Connection c = Db.connect()) {
            for (String sql : sqls) exec(c, sql);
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
