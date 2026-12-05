package org.example;

import org.example.problems.*;
import org.example.seed.DataGenerator.Scale;
import org.example.seed.Seeder;
import org.example.tools.DbInfo;
import org.example.tools.FlywayCli;

import java.util.Arrays;

/**
 * Cửa vào duy nhất: tham số đầu là mã bài (P01–P19) hoặc công cụ (DB, FLYWAY, SEED), phần còn lại chuyển tiếp.
 * Mỗi bài Pxx đi với một file notes/problems/Pxx-*.md và một class problems/Pxx_*.java.
 * IntelliJ: Run → Edit Configurations → Program arguments, ví dụ "P10 all", "FLYWAY migrate", "SEED L".
 * Terminal: mvn -q compile exec:java -Dexec.mainClass=org.example.Main -Dexec.args="P10 all"
 */
public class Main {

    private static final String DEFAULT = "P10";

    public static void main(String[] args) throws Exception {
        String code = args.length > 0 ? args[0].toUpperCase() : DEFAULT;
        String[] rest = args.length > 1 ? Arrays.copyOfRange(args, 1, args.length) : new String[0];
        System.out.println(">>> Chạy " + code + " " + String.join(" ", rest) + "\n");

        switch (code) {
            // ---- công cụ ----
            case "DB" -> DbInfo.main(rest);                               // kiểm tra kết nối, phiên bản, tham số
            case "FLYWAY" -> FlywayCli.main(rest);                        // migrate | info | validate | repair | history
            case "SEED" -> Seeder.seed(Scale.valueOf(rest.length > 0 ? rest[0].toUpperCase() : "S"));   // S | M | L

            // ---- ghi chậm ----
            case "P01" -> P01_BulkWrite.main(rest);
            case "P02" -> P02_IndexWriteCost.main(rest);
            case "P03" -> P03_IdTypes.main(rest);
            // ---- đọc chậm ----
            case "P04" -> P04_MissingIndex.main(rest);
            case "P05" -> P05_IndexNotUsed.main(rest);
            case "P06" -> P06_BadEstimates.main(rest);
            case "P07" -> P07_Pagination.main(rest);
            case "P08" -> P08_NPlusOne.main(rest);
            case "P09" -> P09_Partitioning.main(rest);
            // ---- đồng thời ----
            case "P10" -> P10_LostUpdate.main(rest);
            case "P11" -> P11_Deadlock.main(rest);
            case "P12" -> P12_JobQueue.main(rest);
            case "P13" -> P13_Bloat.main(rest);
            case "P14" -> P14_Connection.main(rest);
            // ---- migration khi đang chạy ----
            case "P15" -> P15_SchemaLock.main(rest);
            case "P16" -> P16_IndexOnline.main(rest);
            case "P17" -> P17_Constraints.main(rest);
            case "P18" -> P18_Backfill.main(rest);
            case "P19" -> P19_ExpandContract.main(rest);
            default -> System.out.println("Không có: " + code + " (P01–P19 | DB | FLYWAY | SEED S|M|L)");
        }
    }
}
