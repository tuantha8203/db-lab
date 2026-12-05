package org.example.problems;

import org.example.core.Bench;
import org.example.core.Db;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/**
 * P03: chọn kiểu ID cho khoá chính.
 * 4 bảng nháp giống nhau, chỉ khác kiểu id, mỗi bảng chỉ có 1 index (khoá chính):
 *   p03_bigint  bigint GENERATED ALWAYS AS IDENTITY   (8 byte, tăng dần)
 *   p03_uuid7   uuid DEFAULT uuidv7()                 (16 byte, tăng dần theo thời gian)
 *   p03_uuid4   uuid DEFAULT gen_random_uuid()        (16 byte, ngẫu nhiên)
 *   p03_text    text DEFAULT gen_random_uuid()::text  (36 ký tự, ngẫu nhiên, cách lưu hay gặp nhưng sai)
 * Lệnh:
 *   insert [n]   tạo lại 4 bảng, chèn n dòng (mặc định 10 000 000) theo lô 100 000 dòng / transaction
 *   index        kích thước và độ đầy của index khoá chính (pgstattuple)
 *   recent       "dòng mới nhất" theo id, thời điểm tạo trong UUIDv7, VACUUM rồi tra lại 1 000 dòng chèn gần nhất
 *   reindex      REINDEX index UUIDv4, so độ đầy / phân mảnh trước và sau
 *   clean        xoá 4 bảng nháp
 * Ví dụ Program arguments: "P03 insert", "P03 insert 2000000", "P03 index", "P03 recent", "P03 reindex"
 */
public class P03_IdTypes {

    private static final Path RESULT_FILE = Path.of("results", "P03.csv");
    private static final int BATCH = 100_000;
    private static final int REPORT_EVERY = 1_000_000;

    record IdType(String table, String idColumn) {}

