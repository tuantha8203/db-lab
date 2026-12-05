package org.example.seed;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Sinh dữ liệu giả nhưng lệch như thật, và TẤT ĐỊNH: cùng seed + cùng id → luôn ra cùng một dòng
 * (sinh lại item của một đơn bất cứ lúc nào cũng ra y hệt, không cần giữ trong bộ nhớ).
 *
 * Độ lệch cố ý:
 *   - Khách: số ít khách có rất nhiều đơn (khách 1 ~1,6% tổng số đơn); Việt Nam ~70%, Nhật Bản 12% (Tokyo luôn ở Nhật Bản).
 *   - Đơn: xếp theo thời gian (id tăng = created_at tăng), trải 3 năm tới END.
 *   - Status theo tuổi đơn: đơn cũ chỉ DONE / CANCELLED; PENDING, PAID, SHIPPED chỉ có ở đơn gần đây.
 *     Tổng thể ~92% DONE, ~5% CANCELLED, còn lại PENDING / PAID / SHIPPED.
 *   - Mỗi đơn 1–5 item (trung bình 3).
 */
public final class DataGenerator {

    /** Mốc cuối của dữ liệu (đơn mới nhất). */
    public static final OffsetDateTime END = OffsetDateTime.of(2026, 11, 26, 0, 0, 0, 0, ZoneOffset.UTC);
    public static final OffsetDateTime START = END.minusYears(3);

    public enum Scale {
        S(10_000, 1_000, 50_000),
        M(100_000, 10_000, 1_000_000),
        L(1_000_000, 50_000, 10_000_000);

        public final int customers;
        public final int products;
        public final long orders;

        Scale(int customers, int products, long orders) {
            this.customers = customers;
            this.products = products;
            this.orders = orders;
        }
    }

    public record Customer(long id, String email, String fullName, String city, String country, OffsetDateTime createdAt) {}

    public record Product(long id, String sku, String name, String category, long priceCents, int stock) {}

    public record Order(long id, long customerId, String status, OffsetDateTime createdAt, OffsetDateTime updatedAt) {}

    public record Item(long productId, int quantity) {}

    private static final String[] FAMILY = {"Nguyễn", "Trần", "Lê", "Phạm", "Hoàng", "Huỳnh", "Phan", "Vũ", "Võ", "Đặng", "Bùi", "Đỗ"};
    private static final String[] MIDDLE = {"Văn", "Thị", "Minh", "Hữu", "Thanh", "Ngọc", "Đức", "Quốc"};
    private static final String[] GIVEN = {"An", "Bình", "Châu", "Dũng", "Giang", "Hà", "Hải", "Hùng", "Khánh", "Lan",
            "Linh", "Long", "Mai", "Nam", "Phúc", "Quân", "Sơn", "Tâm", "Thảo", "Trang", "Tuấn", "Vy"};

    /** Quốc gia (trọng số %) và các thành phố của nó (chia đều). 14 tổ hợp (quốc gia, thành phố). */
    private static final Object[][] PLACES = {
            {"Việt Nam", 70, new String[]{"Hà Nội", "TP. Hồ Chí Minh", "Đà Nẵng", "Hải Phòng", "Cần Thơ"}},
            {"Nhật Bản", 12, new String[]{"Tokyo", "Osaka", "Kyoto"}},
            {"Hàn Quốc", 6, new String[]{"Seoul", "Busan"}},
            {"Thái Lan", 5, new String[]{"Bangkok"}},
            {"Mỹ", 4, new String[]{"New York", "San Francisco"}},
            {"Singapore", 3, new String[]{"Singapore"}},
    };

    private static final String[] BRANDS = {"Nova", "Astra", "Zen", "Lumi", "Orion", "Vega", "Terra", "Pixel", "Atlas", "Echo"};
    private static final String[] KINDS = {"Phone", "Laptop", "Tablet", "Watch", "Earbuds", "Camera", "Speaker", "Monitor"};
    private static final String[] CATEGORIES = {"Điện thoại", "Máy tính", "Phụ kiện", "Âm thanh", "Máy ảnh", "Gia dụng"};

    private final long seed;

    public DataGenerator(long seed) {
        this.seed = seed;
    }

    // ================= khách hàng =================

