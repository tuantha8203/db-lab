package org.example.problems;

import org.example.core.Db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P12: hàng đợi job trong PostgreSQL (bảng p12_jobs), nhiều worker cùng lấy job.
 * Mỗi job "xử lý" = ngủ workMs (giả lập gọi API, gửi mail...) rồi ghi 1 dòng vào p12_log.
 * Số dòng log > số job = có job bị xử lý trùng.
 *
 * Lệnh:
 *   run naive|forupdate|skiplocked|claim [workers] [jobs] [workMs]   1 cách lấy job (mặc định 8 worker, 1 000 job, 20 ms)
 *   all [workers] [jobs] [workMs]          chạy lần lượt cả 4 cách
 *   scale [jobs] [workMs]                  skiplocked với 1 / 2 / 4 / 8 / 16 / 32 worker (mặc định 400 job, 20 ms)
 *   crash lock|claim|slow                  worker w1 chết (lock / claim) hoặc chạy quá lease (slow); worker w2 làm tiếp
 *   backlog [doneRows] [n]                 bảng có sẵn doneRows job đã xong (mặc định 1 000 000), đo n lần lấy job
 *                                          (mặc định 50) khi chỉ có PK, rồi khi có partial index WHERE status = 'pending'
 *   clean                                  xoá p12_jobs, p12_log
 * Ví dụ Program arguments: "P12 all", "P12 scale", "P12 crash lock", "P12 crash claim", "P12 crash slow", "P12 backlog"
 */
public class P12_JobQueue {

