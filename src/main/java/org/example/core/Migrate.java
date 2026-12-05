package org.example.core;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;

/** Tạo đối tượng Flyway dùng chung (lệnh FLYWAY). Migration nằm ở thư mục migrations/ ở gốc project. */
public final class Migrate {

    /**
     * false: Flyway không giữ transaction riêng để khoá lịch sử trong lúc chạy.
     * Nếu true, file CREATE INDEX CONCURRENTLY (V002–V006, V010) bị treo vì phải chờ chính transaction đó (P16).
     */
    private static final boolean TRANSACTIONAL_LOCK = false;

    private Migrate() {}

    public static Flyway flyway() {
        return flyway(null);
    }

    /** @param target version cao nhất được chạy (vd "006"); null = chạy hết. */
    public static Flyway flyway(String target) {
        FluentConfiguration config = Flyway.configure()
                .dataSource(Db.URL, Db.USER, Db.PASSWORD)
                .locations("filesystem:migrations");
        if (target != null) config.target(target);

        // Cấu hình riêng cho PostgreSQL nằm trong "extension" của module flyway-database-postgresql
        config.getConfigurationExtension(PostgreSQLConfigurationExtension.class)
                .setTransactionalLock(TRANSACTIONAL_LOCK);

        return config.load();
    }
}
