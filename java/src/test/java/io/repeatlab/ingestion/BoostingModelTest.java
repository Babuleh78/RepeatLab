package io.repeatlab.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BoostingModelTest {
    private static ObjectNode model() throws Exception {
        var trees = new ArrayList<List<Map<String, Object>>>();
        trees.add(List.of(
                Json.object("feature", 2, "threshold", 0.335, "missing_left", true, "left", 1, "right", 2),
                Json.object("value", -2.0), Json.object("value", 1.0)));
        for (int i = 1; i < 100; i++) trees.add(List.of(Json.object("value", 0.0)));
        String hash = "d".repeat(64);
        return (ObjectNode) StrictJson.parse(Json.encode(Json.object(
                "schema", "repeatlab-purchase-b3", "schema_version", 1, "model", "B3",
                "sklearn_version", "1.9.1", "generator_commit", "f".repeat(40),
                "training_cutoff", "2021-06-01T00:00:00", "freeze_time", "2021-07-01T00:00:00",
                "training_rows", 250, "training_positives", 80, "training_snapshots", 4,
                "feature_version", "activity-v1", "feature_allowlist", ActivityAnalytics.FEATURES,
                "observed_features", ActivityAnalytics.FEATURES.subList(0, 3), "horizon_days", 30,
                "config_sha256", hash, "sql_sha256", Map.of("activity_features.sql", hash),
                "input_manifest_sha256", hash, "experiments_manifest_sha256", hash, "data_status", "ok",
                "parameters", BoostingModel.parameters(), "baseline", 0.5, "trees", trees)));
    }

    @Test void exactBoundaryMissingAndRightChild() throws Exception {
        var input = new double[9];
        Arrays.fill(input, Double.NaN);
        var doc = model();
        var model = BoostingModel.parse(doc);
        double left = 1 / (1 + Math.exp(1.5));
        double right = 1 / (1 + Math.exp(-1.5));
        assertEquals(left, model.probability(input), 1e-15);
        input[2] = 0.335;
        assertEquals(left, model.probability(input), 1e-15);
        input[2] = Math.nextUp(0.335);
        assertEquals(right, model.probability(input), 1e-15);
        ((ObjectNode) doc.at("/trees/0/0")).put("missing_left", false);
        input[2] = Double.NaN;
        assertEquals(right, BoostingModel.parse(doc).probability(input), 1e-15);
    }

    @Test void parityChecksKeysCountsAndAbsoluteError(@TempDir Path root) throws Exception {
        String stamp = "2021-05-01T00:00:00";
        var time = LocalDateTime.parse(stamp);
        var calendar = new DevelopmentCalendar(time.minusDays(10), time.plusDays(31), List.of(time), List.of(time));
        var data = model().put("training_snapshots", 1).put("training_rows", 2).put("training_positives", 1);
        var model = BoostingModel.parse(data);
        Json.write(root.resolve("audit.json"), Json.object("snapshots", List.of(Json.object("snapshot_time", stamp,
                "customers", 2, "complete_labels", 2, "positive_labels", 1, "decimal_scale", 3))));
        try (var writer = Files.newBufferedWriter(root.resolve("features.jsonl"))) {
            for (String id : List.of("A", "B")) {
                var row = Json.object("customer_id", id, "snapshot_time", stamp,
                        "recency_days", 1, "order_count_7d", 1, "sales_amount_7d", "0.335");
                for (String key : ActivityAnalytics.FEATURES) row.putIfAbsent(key, null);
                Json.line(writer, row);
            }
        }
        var file = root.resolve("reference.jsonl");
        double p = 1 / (1 + Math.exp(1.5));
        var first = Json.object("customer_id", "A", "snapshot_time", stamp, "p_purchase", p);
        var last = Json.object("customer_id", "B", "snapshot_time", stamp, "p_purchase", p + 5e-13);
        String a = Json.encode(first) + "\n", b = Json.encode(last) + "\n";
        Files.writeString(file, a + b);
        var check = PredictionParity.verify(root, file, calendar, model);
        assertEquals(2, check.rows());
        assertEquals(5e-13, check.maximumError(), 1e-15);
        last.put("p_purchase", p + 2e-12);
        for (String invalid : List.of(a, b + a, a + b + a, a + Json.encode(last))) {
            Files.writeString(file, invalid);
            assertThrows(IOException.class, () -> PredictionParity.verify(root, file, calendar, model));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cycle", "shared", "outside", "unused", "boolean", "nan", "cutoff",
            "parameters", "labels", "unreachable", "missing", "unknown", "schema", "empty"})
    void rejectsMalformedModelsBeforeScoring(String fault) throws Exception {
        var root = model();
        var split = (ObjectNode) root.at("/trees/0/0");
        switch (fault) {
            case "cycle" -> split.put("left", 0);
            case "shared" -> split.put("right", 1);
            case "outside" -> split.put("right", 3);
            case "unused" -> split.put("feature", 4);
            case "boolean" -> split.put("missing_left", "true");
            case "nan" -> split.put("threshold", Double.POSITIVE_INFINITY);
            case "cutoff" -> root.put("freeze_time", "2021-05-01T00:00:00");
            case "parameters" -> ((ObjectNode) root.get("parameters")).put("openmp_threads", 2);
            case "labels" -> root.put("training_positives", 250);
            case "unreachable" -> split.removeAll().put("value", 1.0);
            case "missing" -> split.remove("feature");
            case "unknown" -> root.put("private", "invalid");
            case "schema" -> root.put("schema_version", 2);
            case "empty" -> root.putArray("trees");
            default -> throw new AssertionError();
        }
        assertThrows(IOException.class, () -> BoostingModel.parse(root));
    }
}