    private static final int LEASE_SEC = 30;
    private static final String PICK = "SELECT id FROM p12_jobs WHERE status = 'pending' ORDER BY id LIMIT 1";
    private static final String CLAIM = """
            UPDATE p12_jobs
            SET status = 'running', locked_by = ?, locked_until = now() + ? * interval '1 second', attempts = attempts + 1
            WHERE id = (SELECT id FROM p12_jobs
                        WHERE status = 'pending' OR (status = 'running' AND locked_until < now())
                        ORDER BY id LIMIT 1
                        FOR UPDATE SKIP LOCKED)
            RETURNING id, attempts""";

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "all";
        switch (cmd) {
            case "run" -> {
                header();
                print(run(arg(args, 1, "skiplocked"), intArg(args, 2, 8), intArg(args, 3, 1000), intArg(args, 4, 20)), true);
            }
            case "all" -> {
                int w = intArg(args, 1, 8), j = intArg(args, 2, 1000), ms = intArg(args, 3, 20);
                header();
                for (String mode : List.of("naive", "forupdate", "skiplocked", "claim")) print(run(mode, w, j, ms), true);
            }
            case "scale" -> {
                int j = intArg(args, 1, 400), ms = intArg(args, 2, 20);
                header();
                for (int w : new int[]{1, 2, 4, 8, 16, 32}) print(run("skiplocked", w, j, ms), false);
            }
            case "crash" -> crash(arg(args, 1, "lock"));
            case "backlog" -> backlog(args.length > 1 ? Long.parseLong(args[1]) : 1_000_000, intArg(args, 2, 50));
            case "clean" -> {
                try (Connection c = Db.connect()) {
                    exec(c, "DROP TABLE IF EXISTS p12_log, p12_jobs");
                }
                System.out.println("Đã xoá p12_jobs, p12_log");
            }
            default -> System.out.println("Lệnh không hợp lệ: " + cmd
                    + " (run naive|forupdate|skiplocked|claim [workers] [jobs] [workMs] | all | scale | crash lock|claim|slow | backlog | clean)");
        }
    }

    // ================= các cách lấy job =================

    record Result(String mode, int workers, int jobs, int workMs, double seconds, long runs, long distinct,
                  long left, long empty, long rejected, long errors, String perWorker, String firstError) {}

    static Result run(String mode, int workers, int jobs, int workMs) throws Exception {
        if (!List.of("naive", "forupdate", "skiplocked", "claim").contains(mode)) {
            throw new IllegalArgumentException("mode: naive | forupdate | skiplocked | claim");
        }
        try (Connection c = Db.connect()) {
            reset(c, jobs, 0);
        }
        AtomicLong empty = new AtomicLong(), rejected = new AtomicLong(), errors = new AtomicLong();
        AtomicReference<String> firstError = new AtomicReference<>();
        List<Connection> conns = new ArrayList<>();
        for (int i = 0; i < workers; i++) conns.add(Db.connect());
        CountDownLatch go = new CountDownLatch(1);
        long t0;
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < workers; i++) {
                Connection c = conns.get(i);
                String name = "w" + (i + 1);
                ex.submit(() -> {
                    try {
                        go.await();
                        worker(mode, c, name, workMs, empty, rejected);
                    } catch (Exception e) {
                        errors.incrementAndGet();
                        firstError.compareAndSet(null, name + ": " + e.getMessage());
                    }
                    return null;
                });
            }
            t0 = System.nanoTime();
            go.countDown();
        }
        double s = secs(t0);
        for (Connection c : conns) c.close();

        try (Connection c = Db.connect()) {
            long left = queryLong(c, "SELECT count(*) FROM p12_jobs WHERE status <> 'done'");
            long runs = queryLong(c, "SELECT count(*) FROM p12_log");
            long distinct = queryLong(c, "SELECT count(DISTINCT job_id) FROM p12_log");
            String per = queryString(c, """
                    SELECT string_agg(worker || '=' || n, ' ' ORDER BY length(worker), worker)
                    FROM (SELECT worker, count(*) AS n FROM p12_log GROUP BY worker) s""");
            return new Result(mode, workers, jobs, workMs, s, runs, distinct, left, empty.get(), rejected.get(),
                    errors.get(), per, firstError.get());
        }
    }

    static void worker(String mode, Connection c, String name, int workMs, AtomicLong empty, AtomicLong rejected)
            throws Exception {
        switch (mode) {
            case "naive" -> {                                    // đọc rồi mới đánh dấu: 2 bước rời nhau
                while (true) {
                    Long id = one(c, PICK);
                    if (id == null) return;
                    update(c, "UPDATE p12_jobs SET status = 'running', locked_by = ?, attempts = attempts + 1 WHERE id = ?", name, id);
                    work(workMs);
                    done(c, id, name);
                }
            }
            case "forupdate", "skiplocked" -> {                  // giữ lock dòng suốt lúc xử lý, commit khi xong
                String sql = PICK + (mode.equals("forupdate") ? " FOR UPDATE" : " FOR UPDATE SKIP LOCKED");
                c.setAutoCommit(false);
                while (true) {
                    Long id = one(c, sql);
                    if (id == null) {
                        c.commit();
                        if (mode.equals("skiplocked")
                                || one(c, "SELECT 1 FROM p12_jobs WHERE status = 'pending' LIMIT 1") == null) {
                            c.commit();
                            return;
                        }
                        c.commit();
                        empty.incrementAndGet();                 // còn job mà không lấy được → thử lại
                        continue;
                    }
                    work(workMs);
                    done(c, id, name);
                    c.commit();
                }
            }
            case "claim" -> {                                    // transaction ngắn: đánh dấu running + lease, commit; xử lý ngoài transaction
                while (true) {
                    long[] j = claim(c, name, LEASE_SEC);
                    if (j == null) return;
                    work(workMs);
                    if (!finish(c, j[0], name)) rejected.incrementAndGet();
                }
            }
            default -> throw new IllegalStateException(mode);
        }
    }

    private static void header() {
        System.out.printf("%-11s %6s %6s %11s %7s %10s %9s %6s %5s %8s %8s %5s%n", "Cách", "worker", "job",
                "thời gian", "job/s", "lý tưởng", "lần xử lý", "trùng", "sót", "lấy rỗng", "từ chối", "lỗi");
    }

    private static void print(Result r, boolean perWorker) {
        double ideal = (double) r.jobs() * r.workMs() / r.workers() / 1000;
        System.out.printf("%-11s %6d %,6d %9.2f s %,7.0f %8.2f s %,9d %,6d %,5d %,8d %,8d %5d%n",
                r.mode(), r.workers(), r.jobs(), r.seconds(), r.distinct() / r.seconds(), ideal,
                r.runs(), r.runs() - r.distinct(), r.left(), r.empty(), r.rejected(), r.errors());
        if (perWorker) System.out.println("            số job mỗi worker: " + r.perWorker());
        if (r.firstError() != null) System.out.println("            lỗi đầu tiên: " + r.firstError());
    }

    // ================= worker chết / chạy quá lease =================

    static void crash(String mode) throws Exception {
        int lease = 3;
        try (Connection c = Db.connect()) {
            reset(c, 5, 0);
        }
        System.out.println("5 job (id 1-5). Worker w1 lấy job đầu tiên; worker w2 chạy liên tục để lấy job còn lại.\n");
        long t0 = System.nanoTime();
        Thread w1Thread = null;
        switch (mode) {
            case "lock" -> {
                Connection w1 = Db.connect();
                w1.setAutoCommit(false);
                Long id = one(w1, PICK + " FOR UPDATE SKIP LOCKED");
                log(t0, "w1 lấy job " + id + " bằng FOR UPDATE SKIP LOCKED (giữ lock trong transaction đang mở), bắt đầu xử lý");
                Thread.sleep(500);
                w1.close();
                log(t0, "w1 CHẾT giữa chừng (mất connection, chưa commit)");
            }
            case "claim" -> {
                Connection w1 = Db.connect();
                long[] j = claim(w1, "w1", lease);
                log(t0, "w1 claim job %d (status = running, lease %d s, đã commit), bắt đầu xử lý".formatted(j[0], lease));
                Thread.sleep(500);
                w1.close();
                log(t0, "w1 CHẾT giữa chừng, không bao giờ báo xong");
            }
            case "slow" -> {
                CountDownLatch claimed = new CountDownLatch(1);
                w1Thread = Thread.ofVirtual().start(() -> {
                    try (Connection w1 = Db.connect()) {
                        long[] j = claim(w1, "w1", lease);
                        log(t0, "w1 claim job %d (lease %d s), nhưng việc này mất 5 s".formatted(j[0], lease));
                        claimed.countDown();
                        Thread.sleep(5000);
                        boolean ok = finish(w1, j[0], "w1");
                        log(t0, "w1 làm xong job " + j[0] + " → báo xong: "
                                + (ok ? "được chấp nhận" : "BỊ TỪ CHỐI (job đã thuộc về worker khác)"));
                    } catch (Exception e) {
                        log(t0, "w1 lỗi: " + e.getMessage());
                        claimed.countDown();
                    }
                });
                claimed.await();
            }
            default -> throw new IllegalArgumentException("crash lock | crash claim | crash slow");
        }

        try (Connection w2 = Db.connect()) {
            long lastStatus = 0;
            while (secs(t0) < 10) {
                Long id;
                long attempts = 0;
                if (mode.equals("lock")) {
                    w2.setAutoCommit(false);
                    id = one(w2, PICK + " FOR UPDATE SKIP LOCKED");
                    if (id != null) done(w2, id, "w2");
                    w2.commit();
                    w2.setAutoCommit(true);
                } else {
                    long[] j = claim(w2, "w2", lease);
                    id = j == null ? null : j[0];
                    if (j != null) {
                        attempts = j[1];
                        finish(w2, j[0], "w2");
                    }
                }
                if (id != null) {
                    log(t0, "w2 lấy và xử lý xong job " + id + (attempts > 1 ? " (lần thử thứ " + attempts + ")" : ""));
                    continue;
                }
                boolean allDone = one(w2, "SELECT 1 FROM p12_jobs WHERE status <> 'done' LIMIT 1") == null;
                if (allDone && (w1Thread == null || !w1Thread.isAlive())) break;
                if (!allDone && System.nanoTime() - lastStatus > 1_000_000_000L) {
                    log(t0, "w2 không lấy được job nào; job chưa xong: " + queryString(w2, """
                            SELECT string_agg(id || ' ' || status
                                   || coalesce(' (lease còn ' || round(extract(epoch FROM locked_until - now())::numeric, 1) || ' s)', ''),
                                   ', ' ORDER BY id)
                            FROM p12_jobs WHERE status <> 'done'"""));
                    lastStatus = System.nanoTime();
                }
                Thread.sleep(200);
            }
            if (w1Thread != null) w1Thread.join();
            System.out.println();
            Db.print(w2, "SELECT id, status, attempts, locked_by FROM p12_jobs ORDER BY id");
            Db.print(w2, """
                    SELECT job_id, count(*) AS so_lan_xu_ly, string_agg(worker, ', ' ORDER BY at) AS xu_ly_boi
                    FROM p12_log GROUP BY job_id ORDER BY job_id""");
        }
    }

    // ================= bảng job lớn dần =================

    static void backlog(long doneRows, int n) throws Exception {
        try (Connection c = Db.connect()) {
            long t = System.nanoTime();
            reset(c, 1000, doneRows);
            System.out.printf("p12_jobs: %,d job đã xong (id thấp) + 1 000 job pending (id cao), tạo trong %.1f s%n%n", doneRows, secs(t));
            String sql = PICK + " FOR UPDATE SKIP LOCKED";
            measure(c, "Chỉ có PRIMARY KEY", sql, n);
            exec(c, "CREATE INDEX p12_jobs_pending_idx ON p12_jobs (id) WHERE status = 'pending'");
            exec(c, "ANALYZE p12_jobs");
            measure(c, "Thêm partial index (id) WHERE status = 'pending'", sql, n);
            Db.print(c, """
                    SELECT i.indexrelid::regclass AS index, pg_size_pretty(pg_relation_size(i.indexrelid)) AS kich_thuoc,
                           pg_size_pretty(pg_relation_size(i.indrelid)) AS bang
                    FROM pg_index i WHERE i.indrelid = 'p12_jobs'::regclass ORDER BY 1""");
        }
    }

    private static void measure(Connection c, String label, String sql, int n) throws SQLException {
        System.out.println("== " + label);
        c.setAutoCommit(false);
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
            while (rs.next()) System.out.println("   " + rs.getString(1));
        }
        c.rollback();
        double[] ms = new double[n];
        for (int i = 0; i < n; i++) {
            long t = System.nanoTime();
            Long id = one(c, sql);
            if (id != null) done(c, id, "w1");
            c.commit();
            ms[i] = (System.nanoTime() - t) / 1e6;
        }
        c.setAutoCommit(true);
        Arrays.sort(ms);
        System.out.printf("   %d lần lấy + đánh dấu xong 1 job: p50 %.2f ms, p95 %.2f ms%n%n",
                n, ms[n / 2], ms[Math.max(0, (int) Math.ceil(n * 0.95) - 1)]);
    }

    // ================= tiện ích =================

    private static void reset(Connection c, int pending, long done) throws SQLException {
        exec(c, "DROP TABLE IF EXISTS p12_log, p12_jobs");
        exec(c, """
                CREATE TABLE p12_jobs (
                    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    payload      int         NOT NULL,
                    status       text        NOT NULL DEFAULT 'pending',   -- pending | running | done
                    attempts     int         NOT NULL DEFAULT 0,
                    locked_by    text,
                    locked_until timestamptz,
                    created_at   timestamptz NOT NULL DEFAULT now(),
                    done_at      timestamptz
                )""");
        exec(c, "CREATE TABLE p12_log (job_id bigint NOT NULL, worker text NOT NULL, at timestamptz NOT NULL DEFAULT clock_timestamp())");
        if (done > 0) {
            exec(c, "INSERT INTO p12_jobs (payload, status, done_at) SELECT g, 'done', now() FROM generate_series(1, " + done + ") g");
        }
        exec(c, "INSERT INTO p12_jobs (payload) SELECT g FROM generate_series(1, " + pending + ") g");
        exec(c, "VACUUM ANALYZE p12_jobs");
    }

    /** Ghi "đã xử lý" (tác dụng phụ) + đánh dấu xong. Với forupdate/skiplocked chạy trong transaction đang giữ lock. */
    private static void done(Connection c, long id, String worker) throws SQLException {
        update(c, "INSERT INTO p12_log (job_id, worker) VALUES (?, ?)", id, worker);
        update(c, "UPDATE p12_jobs SET status = 'done', done_at = now() WHERE id = ?", id);
    }

    private static long[] claim(Connection c, String worker, int leaseSec) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(CLAIM)) {
            ps.setString(1, worker);
            ps.setInt(2, leaseSec);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new long[]{rs.getLong(1), rs.getLong(2)} : null;
            }
        }
    }

    /** Claim: việc đã làm (ghi log), rồi báo xong; chỉ được chấp nhận nếu job vẫn do worker này giữ. */
    private static boolean finish(Connection c, long id, String worker) throws SQLException {
        update(c, "INSERT INTO p12_log (job_id, worker) VALUES (?, ?)", id, worker);
        return update(c, """
                UPDATE p12_jobs SET status = 'done', done_at = now(), locked_until = NULL
                WHERE id = ? AND locked_by = ? AND status = 'running'""", id, worker) == 1;
    }

    private static void work(int ms) throws InterruptedException {
        if (ms > 0) Thread.sleep(ms);
    }

    private static void log(long t0, String msg) {
        System.out.printf("t=%4.1f s  %s%n", secs(t0), msg);
    }

    private static Long one(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static int update(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            return ps.executeUpdate();
        }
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

    private static String queryString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static double secs(long t0) {
        return (System.nanoTime() - t0) / 1e9;
    }

    private static String arg(String[] a, int i, String def) {
        return a.length > i ? a[i] : def;
    }

    private static int intArg(String[] a, int i, int def) {
        return a.length > i ? Integer.parseInt(a[i]) : def;
    }
}
