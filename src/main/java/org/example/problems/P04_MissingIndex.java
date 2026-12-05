package org.example.problems;

import org.example.core.Bench;
import org.example.core.Bench.Result;
import org.example.core.Db;
import org.example.core.Queries;
import org.example.core.Queries.Query;
import org.example.seed.DataGenerator.Scale;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P04: truy vấn chậm khi bảng lớn vì thiếu index. Bộ truy vấn chuẩn Q1–Q7 (core/Queries).
 * Lệnh:
 *   run before|after   chạy Q1–Q7 ở mức dữ liệu đang có, ghi results/P04.csv (kèm nhãn) và plan vào
 *                      results/plans/P04_<nhãn>_<mức>_Qn.txt. "before" = chưa có 5 index (V002–V006), "after" = đã có
 *   explain Qn         in EXPLAIN (ANALYZE, BUFFERS) của một truy vấn
 *   indexes            liệt kê index của 4 bảng kèm kích thước
 *   compare            so sánh trung vị before / after mới nhất theo từng mức
 * Ví dụ Program arguments: "P04 run after", "P04 explain Q2", "P04 indexes", "P04 compare"
 */
public class P04_MissingIndex {

    private static final int MAX_RUNS = 5;
    private static final long BUDGET_MS = 15_000;
    private static final Path RESULT_FILE = Path.of("results", "P04.csv");
    private static final String CSV_HEADER = "time,label,scale,query,runs,min_ms,median_ms,max_ms,rows";

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "indexes";
        switch (cmd) {
            case "run" -> run(args.length > 1 ? args[1] : "after");
            case "explain" -> explain(args.length > 1 ? args[1].toUpperCase() : "Q1");
            case "indexes" -> indexes();
            case "compare" -> compare();
            default -> System.out.println("Lệnh không hợp lệ: " + cmd
                    + " (run before|after | explain Qn | indexes | compare)");
        }
    }

    // ================= Đo Q1–Q7 =================

    static void run(String label) throws Exception {
        if (!label.equals("before") && !label.equals("after")) {
            throw new IllegalArgumentException("Nhãn phải là before hoặc after");
        }
        try (Connection c = Db.connect()) {
            Scale scale = Bench.detectScale(c);
            System.out.printf("Nhãn: %s. Mức dữ liệu: %s (%,d đơn). Mỗi truy vấn: 1 lần khởi động + tối đa %d lần đo.%n%n",
                    label, scale, scale.orders, MAX_RUNS);
            exec(c, "SELECT pg_stat_statements_reset()");   // chỉ thấy lần chạy này

            System.out.printf("%-4s %-40s %5s %12s %12s %12s %8s%n",
                    "Q", "Mô tả", "Lần", "Min (ms)", "Trung vị", "Max (ms)", "Số dòng");
            for (Query q : Queries.forScale(scale, Db.customerNameColumn(c))) {
                Result r = Bench.measure(c, q, MAX_RUNS, BUDGET_MS);
                System.out.printf("%-4s %-40s %5d %,12.1f %,12.1f %,12.1f %,8d%n",
                        r.id(), q.title(), r.runs(), r.minMs(), r.medianMs(), r.maxMs(), r.rows());
                Bench.appendCsv(RESULT_FILE, CSV_HEADER, "%s,%s,%s,%d,%.1f,%.1f,%.1f,%d"
                        .formatted(label, scale, r.id(), r.runs(), r.minMs(), r.medianMs(), r.maxMs(), r.rows()));
                Bench.writeFile(Path.of("results", "plans", "P04_" + label + "_" + scale + "_" + q.id() + ".txt"),
                        Bench.explain(c, q));
            }

            System.out.println("\nPlan đã lưu vào results/plans/P04_" + label + "_" + scale + "_Qn.txt\n");
            System.out.println("== pg_stat_statements: block đọc từ cache (hit) và phải hỏi hệ điều hành (read) ==");
            Db.print(c, """
                    SELECT substring(query from '/\\* (Q[0-9]) \\*/') AS q,
                           calls,
                           round(mean_exec_time::numeric, 1) AS tb_ms,
                           shared_blks_hit  AS hit,
                           shared_blks_read AS read
                    FROM pg_stat_statements
                    WHERE query LIKE '%/* Q%'
                      AND query NOT LIKE 'EXPLAIN%'
                      AND toplevel
                    ORDER BY 1
                    """);
        }
    }

    static void explain(String id) throws Exception {
        try (Connection c = Db.connect()) {
            Scale scale = Bench.detectScale(c);
            Query q = Queries.forScale(scale, Db.customerNameColumn(c)).stream()
                    .filter(x -> x.id().equals(id))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Không có truy vấn " + id));
            System.out.println("Mức " + scale + ", " + q.id() + ": " + q.title() + "\n");
            System.out.println(q.sql() + "\n");
            System.out.println(Bench.explain(c, q));
        }
    }

    // ================= Index đang có =================

    static void indexes() throws Exception {
        try (Connection c = Db.connect()) {
            Db.print(c, """
                    SELECT t.relname                                AS bang,
                           i.relname                                AS index,
                           pg_size_pretty(pg_relation_size(i.oid))  AS kich_thuoc,
                           x.indisvalid                             AS hop_le,
                           pg_get_indexdef(i.oid)                   AS dinh_nghia
                    FROM pg_index x
                    JOIN pg_class i ON i.oid = x.indexrelid
                    JOIN pg_class t ON t.oid = x.indrelid
                    WHERE t.relname IN ('customers', 'products', 'orders', 'order_items')
                    ORDER BY t.relname, i.relname
                    """);
        }
    }

    // ================= So sánh before / after =================

    /** Trung vị mới nhất của từng (nhãn, mức, truy vấn). */
    static Map<String, Double> latestMedians() throws Exception {
        Map<String, Double> m = new LinkedHashMap<>();
        if (!Files.exists(RESULT_FILE)) return m;
        List<String> lines = Files.readAllLines(RESULT_FILE);
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",");            // time,label,scale,query,runs,min,median,max,rows
            m.put(f[1] + "_" + f[2] + "_" + f[3], Double.parseDouble(f[6]));   // dòng sau ghi đè → giữ lần mới nhất
        }
        return m;
    }

    static void compare() throws Exception {
        Map<String, Double> m = latestMedians();
        System.out.printf("%-5s %-4s %14s %14s %10s%n", "Mức", "Q", "before (ms)", "after (ms)", "Nhanh hơn");
        for (String scale : List.of("S", "M", "L")) {
            for (int i = 1; i <= 7; i++) {
                String b = "before_" + scale + "_Q" + i, a = "after_" + scale + "_Q" + i;
                if (!m.containsKey(b) || !m.containsKey(a)) continue;
                System.out.printf("%-5s %-4s %,14.1f %,14.1f %9.1fx%n",
                        scale, "Q" + i, m.get(b), m.get(a), m.get(b) / Math.max(m.get(a), 0.1));
            }
        }
        if (m.isEmpty()) System.out.println("Chưa có số đo. Chạy P04 run before (trước khi có index) và P04 run after.");
    }

    private static void exec(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
