package io.repeatlab.ingestion;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class DevelopmentDatasetCommand {
    private static final Set<String> OPTIONS = Set.of("--input", "--config", "--calendar", "--output");
    private static final List<String> ARTIFACTS =
            List.of("features.jsonl", "labels.jsonl", "split_manifest.jsonl", "audit.json");

    private DevelopmentDatasetCommand() {}

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length != 1 + 2 * OPTIONS.size()) return 64;
        Map<String, Path> paths = new HashMap<>();
        try {
            for (int i = 1; i < args.length; i += 2) {
                if (!OPTIONS.contains(args[i]) || args[i + 1].isBlank()
                        || paths.putIfAbsent(args[i], Path.of(args[i + 1])) != null) return 64;
            }
        } catch (InvalidPathException invalid) { return 64; }

        TransactionalOutput transaction = null;
        Instant started = Instant.now();
        String phase = "output_reservation";
        try {
            Path output = ObservedOrdersArguments.resolveOutput(paths.get("--output"));
            Path input = ObservedOrdersArguments.resolveSource(paths.get("--input"), output, "raw");
            Path config = ObservedOrdersArguments.resolveSource(paths.get("--config"), output, "config");
            Path dates = ObservedOrdersArguments.resolveSource(paths.get("--calendar"), output, "calendar");
            transaction = new TransactionalOutput(output);
            Path stage = transaction.staging();
            phase = "calendar";
            DevelopmentCalendar calendar = DevelopmentCalendar.read(dates);
            phase = "config";
            CleaningPolicy policy = CleaningPolicy.read(config);
            phase = "raw_validation";
            RawDataset raw = new RawDataset(input, stage);
            phase = "history";
            var history = DevelopmentHistory.read(raw, policy, calendar.from(), calendar.until(), calendar.snapshots());
            raw.releaseSnapshot();
            phase = "dataset";
            Build result = build(calendar, history, stage);
            Json.write(stage.resolve("audit.json"), Json.object("schema_version", 1,
                    "snapshots", result.snapshots(), "folds", result.folds()));
            phase = "publication";
            Map<String, String> hashes = new LinkedHashMap<>();
            for (String name : ARTIFACTS) hashes.put(name, Json.hash(stage.resolve(name)));
            var parameters = calendar.canonical();
            var manifest = Json.object("schema", "repeatlab-development-dataset", "schema_version", 1,
                    "policy_version", "event-time-v1", "feature_version", "activity-v1",
                    "status", "completed", "data_status", result.withErrors() ? "quarantined" : "ok",
                    "input", raw.provenance(), "config_sha256", policy.hash(), "calendar", parameters,
                    "calendar_sha256", Json.hashText(Json.encode(parameters)), "lookback_days", 180,
                    "horizon_days", DevelopmentCalendar.HORIZON_DAYS, "feature_allowlist", ActivityAnalytics.FEATURES,
                    "engine", Json.object("name", "DuckDB", "version", result.sql().engine()),
                    "sql_sha256", result.sql().sqlHashes(), "artifacts", hashes);
            transaction.publish(ARTIFACTS, hashes, manifest,
                    Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                            "finished_at", Instant.now().toString()));
            out.println("Completed: " + calendar.snapshots().size() + " snapshots, "
                    + calendar.validations().size() + " validation dates");
            return result.withErrors() ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", "DEVELOPMENT_DATASET_FAILED",
                    "stage", phase, "error_type", failure.getClass().getSimpleName(),
                    "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (transaction != null) transaction.failed(fatal);
            } catch (IOException diagnosticFailure) {
                err.println("DEVELOPMENT_DATASET_FAILED: cleanup or failure diagnostics incomplete");
            }
            return 1;
        }
    }

    private record Build(List<Map<String, Object>> snapshots, List<Map<String, Object>> folds,
                         ActivityAnalytics.Result sql, boolean withErrors) {}

    private static Build build(DevelopmentCalendar calendar, DevelopmentHistory history, Path stage)
            throws IOException, SQLException {
        List<Map<String, Object>> snapshots = new ArrayList<>();
        var splits = new DevelopmentSplits(calendar.validations());
        ActivityAnalytics.Result sql = null;
        boolean withErrors = false;
        try (var features = Files.newBufferedWriter(stage.resolve("features.jsonl"));
             var labels = Files.newBufferedWriter(stage.resolve("labels.jsonl"));
             var assignments = Files.newBufferedWriter(stage.resolve("split_manifest.jsonl"))) {
            for (LocalDateTime time : calendar.snapshots()) {
                var result = history.writeSnapshot(time, stage, features, labels);
                sql = result.analytics();
                int customers = result.customers().size();
                LocalDateTime end = time.plusDays(DevelopmentCalendar.HORIZON_DAYS);
                boolean complete = !calendar.until().isBefore(end);
                splits.write(assignments, time, end, complete, result.customers());
                snapshots.add(Json.object("snapshot_time", DevelopmentCalendar.format(time),
                        "label_end", DevelopmentCalendar.format(end), "customers", customers,
                        "complete_labels", complete ? customers : 0, "censored_labels", complete ? 0 : customers,
                        "positive_labels", complete ? result.positives() : null, "decimal_scale", sql.scale(),
                        "complete_windows_days", result.completeWindows(), "undated_rows", result.undatedRows(),
                        "dated_rows_without_invoice", result.missingInvoiceRows(),
                        "quarantined_history_invoices", result.quarantinedHistoryInvoices(),
                        "quarantined_target_invoices", result.quarantinedTargetInvoices()));
                withErrors |= result.undatedRows() > 0 || result.missingInvoiceRows() > 0
                        || result.quarantinedHistoryInvoices() > 0 || result.quarantinedTargetInvoices() > 0;
            }
        }
        return new Build(snapshots, splits.audit(), sql, withErrors);
    }
}
