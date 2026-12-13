package io.repeatlab.ingestion;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ScoringInputTest {
    private static final String HASH = "a".repeat(64);
    private static final String FILE = "activity_features.jsonl";
    private static final String TIME = "2021-06-30T12:00:00.1234";
    private static final LocalDateTime SNAPSHOT = LocalDateTime.parse(TIME);
    private static final List<Integer> PARTIAL = List.of(7, 30, 90);

    private static ObjectNode row() throws IOException {
        return (ObjectNode) StrictJson.parse(Json.encode(Json.object(
                "customer_id", "00042", "snapshot_time", TIME, "recency_days", 7,
                "order_count_7d", 0, "sales_amount_7d", "0.00",
                "order_count_30d", 1, "sales_amount_30d", "0.01",
                "order_count_90d", 2, "sales_amount_90d", "1.25",
                "order_count_180d", null, "sales_amount_180d", null)));
    }

    private static ObjectNode manifest(Path directory) throws IOException {
        Files.writeString(directory.resolve(FILE), Json.encode(row()) + "\n");
        var raw = Json.object("manifest_sha256", HASH, "source_sha256", HASH, "date_system", "1900",
                "artifacts", Map.of("raw_transactions.jsonl", HASH, "issues.jsonl", HASH, "audit.json", HASH));
        var counts = Json.object("customers", 1, "eligible_orders", 3, "undated_rows", 2,
                "dated_rows_without_invoice", 0, "quarantined_history_invoices", 0);
        return (ObjectNode) StrictJson.parse(Json.encode(Json.object(
                "schema", "repeatlab-activity-features", "schema_version", 1, "policy_version", "event-time-v1",
                "feature_version", "activity-v1", "status", "completed", "data_status", "quarantined",
                "input", raw, "config_sha256", HASH, "snapshot_time", TIME,
                "observed_from", DevelopmentCalendar.format(SNAPSHOT.minusDays(180).plusNanos(1000)),
                "complete_windows_days", PARTIAL, "feature_allowlist", ActivityAnalytics.FEATURES,
                "counts", counts, "engine", Map.of("name", "DuckDB", "version", "v2.0.0"), "decimal_scale", 2,
                "sql_sha256", Map.of("activity_features.sql", HASH),
                "artifacts", Map.of(FILE, Json.hash(directory.resolve(FILE))))));
    }

    private static ScoringInput copy(Path root, ObjectNode manifest, LocalDateTime freeze) throws IOException {
        Json.write(root.resolve("manifest.json"), manifest);
        return ScoringInput.copy(root, Files.createDirectory(root.resolve("private")), freeze, HASH, HASH);
    }

    @Test void freezeInclusiveAndOneMicrosecondShortOfFullCoverage(@TempDir Path root) throws IOException {
        var input = copy(root, manifest(root), SNAPSHOT);
        assertEquals(PARTIAL, input.windows());
        assertEquals("quarantined", input.dataStatus());
        assertEquals(Json.hash(root.resolve("manifest.json")), input.manifestHash());
        assertEquals(Json.hash(root.resolve(FILE)), input.artifactHash());
        var record = ScoringInput.parseRow(StrictJson.read(input.file()), input.snapshot(), input.windows(), input.scale(),
                Duration.between(input.observedFrom(), SNAPSHOT));
        assertEquals("00042", record.customer());
        assertEquals(2, record.knownOrders());
        assertArrayEquals(new double[]{7, 0, 0, 1, 0.01, 2, 1.25, Double.NaN, Double.NaN}, record.values());
        input.verifyRows(1, 2);
        assertThrows(IOException.class, () -> input.verifyRows(1, 4));
        assertThrows(IOException.class, () -> input.verifyRows(2, 3));
    }

    @Test void reconcilesAllEligibleOrdersWithTheFullWindow(@TempDir Path root) throws IOException {
        var manifest = manifest(root);
        manifest.put("observed_from", DevelopmentCalendar.format(SNAPSHOT.minusDays(180)));
        manifest.withArray("complete_windows_days").add(180);
        var full = row().put("order_count_180d", 3).put("sales_amount_180d", "1.26");
        Files.writeString(root.resolve(FILE), Json.encode(full) + "\n");
        ((ObjectNode) manifest.get("artifacts")).put(FILE, Json.hash(root.resolve(FILE)));
        var input = copy(root, manifest, SNAPSHOT);
        input.verifyRows(1, ScoringInput.parseRow(full, SNAPSHOT, input.windows(), 2, Duration.ofDays(180)).knownOrders());
        assertThrows(IOException.class, () -> input.verifyRows(1, 2));
    }

    @ParameterizedTest
    @ValueSource(ints = {7, 30, 90})
    void reconcilesOrdersWhenHistoryIsExactlyOneWindow(int days, @TempDir Path root) throws IOException {
        var doc = manifest(root);
        doc.put("observed_from", DevelopmentCalendar.format(SNAPSHOT.minusDays(days)));
        var windows = doc.putArray("complete_windows_days");
        for (int window : PARTIAL) if (window <= days) windows.add(window);
        var input = copy(root, doc, SNAPSHOT);
        input.verifyRows(1, 3);
        assertThrows(IOException.class, () -> input.verifyRows(1, 2));
    }

    @Test void distinguishesTheLeftEndpointFromOneMicrosecondBeforeIt() throws IOException {
        var values = row();
        for (int days : List.of(30, 90)) {
            values.putNull("order_count_" + days + "d");
            values.putNull("sales_amount_" + days + "d");
        }
        var exact = Duration.ofDays(7);
        assertThrows(IOException.class, () -> ScoringInput.parseRow(values, SNAPSHOT, List.of(7), 2, exact));
        var earlier = ScoringInput.parseRow(values, SNAPSHOT, List.of(7), 2, exact.plusNanos(1000));
        assertEquals(0.0, earlier.values()[1]);
        values.put("order_count_7d", 1).put("sales_amount_7d", "0.01");
        assertEquals(1, ScoringInput.parseRow(values, SNAPSHOT, List.of(7), 2, exact).knownOrders());
    }

    @Test void rejectsSnapshotBeforeFreeze(@TempDir Path root) throws IOException {
        var manifest = manifest(root);
        assertThrows(IOException.class, () -> copy(root, manifest, SNAPSHOT.plusNanos(1000)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"timestamp", "calendar", "quality", "version", "features", "counts", "config", "sql",
            "raw", "engine", "artifact", "scale", "unexpected"})
    void rejectsInconsistentSnapshot(String field, @TempDir Path root) throws IOException {
        var doc = manifest(root);
        switch (field) {
            case "timestamp" -> doc.put("snapshot_time", TIME + "0");
            case "calendar" -> doc.withArray("complete_windows_days").add(180);
            case "quality" -> doc.put("data_status", "ok");
            case "version" -> doc.put("feature_version", "activity-v2");
            case "features" -> doc.withArray("feature_allowlist").add("future");
            case "counts" -> ((ObjectNode) doc.get("counts")).put("eligible_orders", 0);
            case "config" -> doc.put("config_sha256", "d".repeat(64));
            case "sql" -> ((ObjectNode) doc.get("sql_sha256")).put("activity_features.sql", "d".repeat(64));
            case "raw" -> ((ObjectNode) doc.get("input")).put("date_system", "unknown");
            case "engine" -> ((ObjectNode) doc.get("engine")).put("name", "unknown");
            case "artifact" -> Files.writeString(root.resolve(FILE), "{}");
            case "scale" -> doc.put("decimal_scale", 39);
            case "unexpected" -> doc.put("extra", "untrusted");
        }
        assertThrows(IOException.class, () -> copy(root, doc, SNAPSHOT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stale", "empty", "type", "extra", "missing", "duration", "recency", "orders",
            "precision", "decimal", "incomplete", "fractional", "cumulative"})
    void rejectsInconsistentFeatureRows(String field) throws IOException {
        var values = row();
        switch (field) {
            case "stale" -> values.put("snapshot_time", TIME + "1");
            case "empty" -> values.put("customer_id", "\u00a0");
            case "type" -> values.put("customer_id", 42);
            case "extra" -> values.put("label", 1);
            case "missing" -> values.remove("sales_amount_180d");
            case "duration" -> values.put("recency_days", 91);
            case "recency" -> values.put("recency_days", 6);
            case "orders" -> values.put("order_count_90d", 1);
            case "precision" -> values.put("sales_amount_90d", "1".repeat(37) + ".00");
            case "decimal" -> values.put("sales_amount_90d", "2e0");
            case "incomplete" -> values.put("order_count_180d", 0);
            case "fractional" -> values.put("order_count_90d", 2.0);
            case "cumulative" -> values.put("sales_amount_30d", "1.26");
        }
        assertThrows(IOException.class, () -> ScoringInput.parseRow(values, SNAPSHOT, PARTIAL, 2, Duration.ofDays(90)));
    }

    @Test void comparesAmountsBeforeConversionToDouble() throws IOException {
        var values = row().put("sales_amount_30d", "9007199254740992.01")
                .put("sales_amount_90d", "9007199254740992.02");
        var valid = ScoringInput.parseRow(values, SNAPSHOT, PARTIAL, 2, Duration.ofDays(90));
        assertEquals(valid.values()[4], valid.values()[6]);
        values.put("sales_amount_90d", "9007199254740992.00");
        assertThrows(IOException.class, () -> ScoringInput.parseRow(values, SNAPSHOT, PARTIAL, 2, Duration.ofDays(90)));
    }

    @Test void eligibleCustomerWithNoCompleteWindowStillAccountsForOneOrder() throws IOException {
        var values = row().put("recency_days", 1);
        for (String field : ActivityAnalytics.FEATURES) if (!field.equals("recency_days")) values.putNull(field);
        var result = ScoringInput.parseRow(values, SNAPSHOT, List.of(), 0, Duration.ofDays(1));
        assertEquals(1, result.knownOrders());
        for (int i = 1; i < result.values().length; i++) assertTrue(Double.isNaN(result.values()[i]));
    }
}