    private static final List<IdType> TYPES = List.of(
            new IdType("p03_bigint", "id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY"),
            new IdType("p03_uuid7", "id uuid DEFAULT uuidv7() PRIMARY KEY"),
            new IdType("p03_uuid4", "id uuid DEFAULT gen_random_uuid() PRIMARY KEY"),
            new IdType("p03_text", "id text DEFAULT gen_random_uuid()::text PRIMARY KEY"));

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "insert";
        switch (cmd) {
            case "insert" -> insert(args.length > 1 ? Integer.parseInt(args[1]) : 10_000_000);
            case "index" -> index();
            case "recent" -> recent();
            case "reindex" -> reindex();
            case "clean" -> {
                for (IdType t : TYPES) exec("DROP TABLE IF EXISTS " + t.table());
                System.out.println("Đã xoá 4 bảng nháp p03_*");
            }
            default ->
                System.out.println("Lệnh không hợp lệ: " + cmd + " (insert [n] | index | recent | reindex | clean)");
        }
    }

    // ================= tốc độ insert, WAL =================

    static void insert(int n) throws Exception {
        try (Connection c = Db.connect()) {
            String scale = Bench.detectScale(c).name();
            System.out.printf(
                    "Chèn %,d dòng vào mỗi bảng, mỗi transaction %,d dòng. In tiến độ mỗi %,d dòng.%n",
                    n, BATCH, REPORT_EVERY);
            System.out.println(
                    "Cột 'dòng/s' là tốc độ của 1 triệu dòng VỪA chèn, để thấy tốc độ thay đổi khi bảng lớn dần.\n");

            StringBuilder summary = new StringBuilder();
            summary.append("%-13s %10s %10s %10s %10s %10s %10s%n"
                    .formatted("Bảng", "Tổng s", "Dòng/s", "WAL MB", "FPI", "Bảng MB", "Index MB"));

            for (IdType t : TYPES) {
                exec(
                        "DROP TABLE IF EXISTS " + t.table(),
                        "CREATE TABLE " + t.table() + " (" + t.idColumn() + """
                            , n bigint NOT NULL, customer_id bigint NOT NULL,
                              total_amount numeric(12,2) NOT NULL, created_at timestamptz NOT NULL DEFAULT now())\
                            """,
                        "CHECKPOINT"); // mọi bảng bắt đầu đo từ cùng một trạng thái

                String lsnBefore = queryString(c, "SELECT pg_current_wal_lsn()::text");
                long fpiBefore = walFpi(c);
                System.out.printf("--- %s ---%n%12s %10s %12s%n", t.table(), "Đã chèn", "ms", "dòng/s");

                String sql = "INSERT INTO " + t.table() + " (n, customer_id, total_amount) "
                        + "SELECT g, g % 1000000 + 1, 100000 FROM generate_series(?::bigint, ?::bigint) g";
                long t0 = System.nanoTime(), tReport = t0;
                try (PreparedStatement ps = c.prepareStatement(sql)) { // autocommit: mỗi lô 1 transaction
                    for (long from = 1; from <= n; from += BATCH) {
                        long to = Math.min(n, from + BATCH - 1);
                        ps.setLong(1, from);
                        ps.setLong(2, to);
                        ps.executeUpdate();
                        if (to % REPORT_EVERY == 0 || to == n) {
                            long now = System.nanoTime();
                            double ms = (now - tReport) / 1e6;
                            long rows = to % REPORT_EVERY == 0 ? REPORT_EVERY : to % REPORT_EVERY;
                            System.out.printf("%,12d %,10.0f %,12.0f%n", to, ms, rows * 1000.0 / ms);
                            tReport = now;
                        }
                    }
                }
                double totalMs = (System.nanoTime() - t0) / 1e6;
                double walMb = queryDouble(
                        c, "SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), '" + lsnBefore + "'::pg_lsn) / 1048576.0");
                long fpi = walFpi(c) - fpiBefore;
                double tableMb = queryDouble(c, "SELECT pg_relation_size('" + t.table() + "') / 1048576.0");
                double indexMb = queryDouble(c, "SELECT pg_indexes_size('" + t.table() + "') / 1048576.0");

                summary.append("%-13s %10.1f %,10.0f %,10.0f %,10d %,10.0f %,10.0f%n"
                        .formatted(t.table(), totalMs / 1000, n * 1000.0 / totalMs, walMb, fpi, tableMb, indexMb));
                Bench.appendCsv(
                        RESULT_FILE,
                        "time,scale,table,rows,ms,wal_mb,fpi,table_mb,index_mb",
                        "%s,%s,%d,%.0f,%.0f,%d,%.0f,%.0f"
                                .formatted(scale, t.table(), n, totalMs, walMb, fpi, tableMb, indexMb));
                System.out.println();
            }
            System.out.print(summary);
            System.out.println("\n"
                    + "FPI = full page image: số lần phải ghi cả trang 8 kB vào WAL (lần đầu sửa một trang sau mỗi"
                    + " checkpoint).");
            System.out.println("4 bảng được giữ lại cho các lệnh index, recent, reindex. Xoá bằng: P03 clean");
        }
    }

    /** Tổng số full page image đã ghi vào WAL (toàn cluster). Ép backend này đẩy số liệu thống kê trước khi đọc. */
    private static long walFpi(Connection c) throws SQLException {
        queryString(c, "SELECT pg_stat_force_next_flush()::text");
        return (long) queryDouble(c, "SELECT wal_fpi FROM pg_stat_wal");
    }

    // ================= index =================

    static void index() throws Exception {
        exec("CREATE EXTENSION IF NOT EXISTS pgstattuple");
        for (IdType t : TYPES) exec("ANALYZE " + t.table()); // cập nhật reltuples để tính byte mỗi dòng
        try (Connection c = Db.connect()) {
            Db.print(c, """
                SELECT c.relname                                   AS index,
                       pg_size_pretty(pg_relation_size(c.oid))     AS kich_thuoc,
                       s.leaf_pages                                AS trang_la,
                       s.avg_leaf_density                          AS do_day_pct,
                       s.leaf_fragmentation                        AS phan_manh_pct,
                       round(pg_relation_size(c.oid) / greatest(t.reltuples, 1)::numeric, 1) AS byte_moi_dong
                FROM pg_class c
                JOIN pg_index i ON i.indexrelid = c.oid
                JOIN pg_class t ON t.oid = i.indrelid
                CROSS JOIN LATERAL pgstatindex(c.oid) s
                WHERE t.relname IN ('p03_bigint', 'p03_uuid7', 'p03_uuid4', 'p03_text')
                ORDER BY pg_relation_size(c.oid)
                """);
            System.out.println("do_day_pct: trang lá đầy bao nhiêu % (B-tree mặc định để trống 10%, tối đa ~90%).");
            System.out.println("phan_manh_pct: % trang lá không nằm liền sau trang lá trước nó trên đĩa.");
        }
    }

    // ================= dòng mới nhất =================

    static void recent() throws Exception {
        try (Connection c = Db.connect()) {
            for (String t : List.of("p03_bigint", "p03_uuid7", "p03_uuid4")) {
                System.out.println("== " + t + ": 5 dòng có id lớn nhất (n lớn = chèn sau cùng)");
                Db.print(c, "SELECT n FROM " + t + " ORDER BY id DESC LIMIT 5");
            }
            System.out.println("== p03_uuid7: thời điểm tạo nằm sẵn trong id");
            Db.print(c, """
                SELECT id, uuid_extract_timestamp(id) AS luc_tao_theo_id, created_at
                FROM p03_uuid7 ORDER BY id DESC LIMIT 3\
                """);
            // VACUUM để visibility map được đặt → index-only scan không phải đọc heap, Buffers chỉ còn trang index
            System.out.println("VACUUM 4 bảng (để index-only scan không phải đọc heap)...");
            exec("VACUUM p03_bigint, p03_uuid7, p03_uuid4, p03_text");
            long from = (long) queryDouble(c, "SELECT max(n) FROM p03_bigint") - 1000;
            System.out.println();
            System.out.println(
                    "== Tra lại 1 000 dòng chèn gần nhất theo id (danh sách id lấy trước, không tính vào plan)");
            System.out.printf("%-12s %16s %10s %14s %10s%n", "Bảng", "Index Searches", "Trang", "Heap Fetches", "ms");
            for (IdType t : TYPES) {
                String type = t.idColumn().split(" ")[1]; // bigint | uuid | text
                String ids = queryString(c, "SELECT array_agg(id)::text FROM " + t.table() + " WHERE n > " + from);
                lookup(
                        c,
                        t.table(),
                        "SELECT count(*) FROM " + t.table() + " WHERE id = ANY ('" + ids + "'::" + type + "[])");
            }
            System.out.println("""

                Index Searches: số lần đi từ gốc xuống lá. Trang: số trang index đã chạm (hit + read).
                ID tăng dần: 1 000 id mới nhất nằm liền nhau ở vài trang lá cuối → 1 lần tra.
                ID ngẫu nhiên: 1 000 id rải khắp index → gần 1 000 lần tra, mỗi lần 3–4 trang.\
                """);
        }
    }

    // ================= REINDEX =================

    static void reindex() throws Exception {
        String q = """
            SELECT pg_size_pretty(pg_relation_size('p03_uuid4_pkey')) AS kich_thuoc,
                   round(avg_leaf_density::numeric, 1)                 AS do_day_pct,
                   round(leaf_fragmentation::numeric, 1)               AS phan_manh_pct
            FROM pgstatindex('p03_uuid4_pkey')\
            """;
        try (Connection c = Db.connect()) {
            exec("CREATE EXTENSION IF NOT EXISTS pgstattuple");
            System.out.println("== Trước REINDEX");
            Db.print(c, q);
            long t0 = System.nanoTime();
            exec("REINDEX INDEX p03_uuid4_pkey"); // chặn ghi; production dùng REINDEX INDEX CONCURRENTLY
            System.out.printf("REINDEX: %.1f s%n%n", (System.nanoTime() - t0) / 1e9);
            System.out.println("== Sau REINDEX");
            Db.print(c, q);
        }
    }

    /** Chạy EXPLAIN (ANALYZE, BUFFERS), chỉ in các con số cần so sánh. */
    private static void lookup(Connection c, String table, String sql) throws SQLException {
        String searches = "?", heap = "?", ms = "?";
        long pages = 0;
        boolean first = true;
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
            while (rs.next()) {
                String line = rs.getString(1).trim();
                if (line.startsWith("Index Searches:"))
                    searches = line.substring(15).trim();
                else if (line.startsWith("Heap Fetches:"))
                    heap = line.substring(13).trim();
                else if (line.startsWith("Execution Time:"))
                    ms = line.substring(15).replace("ms", "").trim();
                else if (first && line.startsWith("Buffers:")) { // dòng Buffers đầu tiên = tổng của cả câu
                    first = false;
                    var m = java.util.regex.Pattern.compile("(hit|read)=(\\d+)").matcher(line);
                    while (m.find()) pages += Long.parseLong(m.group(2));
                }
            }
        }
        System.out.printf("%-12s %16s %,10d %14s %10s%n", table, searches, pages, heap, ms);
    }

    // ================= tiện ích =================

    private static void exec(String... sqls) throws SQLException {
        try (Connection c = Db.connect();
                Statement st = c.createStatement()) {
            for (String sql : sqls) st.execute(sql);
        }
    }

    private static String queryString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static double queryDouble(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getDouble(1);
        }
    }
}
