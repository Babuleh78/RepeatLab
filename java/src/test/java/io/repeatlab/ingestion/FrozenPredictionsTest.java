package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.WorkbookFixture.header;
import static io.repeatlab.ingestion.WorkbookFixture.number;
import static io.repeatlab.ingestion.WorkbookFixture.text;
import static io.repeatlab.ingestion.WorkbookFixture.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FrozenPredictionsTest {
    private static final LocalDateTime FIRST = LocalDateTime.parse("2021-07-01T00:00:00");
    private static final LocalDateTime FROM = FIRST.minusDays(9);
    private static final List<LocalDateTime> TIMES = List.of(FIRST, FIRST.plusMonths(1), FIRST.plusMonths(2));

    private static String sale(int n, String invoice, String customer, String when, String price) {
        return "<row r=\"" + n + "\">" + text("A" + n, invoice) + text("B" + n, "P") + text("C" + n, "Item")
                + number("D" + n, "1") + text("E" + n, when) + number("F" + n, price)
                + text("G" + n, customer) + text("H" + n, "Testland") + "</row>";
    }

    private static int run(String... args) {
        try (var quiet = new PrintStream(OutputStream.nullOutputStream())) {
            return Main.run(args, quiet, quiet);
        }
    }

    private static ObjectNode model(CleaningPolicy policy) throws Exception {
        var doc = BoostingModelTest.model().put("config_sha256", policy.hash());
        try (var sql = DuckDbReports.class.getResourceAsStream("/sql/activity_features.sql")) {
            doc.putObject("sql_sha256").put("activity_features.sql",
                    Json.hashText(new String(sql.readAllBytes(), StandardCharsets.UTF_8)));
        }
        return doc;
    }

    private static Path ingest(Path root, String rows) throws IOException {
        var raw = root.resolve("raw");
        Path book = write(root.resolve("book.xlsx"), false, header() + rows);
        assertEquals(0, run("ingest", "--input", book.toString(), "--output", raw.toString()));
        return raw;
    }

    private static CleaningPolicy policy(Path config) throws IOException {
        Json.write(config, Json.object("policy_version", "clean-v1", "service_codes", List.of()));
        return CleaningPolicy.read(config);
    }

    @Test void scoresOnlyPriorOrdersAndMatchesStandalonePredictions(@TempDir Path temp) throws Exception {
        Path raw = ingest(temp, sale(2, "S1", "A", "2021-07-01", "1")
                + sale(3, "S2", "B", "2021-08-01", "1")
                + sale(4, "S3", "C", "2021-07-31T23:59:59.9999999", "1")
                + sale(5, "S3", "D", "2021-08-01", "1")
                + sale(6, "S1", "E", "2021-09-01", "1"));
        Path config = temp.resolve("config.json");
        var policy = policy(config);
        Path stage = Files.createDirectory(temp.resolve("stage"));
        Path modelFile = stage.resolve(BoostingModel.FILE);
        Json.write(modelFile, model(policy));
        var model = BoostingModel.read(modelFile);
        String version = Json.hash(modelFile);
        Json.write(stage.resolve("manifest.json"), model.manifest(version));

        var result = FrozenPredictions.write(new RawDataset(raw, stage), policy, FROM, TIMES, model, stage);
        assertEquals("quarantined", result.dataStatus());
        var snapshots = result.snapshots();
        assertEquals(3, snapshots.size());
        assertEquals(0L, snapshots.getFirst().get("customers"));
        assertEquals(List.of(7), snapshots.getFirst().get("history_coverage"));
        assertEquals(List.of("incomplete_history"), snapshots.get(1).get("warnings"));
        assertEquals(List.of("incomplete_history", "quarantined_history"), snapshots.getLast().get("warnings"));

        var rows = OrdersDataset.rows(stage.resolve("predictions.jsonl"));
        // The invoice conflicts at the August and September boundaries affect only later snapshots.
        assertEquals(List.of("A", "C", "A", "B"), rows.stream().map(row -> row.get("customer_id").textValue()).toList());
        assertEquals(List.of(-31, 0, -62, -31), rows.stream().map(row -> row.get("b1_score").intValue()).toList());
        assertEquals(1 / (1 + Math.exp(1.5)), rows.getFirst().get("p_purchase").doubleValue(), 1e-15);
        assertEquals(1 / (1 + Math.exp(-1.5)), rows.get(1).get("p_purchase").doubleValue(), 1e-15);
        int index = 0;
        for (int i = 0; i < TIMES.size(); i++) {
            var features = temp.resolve("features-" + i);
            var scores = temp.resolve("scores-" + i);
            int expected = i == 2 ? 2 : 0;
            assertEquals(expected, run("activity-features", "--input", raw.toString(), "--config", config.toString(),
                    "--observed-from", DevelopmentCalendar.format(FROM),
                    "--snapshot-time", DevelopmentCalendar.format(TIMES.get(i)), "--output", features.toString()));
            assertEquals(expected, run("purchase-score", "--input", features.toString(), "--model", stage.toString(),
                    "--model-version", version, "--output", scores.toString()));
            assertEquals(Json.hash(features.resolve("manifest.json")), snapshots.get(i).get("data_version"));
            var standalone = StrictJson.read(scores.resolve("manifest.json"));
            var frozen = StrictJson.parse(Json.encode(snapshots.get(i)));
            StrictJson.keys(frozen, "snapshot_time", "data_version", "customers", "warnings", "history_coverage");
            for (String field : snapshots.get(i).keySet())
                assertEquals(standalone.get(field), frozen.get(field));
            for (var score : OrdersDataset.rows(scores.resolve("predictions.jsonl"))) {
                var row = (ObjectNode) rows.get(index++);
                assertEquals(80.0 / 250, row.remove("b0_probability").doubleValue());
                assertTrue(row.remove("b1_score").isIntegralNumber());
                assertEquals(score, row);
            }
        }
        assertEquals(rows.size(), index);
    }

    @ParameterizedTest
    @ValueSource(strings = {"config", "sql", "freeze"})
    void rejectsIncompatibleModelEvenOnEmptyHistory(String mismatch, @TempDir Path stage) throws Exception {
        Path raw = ingest(stage, sale(2, "S1", "A", "2021-09-01", "1"));
        var policy = policy(stage.resolve("config.json"));
        var doc = model(policy);
        switch (mismatch) {
            case "config" -> doc.put("config_sha256", "0".repeat(64));
            case "sql" -> doc.putObject("sql_sha256").put("activity_features.sql", "0".repeat(64));
            case "freeze" -> doc.put("freeze_time", "2021-07-01T00:00:01");
            default -> throw new AssertionError();
        }
        Json.write(stage.resolve(BoostingModel.FILE), doc);
        var input = new RawDataset(raw, stage);
        var model = BoostingModel.parse(doc);
        assertThrows(DiagnosticFailure.class, () -> FrozenPredictions.write(input, policy, FROM, TIMES, model, stage));
        assertFalse(Files.exists(stage.resolve("predictions.jsonl")));
    }

    @Test void failureOnTheLastDateRejectsTheWholeFile(@TempDir Path stage) throws Exception {
        Path raw = ingest(stage, sale(2, "S1", "A", "2021-06-30", "1")
                + sale(3, "S2", "B", "2021-08-31", "1E39"));
        var policy = policy(stage.resolve("config.json"));
        Json.write(stage.resolve(BoostingModel.FILE), model(policy));
        var input = new RawDataset(raw, stage);
        var model = BoostingModel.read(stage.resolve(BoostingModel.FILE));
        var cause = assertThrows(DiagnosticFailure.class,
                () -> FrozenPredictions.write(input, policy, FROM, TIMES, model, stage));
        assertEquals("SQL exact coefficient exceeds 38 digits", cause.getMessage());
        assertFalse(Files.exists(stage.resolve("predictions.jsonl")));
    }
}
