package org.example.core;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Tải nền cho P15–P18: giả lập app đang chạy trong lúc migration.
 * - {@code readers} luồng đọc liên tục: 20 đơn mới nhất của một khách ngẫu nhiên (Q2, đi qua index).
 * - {@code writers} luồng ghi liên tục: UPDATE updated_at của một đơn ngẫu nhiên.
 * Mỗi luồng 1 connection riêng, mỗi câu tự commit.
 * Mỗi giây in 1 dòng: số câu đọc / ghi xong trong giây đó, câu chậm nhất, số câu đang kẹt (chạy > 1 s) và kẹt lâu nhất.
 * {@link #mark(String)} chèn 1 dòng sự kiện ("bắt đầu ALTER"...) vào giữa các dòng đó.
 *
 * Dùng: try (LoadGenerator load = LoadGenerator.start(2, 2)) { ... load.mark("..."); ... }
 */
public final class LoadGenerator implements AutoCloseable {

    private final List<Connection> conns = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicLongArray inFlightSince;            // mỗi luồng: thời điểm bắt đầu câu đang chạy, 0 = rảnh
    private final AtomicLong reads = new AtomicLong(), writes = new AtomicLong(), maxNanos = new AtomicLong();
    private final AtomicInteger errors = new AtomicInteger();
    private final AtomicLong totalReads = new AtomicLong(), totalWrites = new AtomicLong();
    private volatile long worstNanos;
    private volatile boolean running = true;
    private final long t0 = System.nanoTime();
    private final long maxCustomer, maxOrder;

    private LoadGenerator(int readers, int writers) throws SQLException {
        try (Connection c = Db.connect(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT (SELECT max(id) FROM customers), (SELECT max(id) FROM orders)")) {
            rs.next();
            maxCustomer = rs.getLong(1);
            maxOrder = rs.getLong(2);
        }
        inFlightSince = new AtomicLongArray(readers + writers);
        for (int i = 0; i < readers + writers; i++) conns.add(Db.connect());
    }

    public static LoadGenerator start(int readers, int writers) throws SQLException {
        LoadGenerator g = new LoadGenerator(readers, writers);
        System.out.printf("Tải nền: %d luồng đọc (20 đơn mới nhất của 1 khách) + %d luồng ghi (UPDATE 1 đơn), mỗi giây in 1 dòng.%n",
                readers, writers);
        System.out.printf("%6s %8s %8s %10s %6s %10s %6s%n", "giây", "đọc/s", "ghi/s", "chậm nhất", "kẹt", "kẹt lâu", "lỗi");
        for (int i = 0; i < readers + writers; i++) {
            int slot = i;
            boolean writer = i >= readers;
            g.threads.add(Thread.ofVirtual().start(() -> g.work(slot, writer)));
        }
        g.threads.add(Thread.ofVirtual().start(g::report));
        return g;
    }

    private void work(int slot, boolean writer) {
        Connection c = conns.get(slot);
        String sql = writer
                ? "UPDATE orders SET updated_at = now() WHERE id = ?"
                : "SELECT id, status, total_amount FROM orders WHERE customer_id = ? ORDER BY created_at DESC LIMIT 20";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            while (running) {
                ps.setLong(1, 1 + ThreadLocalRandom.current().nextLong(writer ? maxOrder : maxCustomer));
                long a = System.nanoTime();
                inFlightSince.set(slot, a);
                try {
                    if (writer) ps.executeUpdate();
                    else try (ResultSet rs = ps.executeQuery()) { while (rs.next()) { } }
                    long d = System.nanoTime() - a;
                    maxNanos.accumulateAndGet(d, Math::max);
                    if (d > worstNanos) worstNanos = d;
                    (writer ? writes : reads).incrementAndGet();
                    (writer ? totalWrites : totalReads).incrementAndGet();
                } catch (SQLException e) {
                    if (running) errors.incrementAndGet();
                } finally {
                    inFlightSince.set(slot, 0);
                }
            }
        } catch (SQLException ignored) {
        }
    }

    private void report() {
        long next = t0;
        while (running) {
            next += 1_000_000_000L;
            try {
                Thread.sleep(Math.max(0, (next - System.nanoTime()) / 1_000_000));
            } catch (InterruptedException e) {
                return;
            }
            if (!running) return;
            long now = System.nanoTime();
            int stuck = 0;
            long oldest = 0;
            for (int i = 0; i < inFlightSince.length(); i++) {
                long since = inFlightSince.get(i);
                if (since != 0 && now - since > 1_000_000_000L) {
                    stuck++;
                    oldest = Math.max(oldest, now - since);
                }
            }
            synchronized (System.out) {
                System.out.printf("%6.0f %8d %8d %8.0f ms %6d %8.1f s %6d%n", (now - t0) / 1e9,
                        reads.getAndSet(0), writes.getAndSet(0), maxNanos.getAndSet(0) / 1e6, stuck, oldest / 1e9,
                        errors.getAndSet(0));
            }
        }
    }

    /** In 1 dòng sự kiện kèm mốc giây, nằm giữa các dòng tải. */
    public void mark(String event) {
        synchronized (System.out) {
            System.out.printf("%6.1f  >>> %s%n", (System.nanoTime() - t0) / 1e9, event);
        }
    }

    public static void sleepSeconds(double s) throws InterruptedException {
        Thread.sleep((long) (s * 1000));
    }

    @Override
    public void close() {
        running = false;
        for (Connection c : conns) {
            try {
                c.close();                      // đóng connection: câu đang kẹt (nếu có) cũng dừng
            } catch (SQLException ignored) {
            }
        }
        for (Thread t : threads) {
            try {
                t.join(5_000);
            } catch (InterruptedException ignored) {
            }
        }
        System.out.printf("Tải nền dừng: tổng %,d câu đọc, %,d câu ghi, câu chậm nhất %.1f s.%n",
                totalReads.get(), totalWrites.get(), worstNanos / 1e9);
    }
}
