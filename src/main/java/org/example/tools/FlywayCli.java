package org.example.tools;

import org.example.core.Db;
import org.example.core.Migrate;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.output.MigrateResult;

import java.sql.Connection;

/**
 * Công cụ FLYWAY: chạy và xem migration trong thư mục migrations/ (cấu hình ở core/Migrate.java).
 * Lệnh:
 *   migrate [v]  chạy các file chưa chạy; có [v] thì chỉ chạy tới version v (vd "migrate 006")
 *   info       trạng thái từng file: Success / Pending / Failed ...
 *   validate   so checksum file với lịch sử (báo lỗi nếu file đã chạy bị sửa)
 *   repair     sửa lịch sử: xoá dòng Failed, cập nhật checksum (dọn phần làm dở TRƯỚC khi repair)
 *   history    in bảng flyway_schema_history
 * Ví dụ Program arguments: "FLYWAY migrate 001", "FLYWAY migrate", "FLYWAY info"
 */
public class FlywayCli {

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "info";
        String target = cmd.equals("migrate") && args.length > 1 ? args[1] : null;
        Flyway flyway = Migrate.flyway(target);
        try {
            switch (cmd) {
                case "migrate" -> {
                    MigrateResult r = flyway.migrate();
                    System.out.printf("Đã chạy %d migration, schema đang ở version %s%n",
                            r.migrationsExecuted, r.targetSchemaVersion);
                }
                case "info" -> info(flyway);
                case "validate" -> {
                    flyway.validate();
                    System.out.println("Validate OK: file và lịch sử khớp nhau");
                }
                case "repair" -> {
                    flyway.repair();
                    System.out.println("Đã repair lịch sử");
                }
                case "history" -> {
                    try (Connection c = Db.connect()) {
                        Db.print(c, """
                                SELECT installed_rank, version, description, type, checksum,
                                       installed_on, execution_time AS ms, success
                                FROM flyway_schema_history ORDER BY installed_rank""");
                    }
                }
                default -> System.out.println("Lệnh không hợp lệ: " + cmd + " (migrate [version] | info | validate | repair | history)");
            }
        } catch (FlywayException e) {
            System.out.println("Flyway lỗi: " + e.getMessage());
        }
    }

    private static void info(Flyway flyway) {
        System.out.printf("%-8s %-45s %-10s %-20s %8s%n", "Version", "Mô tả", "Trạng thái", "Chạy lúc", "ms");
        for (MigrationInfo m : flyway.info().all()) {
            System.out.printf("%-8s %-45s %-10s %-20s %8s%n",
                    m.getVersion() == null ? "" : m.getVersion().getVersion(),
                    m.getDescription(),
                    m.getState().getDisplayName(),
                    m.getInstalledOn() == null ? "" : m.getInstalledOn().toString(),
                    m.getExecutionTime() == null ? "" : m.getExecutionTime().toString());
        }
        MigrationInfo current = flyway.info().current();
        System.out.println("\nVersion hiện tại: " + (current == null ? "(chưa có)" : current.getVersion()));
    }
}
