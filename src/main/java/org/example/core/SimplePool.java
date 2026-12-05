package org.example.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Connection pool tối giản (P14), để hiểu một pool làm gì. Ngoài thực tế dùng HikariCP.
 * - Mở sẵn {@code size} connection lúc khởi tạo, giữ trong một hàng đợi.
 * - {@link #borrow(long)}: lấy 1 connection; hết thì CHỜ tới khi có người trả, quá thời gian thì báo lỗi.
 * - Trả bằng cách đóng {@link Lease} (try-with-resources): rollback nếu đang dở transaction, đưa lại vào hàng đợi.
 * - Connection hỏng (đã đóng) khi trả → mở connection mới thay thế.
 */
public final class SimplePool implements AutoCloseable {

    private final BlockingQueue<Connection> idle;
    private final List<Connection> all = new ArrayList<>();

    public SimplePool(int size) throws SQLException {
        idle = new ArrayBlockingQueue<>(size);
        for (int i = 0; i < size; i++) {
            Connection c = Db.connect();
            all.add(c);
            idle.add(c);
        }
    }

    /** Một lần mượn connection. Đóng (close) = trả lại pool, KHÔNG đóng connection thật. */
    public final class Lease implements AutoCloseable {
        private final Connection conn;
        private final long waitedNanos;

        private Lease(Connection conn, long waitedNanos) {
            this.conn = conn;
            this.waitedNanos = waitedNanos;
        }

        public Connection conn() {
            return conn;
        }

        /** Thời gian phải chờ trong hàng đợi của pool trước khi có connection. */
        public long waitedNanos() {
            return waitedNanos;
        }

        @Override
        public void close() {
            giveBack(conn);
        }
    }

    public Lease borrow(long timeoutMs) throws SQLException, InterruptedException {
        long t0 = System.nanoTime();
        Connection c = idle.poll(timeoutMs, TimeUnit.MILLISECONDS);
        if (c == null) throw new SQLException("Chờ connection quá " + timeoutMs + " ms (pool hết connection)");
        return new Lease(c, System.nanoTime() - t0);
    }

    private void giveBack(Connection c) {
        try {
            if (c.isClosed()) {
                c = replace(c);
            } else if (!c.getAutoCommit()) {
                c.rollback();                 // người dùng quên commit → không để transaction dở cho người sau
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            try {
                c = replace(c);
            } catch (SQLException ignored) {
                return;                       // không mở được connection mới: pool nhỏ đi 1
            }
        }
        idle.offer(c);
    }

    private synchronized Connection replace(Connection broken) throws SQLException {
        all.remove(broken);
        Connection fresh = Db.connect();
        all.add(fresh);
        return fresh;
    }

    @Override
    public synchronized void close() {
        for (Connection c : all) {
            try {
                c.close();
            } catch (SQLException ignored) {
            }
        }
        all.clear();
        idle.clear();
    }
}
