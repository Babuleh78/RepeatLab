package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** A checksum-bound activity snapshot and the numeric contract shared with model fitting. */
record ScoringInput(Path file, String manifestHash, String artifactHash, String dataStatus,
                    LocalDateTime snapshot, LocalDateTime observedFrom, List<Integer> windows,
                    long customers, int scale, long eligibleOrders) {
    private static final String FILE = "activity_features.jsonl";
    private static final String[] FIELDS = Stream.concat(Stream.of("customer_id", "snapshot_time"),
            ActivityAnalytics.FEATURES.stream()).toArray(String[]::new);
    private static final Pattern AMOUNT = Pattern.compile("(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?");

    record Row(String customer, double[] values, long knownOrders) {}

    static ScoringInput copy(Path source, Path staging, LocalDateTime freezeTime, String configHash, String sqlHash)
            throws IOException {
        Path marker = staging.resolve("manifest.json");
        ArtifactFiles.copy(source.resolve("manifest.json"), marker);
        JsonNode manifest = StrictJson.read(marker);
        StrictJson.keys(manifest, "schema", "schema_version", "policy_version", "feature_version", "status",
                "data_status", "input", "config_sha256", "snapshot_time", "observed_from", "complete_windows_days",
                "feature_allowlist", "counts", "engine", "decimal_scale", "sql_sha256", "artifacts");
        StrictJson.version(manifest);
        OrdersDataset.equalText(manifest, "schema", "repeatlab-activity-features");
        OrdersDataset.equalText(manifest, "policy_version", "event-time-v1");
        OrdersDataset.equalText(manifest, "feature_version", "activity-v1");
        OrdersDataset.equalText(manifest, "status", "completed");
        StrictJson.require(StrictJson.parse(Json.encode(ActivityAnalytics.FEATURES)).equals(manifest.get("feature_allowlist")),
                "Incompatible activity features");
        verifySource(manifest.get("input"));
        StrictJson.require(StrictJson.hash(manifest.get("config_sha256")).equals(configHash),
                "Incompatible cleaning configuration");
        JsonNode sql = manifest.get("sql_sha256");
        StrictJson.keys(sql, "activity_features.sql");
        StrictJson.require(StrictJson.hash(sql.get("activity_features.sql")).equals(sqlHash), "Incompatible feature SQL");
        JsonNode engine = manifest.get("engine");
        StrictJson.keys(engine, "name", "version");
        OrdersDataset.equalText(engine, "name", "DuckDB");
        StrictJson.require(!StrictJson.text(engine.get("version")).isBlank(), "Missing engine version");

        LocalDateTime snapshot = time(manifest.get("snapshot_time")), from = time(manifest.get("observed_from"));
        StrictJson.require(!snapshot.isBefore(freezeTime), "Snapshot predates model freeze");
        StrictJson.require(!from.isAfter(snapshot), "Invalid observation interval");
        List<Integer> complete = ActivityHistory.completeWindows(from, snapshot);
        StrictJson.require(StrictJson.parse(Json.encode(complete)).equals(manifest.get("complete_windows_days")),
                "Inconsistent activity window coverage");
        int scale = (int) StrictJson.integer(manifest.get("decimal_scale"), 0, 38);
        JsonNode counts = manifest.get("counts");
        StrictJson.keys(counts, "customers", "eligible_orders", "undated_rows", "dated_rows_without_invoice",
                "quarantined_history_invoices");
        long customers = OrdersDataset.count(counts, "customers");
        long orders = OrdersDataset.count(counts, "eligible_orders");
        StrictJson.require(orders >= customers && (customers == 0) == (orders == 0)
                && (customers == 0 || from.isBefore(snapshot)), "Inconsistent activity counts");
        long undated = OrdersDataset.count(counts, "undated_rows");
        long missing = OrdersDataset.count(counts, "dated_rows_without_invoice");
        long quarantined = OrdersDataset.count(counts, "quarantined_history_invoices");
        String status = undated > 0 || missing > 0 || quarantined > 0 ? "quarantined" : "ok";
        OrdersDataset.equalText(manifest, "data_status", status);

        JsonNode artifacts = manifest.get("artifacts");
        StrictJson.keys(artifacts, FILE);
        String hash = PurchaseEvaluationCommand.copyVerified(source, staging, artifacts, FILE);
        return new ScoringInput(staging.resolve(FILE), Json.hash(marker), hash, status,
                snapshot, from, complete, customers, scale, orders);
    }

    private static LocalDateTime time(JsonNode node) throws IOException {
        String text = StrictJson.text(node);
        try {
            LocalDateTime time = ObservedOrdersArguments.parseBound(text);
            StrictJson.require(DevelopmentCalendar.format(time).equals(text), "Noncanonical activity timestamp");
            return time;
        } catch (DateTimeParseException invalid) {
            throw new DiagnosticFailure("Invalid activity timestamp");
        }
    }

    private static void verifySource(JsonNode raw) throws IOException {
        StrictJson.keys(raw, "manifest_sha256", "source_sha256", "artifacts", "date_system");
        StrictJson.hash(raw.get("manifest_sha256"));
        StrictJson.hash(raw.get("source_sha256"));
        StrictJson.require(Set.of("1900", "1904").contains(StrictJson.text(raw.get("date_system"))), "Invalid date system");
        JsonNode files = raw.get("artifacts");
        StrictJson.keys(files, TransactionalOutput.ARTIFACTS.toArray(String[]::new));
        for (String name : TransactionalOutput.ARTIFACTS) StrictJson.hash(files.get(name));
    }

    private static boolean coversAllOrders(int days, Duration history) {
        // Eligible purchases are bounded by 180 days and by the inclusive start of observation.
        return days == 180 || history.equals(Duration.ofDays(days));
    }

    static Row parseRow(JsonNode row, LocalDateTime snapshot, List<Integer> windows, int scale, Duration history)
            throws IOException {
        StrictJson.keys(row, FIELDS);
        OrdersDataset.equalText(row, "snapshot_time", DevelopmentCalendar.format(snapshot));
        String customer = OrdersDataset.identifier(row.get("customer_id"));
        long recency = StrictJson.integer(row.get("recency_days"), 0, Math.min(history.toDays(), 180));
        double[] values = new double[ActivityAnalytics.FEATURES.size()];
        values[0] = recency;
        long lastCount = 0;
        BigDecimal lastAmount = BigDecimal.ZERO;
        int offset = 1;
        for (int days : ActivityHistory.WINDOWS) {
            JsonNode countNode = row.get(ActivityAnalytics.FEATURES.get(offset));
            JsonNode amountNode = row.get(ActivityAnalytics.FEATURES.get(offset + 1));
            if (!windows.contains(days)) {
                StrictJson.require(countNode.isNull() && amountNode.isNull(), "Values in incomplete activity window");
                values[offset++] = Double.NaN;
                values[offset++] = Double.NaN;
                continue;
            }
            long count = StrictJson.integer(countNode, lastCount, Long.MAX_VALUE);
            String text = StrictJson.text(amountNode);
            StrictJson.require(text.length() <= 40 && AMOUNT.matcher(text).matches(), "Invalid sales amount");
            BigDecimal amount = new BigDecimal(text);
            StrictJson.require(amount.scale() == scale && amount.precision() <= 38, "Invalid sales amount precision");
            StrictJson.require(amount.compareTo(lastAmount) == Long.compare(count, lastCount),
                    "Inconsistent cumulative sales");
            // A floored recency equal to a window may lie on or just outside its left boundary.
            if (recency < days || coversAllOrders(days, history))
                StrictJson.require(count > 0, "Missing observed purchase");
            else if (recency > days) StrictJson.require(count == 0, "Unexpected observed purchase");
            values[offset++] = count;
            values[offset++] = amount.doubleValue();
            lastCount = count;
            lastAmount = amount;
        }
        // Every eligible customer has at least one order, even when all windows are incomplete.
        return new Row(customer, values, Math.max(1, lastCount));
    }

    void verifyRows(long rows, long orders) throws IOException {
        StrictJson.require(rows == customers, "Activity customer count mismatch");
        boolean exact = !windows.isEmpty() && coversAllOrders(windows.getLast(), Duration.between(observedFrom, snapshot));
        StrictJson.require(exact ? orders == eligibleOrders : orders <= eligibleOrders,
                "Activity order count mismatch");
    }
}