    /** Khách thứ {@code id} trong {@code n} khách. created_at tăng theo id, trải đều 3 năm. */
    public Customer customer(long id, long n) {
        SplittableRandom r = rnd(1, id);
        String name = pick(r, FAMILY) + " " + pick(r, MIDDLE) + " " + pick(r, GIVEN);
        int w = r.nextInt(100), acc = 0;
        String country = null, city = null;
        for (Object[] p : PLACES) {
            acc += (int) p[1];
            if (w < acc) {
                country = (String) p[0];
                String[] cities = (String[]) p[2];
                city = cities[r.nextInt(cities.length)];
                break;
            }
        }
        return new Customer(id, "user" + id + "@example.com", name, city, country, timeAt(id, n, r));
    }

    // ================= sản phẩm =================

    public Product product(long id) {
        SplittableRandom r = rnd(2, id);
        String name = pick(r, BRANDS) + " " + (char) ('A' + r.nextInt(26)) + (1 + r.nextInt(99)) + " " + pick(r, KINDS);
        long priceCents = (50_000L + r.nextLong(19_950_000L)) * 100;    // 50 000 → 20 000 000
        return new Product(id, "SKU-%07d".formatted(id), name, pick(r, CATEGORIES), priceCents, r.nextInt(1_000));
    }

    // ================= đơn hàng =================

    public Order order(long id, Scale scale) {
        SplittableRandom r = rnd(3, id);
        OffsetDateTime created = timeAt(id, scale.orders, r);
        return new Order(id, customerId(r, scale.customers), status(r, created), created,
                created.plusMinutes(r.nextInt(60 * 24 * 3)));
    }

    /** Một nửa số đơn chia đều cho mọi khách, một nửa dồn về khách có id nhỏ (lũy thừa 4) → vài khách rất nhiều đơn. */
    private static long customerId(SplittableRandom r, long customers) {
        double u = r.nextDouble();
        if (r.nextBoolean()) u = Math.pow(u, 4);
        return Math.min(customers, 1 + (long) (u * customers));
    }

    /** Status theo tuổi đơn tính tới END. */
    private static String status(SplittableRandom r, OffsetDateTime created) {
        long ageDays = Duration.between(created, END).toDays();
        int p = r.nextInt(100);
        if (ageDays < 7) return p < 30 ? "PENDING" : p < 60 ? "PAID" : p < 90 ? "SHIPPED" : "CANCELLED";
        if (ageDays < 30) return p < 10 ? "PENDING" : p < 25 ? "PAID" : p < 55 ? "SHIPPED" : p < 95 ? "DONE" : "CANCELLED";
        if (ageDays < 120) return p < 5 ? "PENDING" : p < 10 ? "PAID" : p < 20 ? "SHIPPED" : p < 95 ? "DONE" : "CANCELLED";
        return r.nextInt(1000) < 948 ? "DONE" : "CANCELLED";
    }

    /** Các dòng của đơn {@code orderId}: 1–5 item, sản phẩm ngẫu nhiên, mỗi item 1–3 cái. */
    public List<Item> items(long orderId, Scale scale) {
        SplittableRandom r = rnd(4, orderId);
        int n = 1 + r.nextInt(5);
        List<Item> items = new ArrayList<>(n);
        for (int i = 0; i < n; i++) items.add(new Item(1 + r.nextInt(scale.products), 1 + r.nextInt(3)));
        return items;
    }

    // ================= tiện ích =================

    /** Thời điểm của phần tử thứ {@code id} trong {@code n}: rải đều từ START tới END, lệch ngẫu nhiên trong ô của nó. */
    private static OffsetDateTime timeAt(long id, long n, SplittableRandom r) {
        long totalSec = Duration.between(START, END).toSeconds();
        double slot = (double) totalSec / n;
        long sec = (long) ((id - 1) * slot + r.nextDouble() * slot);
        return START.plusSeconds(Math.min(sec, totalSec - 1));
    }

    /** Bộ sinh số ngẫu nhiên riêng cho (loại dữ liệu, id): tất định, không phụ thuộc thứ tự sinh. */
    private SplittableRandom rnd(long kind, long id) {
        long x = seed * 0x9E3779B97F4A7C15L + kind * 0xC2B2AE3D27D4EB4FL + id;
        x ^= (x >>> 33);
        x *= 0xFF51AFD7ED558CCDL;
        x ^= (x >>> 33);
        return new SplittableRandom(x);
    }

    private static String pick(SplittableRandom r, String[] xs) {
        return xs[r.nextInt(xs.length)];
    }
}
