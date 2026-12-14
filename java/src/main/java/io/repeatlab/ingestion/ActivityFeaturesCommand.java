package io.repeatlab.ingestion;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class ActivityFeaturesCommand {
    private static final String SCHEMA = "repeatlab-activity-features";
    private static final String OUTPUT_FILE = "activity_features.jsonl";
    private static final Set<String> OPTIONS =
            Set.of("--input", "--config", "--observed-from", "--snapshot-time", "--output");

    private ActivityFeaturesCommand() {}

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length != 1 + 2 * OPTIONS.size()) return 64;
        Map<String, String> options = new HashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if (!OPTIONS.contains(args[i]) || args[i + 1].isBlank()
                    || options.putIfAbsent(args[i], args[i + 1]) != null) return 64;
        }
        LocalDateTime from, cutoff;
        Path input, config, output;
        try {
            from = ObservedOrdersArguments.parseBound(options.get("--observed-from"));
            cutoff = ObservedOrdersArguments.parseBound(options.get("--snapshot-time"));
            if (from.isAfter(cutoff)) return 64;
            input = Path.of(options.get("--input"));
            config = Path.of(options.get("--config"));
            output = Path.of(options.get("--output"));
        } catch (DateTimeParseException | InvalidPathException invalid) { return 64; }

        TransactionalOutput transaction = null;
        Instant started = Instant.now();
        String stageName = "output_reservation";
        try {
            output = ObservedOrdersArguments.resolveOutput(output);
            input = ObservedOrdersArguments.resolveSource(input, output, "raw");
            config = ObservedOrdersArguments.resolveSource(config, output, "config");
            transaction = new TransactionalOutput(output);
            Path stage = transaction.staging();
            stageName = "config";
            CleaningPolicy policy = CleaningPolicy.read(config);
            stageName = "raw_validation";
            RawDataset raw = new RawDataset(input, stage);
            stageName = "history";
            ActivityHistory history = ActivityHistory.read(raw, policy, from, cutoff);
            raw.releaseSnapshot();
            stageName = "sql";
            ActivityAnalytics.Result features = ActivityAnalytics.run(history, cutoff, stage);
            stageName = "publication";
            var result = describe(raw, policy, from, cutoff, history, features, stage);
            transaction.publish(List.of(OUTPUT_FILE), result.hashes(), result.manifest(),
                    Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                            "finished_at", Instant.now().toString()));
            out.println("Completed: " + features.rows() + " customers");
            return result.withErrors() ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", "ACTIVITY_FEATURES_FAILED",
                    "stage", stageName, "error_type", failure.getClass().getSimpleName(),
                    "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (transaction != null) transaction.failed(fatal);
            } catch (IOException diagnosticFailure) {
                err.println("ACTIVITY_FEATURES_FAILED: cleanup or failure diagnostics incomplete");
            }
            return 1;
        }
    }

    record Snapshot(Map<String, String> hashes, Map<String, Object> manifest, boolean withErrors) {}

    static Snapshot describe(RawDataset raw, CleaningPolicy policy, LocalDateTime from, LocalDateTime cutoff,
                             ActivityHistory history, ActivityAnalytics.Result features, Path stage) throws IOException {
        boolean withErrors = history.undatedRows() > 0 || history.missingInvoiceRows() > 0
                || history.quarantinedInvoices() > 0;
        var counts = Json.object("customers", features.rows(), "eligible_orders", history.purchases().size(),
                "undated_rows", history.undatedRows(), "dated_rows_without_invoice", history.missingInvoiceRows(),
                "quarantined_history_invoices", history.quarantinedInvoices());
        var hashes = Map.of(OUTPUT_FILE, Json.hash(stage.resolve(OUTPUT_FILE)));
        var manifest = Json.object("schema", SCHEMA, "schema_version", 1, "policy_version", "event-time-v1",
                "feature_version", "activity-v1", "status", "completed", "data_status", withErrors ? "quarantined" : "ok",
                "input", raw.provenance(), "config_sha256", policy.hash(),
                "snapshot_time", DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(cutoff),
                "observed_from", DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(from),
                "complete_windows_days", history.completeWindows(), "feature_allowlist", ActivityAnalytics.FEATURES,
                "counts", counts, "engine", Json.object("name", "DuckDB", "version", features.engine()),
                "decimal_scale", features.scale(), "sql_sha256", features.sqlHashes(), "artifacts", hashes);
        return new Snapshot(hashes, manifest, withErrors);
    }
}
