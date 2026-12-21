package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.DevelopmentCalendar.HORIZON_DAYS;
import static io.repeatlab.ingestion.DevelopmentCalendar.format;
import static io.repeatlab.ingestion.OrdersDataset.count;
import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import io.repeatlab.ingestion.PurchaseSegmentsCommand.SavedRun;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.DoubleSummaryStatistics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Bind the reports to the same workbook and the model pinned before outcomes became available. */
final class PurchaseReportInputs {
    private static final Map<String, List<String>> FILES = Map.of(
            "analytics", List.of("data_card.json", "report.html"),
            "input", DevelopmentDatasetCommand.ARTIFACTS,
            "boosting", List.of("metrics.json", "predictions.jsonl"),
            "calibration", List.of("metrics.json", "predictions.jsonl", "calibration.html"),
            "segments", List.of("segments.json", "report.html"),
            "experiments", List.of("experiments.json", "report.html"),
            "model", List.of(BoostingModel.FILE),
            "frozen", List.of("predictions.jsonl"),
            "holdout", List.of("metrics.json", "labels.jsonl", "report.html"));
    private static final List<String> JOURNAL_INPUTS = List.of("input", "boosting", "calibration", "segments");

    private record Source(Path path, String hash, String runHash, Map<String, String> files,
                          Map<String, JsonNode> documents) {
        String runId() { return Json.hashText(hash + runHash); }
        SavedRun saved() { return new SavedRun(path, hash, files); }
    }

    private final Map<String, Source> sources = new LinkedHashMap<>();

    private PurchaseReportInputs() {}

    static PurchaseReportInputs load(Map<String, Path> directories, String frozenVersion, Path stage) throws IOException {
        require(directories.keySet().equals(FILES.keySet()), "Incomplete report inputs");
        var result = new PurchaseReportInputs();
        Path snapshot = Files.createDirectory(stage.resolve("sources"));
        for (String role : directories.keySet()) {
            var source = read(role, directories.get(role), Files.createDirectory(snapshot.resolve(role)));
            result.sources.put(role, source);
        }
        equalText(result.manifest("holdout"), "frozen_version", frozenVersion);
        require(result.sources.get("frozen").hash().equals(frozenVersion), "Incorrect frozen manifest checksum");
        var panel = result.development();
        result.analytics();
        result.evaluations(panel);
        result.journal(panel);
        result.training(panel, snapshot);
        result.holdout();
        return result;
    }

    JsonNode manifest(String role) { return document(role, "manifest.json"); }
    JsonNode run(String role) { return document(role, "run.json"); }
    JsonNode document(String role, String filename) { return sources.get(role).documents().get(filename); }

    Object provenance() {
        var result = new LinkedHashMap<String, Object>();
        sources.forEach((role, source) -> result.put(role, Json.object("manifest_sha256", source.hash(),
                "run_sha256", source.runHash(), "run_id", source.runId())));
        return result;
    }

    String dataStatus() {
        return sources.keySet().stream().anyMatch(role -> quarantined(manifest(role))) ? "quarantined" : "ok";
    }

    void verify() throws IOException {
        for (Source source : sources.values()) {
            source.saved().verify();
            require(Json.hash(source.path().resolve("run.json")).equals(source.runHash()), "Run record changed");
        }
    }

    private static Source read(String role, Path path, Path stage) throws IOException {
        require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS), "Invalid report input directory");
        var docs = new LinkedHashMap<String, JsonNode>();
        for (String file : List.of("manifest.json", "run.json")) {
            ArtifactFiles.copy(path.resolve(file), stage.resolve(file));
            docs.put(file, StrictJson.read(stage.resolve(file)));
        }
        JsonNode manifest = docs.get("manifest.json");
        StrictJson.version(manifest);
        equalText(manifest, "status", "completed");
        require(Set.of("ok", "quarantined").contains(StrictJson.text(manifest.get("data_status"))), "Invalid quality");
        checkRun(role, docs.get("run.json"));
        var artifacts = manifest.get("artifacts");
        StrictJson.keys(artifacts, FILES.get(role).toArray(String[]::new));
        var hashes = new LinkedHashMap<String, String>();
        for (String name : FILES.get(role)) {
            String hash = StrictJson.hash(artifacts.get(name));
            hashes.put(name, hash);
            if (name.endsWith(".json") && !name.equals(BoostingModel.FILE)) {
                var copy = stage.resolve(name);
                ArtifactFiles.copy(path.resolve(name), copy);
                require(Json.hash(copy).equals(hash), "Report input checksum mismatch: " + role);
                docs.put(name, StrictJson.read(copy));
            } else {
                // Do not copy large or sensitive inputs into the temporary report directory.
                require(Json.hash(path.resolve(name)).equals(hash), "Report input checksum mismatch: " + role);
            }
        }
        return new Source(path, Json.hash(stage.resolve("manifest.json")), Json.hash(stage.resolve("run.json")),
                hashes, docs);
    }

    private static void checkRun(String role, JsonNode run) throws IOException {
        var keys = new ArrayList<>(List.of("schema_version", "status", "started_at", "finished_at"));
        if (!role.equals("input") && !role.equals("analytics")) {
            keys.add("java_version");
            require(!StrictJson.text(run.get("java_version")).isBlank(), "Missing runtime version");
        }
        switch (role) {
            case "boosting", "calibration" -> keys.add("resources");
            case "model" -> keys.addAll(List.of("resources", "parity"));
            case "holdout" -> keys.add("worker_peak_rss_bytes");
        }
        StrictJson.keys(run, keys.toArray(String[]::new));
        StrictJson.version(run);
        equalText(run, "status", "execution_finished");
        var start = Instant.parse(StrictJson.text(run.get("started_at")));
        require(!start.isAfter(Instant.parse(StrictJson.text(run.get("finished_at")))), "Invalid run interval");
    }

    private static boolean quarantined(JsonNode manifest) {
        return "quarantined".equals(manifest.path("data_status").textValue());
    }

    private static JsonNode json(Object value) throws IOException { return StrictJson.parse(Json.encode(value)); }

    private static void same(JsonNode left, JsonNode right, String... fields) throws IOException {
        for (String field : fields)
            require(left.has(field) && left.get(field).equals(right.get(field)), "Inconsistent " + field);
    }

    private static void hashes(JsonNode hashes, String... keys) throws IOException {
        StrictJson.keys(hashes, keys);
        for (String key : keys) StrictJson.hash(hashes.get(key));
    }

    private static void schema(JsonNode document, String schema) throws IOException {
        StrictJson.version(document);
        equalText(document, "schema", "repeatlab-" + schema);
    }

    private DevelopmentInput development() throws IOException {
        var panel = manifest("input");
        StrictJson.keys(panel, "schema", "schema_version", "policy_version", "feature_version", "status",
                "data_status", "input", "config_sha256", "calendar", "calendar_sha256", "lookback_days",
                "horizon_days", "feature_allowlist", "engine", "sql_sha256", "artifacts");
        schema(panel, "development-dataset");
        equalText(panel, "policy_version", "event-time-v1");
        equalText(panel, "feature_version", "activity-v1");
        require(json(ActivityAnalytics.FEATURES).equals(panel.get("feature_allowlist")), "Unknown feature list");
        StrictJson.integer(panel.get("lookback_days"), 180, 180);
        StrictJson.integer(panel.get("horizon_days"), HORIZON_DAYS, HORIZON_DAYS);
        StrictJson.hash(panel.get("config_sha256"));
        hashes(panel.get("sql_sha256"), "activity_features.sql");
        StrictJson.keys(panel.get("engine"), "name", "version");
        equalText(panel.get("engine"), "name", "DuckDB");
        require(!StrictJson.text(panel.get("engine").get("version")).isBlank(), "Missing engine version");
        var raw = panel.get("input");
        StrictJson.keys(raw, "manifest_sha256", "source_sha256", "artifacts", "date_system");
        StrictJson.hash(raw.get("manifest_sha256"));
        StrictJson.hash(raw.get("source_sha256"));
        hashes(raw.get("artifacts"), TransactionalOutput.ARTIFACTS.toArray(String[]::new));
        require(Set.of("1900", "1904").contains(StrictJson.text(raw.get("date_system"))), "Invalid date system");
        var calendar = DevelopmentCalendar.parse(panel.get("calendar"));
        String canonical = Json.encode(calendar.canonical());
        require(StrictJson.parse(canonical).equals(panel.get("calendar")), "Noncanonical calendar");
        equalText(panel, "calendar_sha256", Json.hashText(canonical));
        require(!calendar.snapshots().getLast().plusDays(HORIZON_DAYS).isAfter(calendar.until()),
                "Incomplete training outcomes");
        return new DevelopmentInput(sources.get("input").hash(), panel.get("artifacts"),
                panel.get("data_status").textValue(), calendar);
    }

    private void analytics() throws IOException {
        var analytics = manifest("analytics");
        StrictJson.keys(analytics, "schema", "schema_version", "report_version", "status", "data_status", "input",
                "source_kind", "retrieved_on", "config_sha256", "observed_from", "observed_until", "engine",
                "decimal_scale", "counts", "sql_sha256", "artifacts");
        schema(analytics, "analytics-report");
        equalText(analytics, "report_version", "report-v1");
        same(manifest("input"), analytics, "input", "config_sha256", "engine");
        same(manifest("input").get("calendar"), analytics, "observed_from", "observed_until");
        hashes(analytics.get("sql_sha256"), "monthly_activity.sql", "missing_customer.sql", "repeat_rates.sql",
                "cohort_activity.sql", "sales_concentration.sql");
        require(Set.of("synthetic", "uci-online-retail-ii").contains(StrictJson.text(analytics.get("source_kind"))),
                "Unknown data source");
        var retrieved = LocalDate.parse(StrictJson.text(analytics.get("retrieved_on")));
        require(retrieved.getYear() > 0 && retrieved.getYear() <= 9999, "Invalid retrieval date");
        var card = document("analytics", "data_card.json");
        StrictJson.keys(card, "schema", "schema_version", "report_version", "source_kind", "source", "source_sha256",
                "retrieved_on", "workbook", "observed_from", "observed_until", "counts", "cleaning_policy",
                "service_code_count", "config_sha256", "scope", "row_policy", "duplicate_measure", "sale_policy",
                "time_policy", "money_policy", "customer_policy", "observation_limits");
        schema(card, "report-data-card");
        same(analytics.get("input"), card.get("workbook"), "date_system");
        if (card.get("source_kind").asText().equals("synthetic")) {
            StrictJson.keys(card.get("source"), "title", "attribution");
            equalText(card.get("source"), "title", "Synthetic workbook");
        } else {
            StrictJson.keys(card.get("source"), "title", "author", "publisher", "doi", "url", "license",
                    "currency", "attribution");
            equalText(card.get("source"), "doi", "10.24432/C5CG6D");
        }
        equalText(card, "cleaning_policy", CleaningPolicy.VERSION);
        same(analytics.get("input"), card, "source_sha256");
        same(analytics, card, "report_version", "source_kind", "retrieved_on", "observed_from", "observed_until",
                "config_sha256", "counts");
        var counts = card.get("counts");
        require(quarantined(analytics) == (count(counts, "quarantined_rows") > 0 || count(counts, "undated_rows") > 0),
                "Inconsistent analytics status");
    }

    private void evaluations(DevelopmentInput panel) throws IOException {
        var calendar = panel.calendar();
        var calibration = HoldoutCalendar.time(manifest("calibration").get("calibration_time"));
        var reference = HoldoutCalendar.time(manifest("segments").get("reference_time"));
        require(calendar.validations().size() == 3, "Selection requires three validation dates");
        var first = calendar.validations().getFirst();
        require(calendar.snapshots().contains(calibration) && !calibration.plusDays(HORIZON_DAYS).isAfter(first)
                && calendar.snapshots().contains(reference) && reference.isBefore(first), "Invalid evaluation dates");
        for (String role : List.of("boosting", "calibration")) {
            boolean fixed = role.equals("calibration");
            var command = fixed ? PurchaseEvaluationCommand.CALIBRATION : PurchaseEvaluationCommand.BOOSTING;
            var expected = command.manifest(panel, sources.get(role).files(), fixed ? calibration : null);
            require(json(expected).equals(manifest(role)), "Incompatible evaluation manifest");
            var metrics = document(role, "metrics.json");
            command.verifyMetrics(metrics, panel);
            require(json(BoostingModel.parameters()).equals(metrics.get("model_config").get("B3")),
                    "Mismatched boosting parameters");
            equalText(metrics.get("comparison"), "decision", fixed ? "keep_B3" : "B3_candidate");
            if (fixed) {
                equalText(metrics.get("calibration"), "snapshot_time", format(calibration));
                equalText(metrics.get("calibration"), "label_end", format(calibration.plusDays(HORIZON_DAYS)));
            }
        }
        var expected = PurchaseSegmentsCommand.manifest(panel, sources.get("boosting").saved(),
                sources.get("calibration").saved(), format(reference), sources.get("segments").files());
        require(json(expected).equals(manifest("segments")), "Incompatible segment manifest");
        var segments = document("segments", "segments.json");
        StrictJson.keys(segments, "schema", "schema_version", "reference_time", "reference_rows", "large_threshold",
                "minimum_rows", "minimum_class", "folds", "macro");
        schema(segments, "segment-metrics");
        equalText(segments, "reference_time", format(reference));
        StrictJson.integer(segments.get("minimum_rows"), 100, 100);
        StrictJson.integer(segments.get("minimum_class"), 10, 10);
        var folds = segments.get("folds");
        require(folds.isArray() && folds.size() == calendar.validations().size(), "Missing segment dates");
        var audit = document("input", "audit.json");
        StrictJson.keys(audit, "schema_version", "snapshots", "folds");
        StrictJson.version(audit);
        require(audit.get("folds").isArray() && audit.get("folds").size() == folds.size(), "Missing split dates");
        for (int i = 0; i < folds.size(); i++) {
            var fold = folds.get(i);
            equalText(fold, "fold_id", format(calendar.validations().get(i)));
            var split = audit.get("folds").get(i);
            StrictJson.keys(split, "fold_id", "train_rows", "validation_rows", "immature_train_rows");
            same(fold, split, "fold_id", "validation_rows");
            same(split, document("boosting", "metrics.json").get("folds").get(i), "train_rows");
            var fixed = document("calibration", "metrics.json");
            same(fixed.get("calibration"), fixed.get("folds").get(i), "train_rows");
            for (String role : List.of("boosting", "calibration"))
                same(fold, document(role, "metrics.json").get("folds").get(i), "validation_rows", "validation_positives");
        }
    }

    private void journal(DevelopmentInput panel) throws IOException {
        var marker = manifest("experiments");
        StrictJson.keys(marker, "schema", "schema_version", "policy_version", "generator_commit", "status",
                "data_status", "artifacts", "input", "boosting", "calibration", "segments");
        schema(marker, "purchase-experiments");
        equalText(marker, "policy_version", "purchase-experiments-v1");
        equalText(marker, "data_status", panel.dataStatus());
        require(StrictJson.text(marker.get("generator_commit")).matches("[0-9a-f]{40}"), "Invalid journal revision");
        var log = document("experiments", "experiments.json");
        StrictJson.keys(log, "schema", "schema_version", "task_version", "generator_commit", "data_hash",
                "data_status", "feature_version", "feature_allowlist", "horizon_days", "sources", "experiments", "selection");
        schema(log, "purchase-experiments-log");
        equalText(log, "task_version", "purchase-experiments-v1");
        same(marker, log, "generator_commit", "data_status");
        same(manifest("input"), log, "feature_version", "feature_allowlist", "horizon_days");
        equalText(log, "data_hash", panel.manifestHash());
        StrictJson.keys(log.get("sources"), JOURNAL_INPUTS.toArray(String[]::new));
        for (String role : JOURNAL_INPUTS) {
            var source = sources.get(role);
            StrictJson.keys(marker.get(role), "manifest_sha256", "run_sha256");
            equalText(marker.get(role), "manifest_sha256", source.hash());
            equalText(marker.get(role), "run_sha256", source.runHash());
            var record = log.get("sources").get(role);
            StrictJson.keys(record, "manifest_sha256", "run_sha256", "run_id", "git_commit", "started_at",
                    "finished_at", "resources");
            same(marker.get(role), record, "manifest_sha256", "run_sha256");
            same(run(role), record, "started_at", "finished_at");
            equalText(record, "run_id", source.runId());
            require(record.get("git_commit").isNull() && (run(role).has("resources")
                    ? record.get("resources").equals(run(role).get("resources")) : record.get("resources").isNull()),
                    "Inconsistent journal source");
        }
        var decision = log.get("selection");
        StrictJson.keys(decision, "model", "reason", "parameters");
        equalText(decision, "model", "B3");
        equalText(decision, "reason", "keep_B3");
        require(json(BoostingModel.parameters()).equals(decision.get("parameters")), "Unsupported journal parameters");
        var entries = log.get("experiments");
        require(entries.isArray() && entries.size() == 3, "Incomplete experiment log");
        for (int i = 0; i < 2; i++) {
            String role = i == 0 ? "boosting" : "calibration";
            var entry = entries.get(i);
            equalText(entry, "id", i == 0 ? "ranking" : "calibration");
            equalText(entry, "source", role);
            equalText(entry, "decision", i == 0 ? "keep" : "reject");
            require(document(role, "metrics.json").equals(entry.get("result")), "Journal metrics changed");
        }
        checkDiagnostics(entries.get(2), document("segments", "segments.json"));
    }

    private static void checkDiagnostics(JsonNode entry, JsonNode segments) throws IOException {
        equalText(entry, "id", "segments");
        equalText(entry, "source", "segments");
        var result = entry.get("result");
        StrictJson.keys(result, "reference_time", "large_threshold", "groups");
        same(segments, result, "reference_time", "large_threshold");
        var groups = result.get("groups");
        require(groups.isArray(), "Missing segment diagnostics");
        int index = 0;
        boolean available = false;
        for (var fold : segments.get("folds")) {
            for (var group : fold.path("groups")) {
                if (count(group, "rows") == 0) continue;
                require(index < groups.size(), "Missing group in journal");
                var record = groups.get(index++);
                same(fold, record, "fold_id");
                same(group, record, "dimension", "segment", "rows", "positives", "reason");
                available |= group.get("reason").isNull();
                var ap = Json.object();
                var mean = Json.object();
                group.path("boosting").properties().forEach(model -> ap.put(model.getKey(),
                        model.getValue().path("metrics").path("average_precision").path("value")));
                group.path("calibration").properties().forEach(model -> mean.put(model.getKey(),
                        model.getValue().path("mean_probability")));
                require(json(ap).equals(record.get("average_precision")) && json(mean).equals(record.get("mean_probability")),
                        "Inconsistent segment diagnostics");
            }
        }
        require(index == groups.size(), "Unexpected group in journal");
        equalText(entry, "decision", available ? "keep" : "insufficient_data");
    }

    private static boolean hasErrors(JsonNode snapshot) throws IOException {
        boolean errors = false;
        for (String key : List.of("undated_rows", "dated_rows_without_invoice",
                "quarantined_history_invoices", "quarantined_target_invoices"))
            errors |= count(snapshot, key) > 0;
        return errors;
    }

    private void training(DevelopmentInput panel, Path stage) throws IOException {
        // Only the pinned model bytes bind the journal and panel hashes to the forecasts.
        var marker = manifest("model");
        var version = StrictJson.hash(manifest("frozen").get("model_version"));
        var model = BoostingModel.load(sources.get("model").path(), stage, version);
        require(json(model.manifest(version)).equals(marker), "Inconsistent model manifest");
        equalText(marker, "input_manifest_sha256", panel.manifestHash());
        equalText(marker, "experiments_manifest_sha256", sources.get("experiments").hash());
        same(manifest("input"), marker, "data_status", "config_sha256", "sql_sha256",
                "feature_version", "feature_allowlist", "horizon_days");
        var calendar = panel.calendar();
        equalText(marker, "training_cutoff", format(calendar.until()));
        var snapshots = document("input", "audit.json").get("snapshots");
        require(snapshots.isArray() && snapshots.size() == calendar.snapshots().size()
                && snapshots.size() == count(marker, "training_snapshots"), "Invalid training snapshots");
        var segments = document("segments", "segments.json");
        var reference = HoldoutCalendar.time(segments.get("reference_time"));
        var calibration = document("calibration", "metrics.json").get("calibration");
        long rows = 0, positives = 0;
        boolean errors = false;
        int validation = 0;
        for (int i = 0; i < snapshots.size(); i++) {
            var time = calendar.snapshots().get(i);
            var snapshot = snapshots.get(i);
            StrictJson.keys(snapshot, "snapshot_time", "label_end", "customers", "complete_labels", "censored_labels",
                    "positive_labels", "decimal_scale", "complete_windows_days", "undated_rows",
                    "dated_rows_without_invoice", "quarantined_history_invoices", "quarantined_target_invoices");
            var windows = ActivityHistory.completeWindows(calendar.from(), time);
            require(json(windows).equals(snapshot.get("complete_windows_days")),
                    "Inconsistent history coverage");
            equalText(snapshot, "snapshot_time", format(time));
            equalText(snapshot, "label_end", format(time.plusDays(HORIZON_DAYS)));
            long n = count(snapshot, "customers");
            if (time.equals(reference))
                require(count(segments, "reference_rows") == (windows.contains(180) ? n : 0), "Invalid reference size");
            StrictJson.integer(snapshot.get("complete_labels"), n, n);
            StrictJson.integer(snapshot.get("censored_labels"), 0, 0);
            long hits = StrictJson.integer(snapshot.get("positive_labels"), 0, n);
            if (snapshot.get("snapshot_time").equals(calibration.get("snapshot_time"))) {
                StrictJson.integer(calibration.get("rows"), n, n);
                StrictJson.integer(calibration.get("positives"), hits, hits);
            }
            rows = Math.addExact(rows, n);
            positives = Math.addExact(positives, hits);
            errors |= hasErrors(snapshot);
            if (validation < calendar.validations().size() && time.equals(calendar.validations().get(validation))) {
                var fold = segments.get("folds").get(validation++);
                StrictJson.integer(fold.get("validation_rows"), n, n);
                StrictJson.integer(fold.get("validation_positives"), hits, hits);
            }
        }
        require(rows == count(marker, "training_rows") && positives == count(marker, "training_positives")
                && errors == quarantined(marker), "Invalid training counts or quality");
        var parity = run("model").get("parity");
        StrictJson.keys(parity, "rows", "max_absolute_error", "tolerance");
        StrictJson.integer(parity.get("rows"), rows, rows);
        var error = parity.get("max_absolute_error");
        var tolerance = parity.get("tolerance");
        require(tolerance.isNumber() && tolerance.doubleValue() == PredictionParity.TOLERANCE
                && error.isNumber() && error.doubleValue() >= 0 && error.doubleValue() <= PredictionParity.TOLERANCE,
                "Invalid scoring parity");
    }

    private void holdout() throws IOException {
        var frozen = manifest("frozen");
        StrictJson.keys(frozen, "schema", "schema_version", "policy_version", "status", "data_status", "input",
                "config_sha256", "model_version", "horizon_days", "observed_from", "snapshot_times", "snapshots",
                "artifacts", "training_rows", "training_positives", "training_cutoff", "freeze_time", "feature_version",
                "feature_allowlist", "sql_sha256");
        schema(frozen, "purchase-freeze");
        equalText(frozen, "policy_version", "purchase-freeze-v1");
        same(manifest("input"), frozen, "input");
        same(manifest("input").get("calendar"), frozen, "observed_from");
        same(manifest("model"), frozen, "model_version", "config_sha256", "horizon_days", "training_rows",
                "training_positives", "training_cutoff", "freeze_time", "feature_version", "feature_allowlist", "sql_sha256");
        var holdout = manifest("holdout");
        StrictJson.keys(holdout, "schema", "schema_version", "policy_version", "status", "data_status", "input",
                "model_version", "config_sha256", "horizon_days", "freeze_time", "training_cutoff", "observed_from",
                "snapshot_times", "frozen_version", "predictions_sha256", "observed_until", "outcomes",
                "sklearn_version", "artifacts");
        schema(holdout, "purchase-holdout");
        equalText(holdout, "policy_version", "purchase-holdout-v1");
        equalText(holdout, "predictions_sha256", sources.get("frozen").files().get("predictions.jsonl"));
        same(frozen, holdout, "model_version", "input", "config_sha256", "horizon_days", "freeze_time",
                "training_cutoff", "observed_from", "snapshot_times");
        same(manifest("model"), holdout, "sklearn_version");
        var calendar = HoldoutCalendar.parse(frozen, HoldoutCalendar.time(frozen.get("freeze_time")));
        calendar.requireComplete(HoldoutCalendar.time(holdout.get("observed_until")));
        var metrics = document("holdout", "metrics.json");
        StrictJson.keys(metrics, "schema", "schema_version", "sklearn_version", "model_version", "folds", "macro",
                "paired_ap", "comparison", "probability_gains");
        schema(metrics, "holdout-metrics");
        same(holdout, metrics, "model_version", "sklearn_version");
        var snapshots = frozen.get("snapshots");
        var outcomes = holdout.get("outcomes");
        var folds = metrics.get("folds");
        for (var array : List.of(snapshots, outcomes, folds))
            require(array.isArray() && array.size() == calendar.times().size(), "Missing final dates");
        boolean warnings = false, errors = false;
        for (int i = 0; i < snapshots.size(); i++) {
            var time = calendar.times().get(i);
            var snapshot = snapshots.get(i);
            var outcome = outcomes.get(i);
            var fold = folds.get(i);
            StrictJson.keys(snapshot, "snapshot_time", "customers", "data_version", "history_coverage", "warnings");
            StrictJson.hash(snapshot.get("data_version"));
            equalText(snapshot, "snapshot_time", format(time));
            StrictJson.keys(outcome, "snapshot_time", "label_end", "customers", "undated_rows",
                    "dated_rows_without_invoice", "quarantined_history_invoices", "quarantined_target_invoices");
            same(snapshot, outcome, "snapshot_time", "customers");
            equalText(outcome, "label_end", format(time.plusDays(HORIZON_DAYS)));
            equalText(fold, "fold_id", format(time));
            long n = count(snapshot, "customers");
            StrictJson.integer(fold.get("validation_rows"), n, n);
            StrictJson.integer(fold.get("validation_positives"), 0, n);
            for (String field : List.of("rows", "positives")) {
                long expected = count(frozen, "training_" + field);
                StrictJson.integer(fold.get("train_" + field), expected, expected);
            }
            StrictJson.keys(fold.get("models"), "B0", "B1", "B3");
            for (var model : fold.get("models")) StrictJson.integer(model.get("prediction_rows"), n, n);
            var coverage = ActivityHistory.completeWindows(calendar.from(), time);
            require(json(coverage).equals(snapshot.get("history_coverage")), "Invalid forecast coverage");
            var expected = new ArrayList<String>();
            if (!coverage.contains(180)) expected.add("incomplete_history");
            var flags = snapshot.get("warnings");
            require(flags.isArray(), "Invalid forecast warnings");
            if (flags.valueStream().anyMatch(flag -> "quarantined_history".equals(flag.textValue())))
                expected.add("quarantined_history");
            if (quarantined(manifest("model"))) expected.add("quarantined_training");
            require(json(expected).equals(flags), "Inconsistent forecast warnings");
            warnings |= expected.contains("quarantined_training") || expected.contains("quarantined_history");
            errors |= hasErrors(outcome);
        }
        require(quarantined(frozen) == warnings && quarantined(holdout) == (warnings || errors),
                "Inconsistent final data status");
        verifyPairs(frozen, outcomes, folds);
    }

    // Both producers emit dates in calendar order, then customers in Unicode code point order.
    // Keep only the current pair and ten bin counters. No individual row is copied into the report.
    private void verifyPairs(JsonNode frozen, JsonNode outcomes, JsonNode folds) throws IOException {
        var forecastFile = sources.get("frozen").path().resolve("predictions.jsonl");
        var labelFile = sources.get("holdout").path().resolve("labels.jsonl");
        double baseline = (double) count(frozen, "training_positives") / count(frozen, "training_rows");
        try (var forecasts = ArtifactFiles.reader(forecastFile); var labels = ArtifactFiles.reader(labelFile)) {
            for (int i = 0; i < folds.size(); i++) {
                var outcome = outcomes.get(i);
                var snapshot = frozen.path("snapshots").get(i);
                String date = StrictJson.text(outcome.get("snapshot_time"));
                String end = StrictJson.text(outcome.get("label_end"));
                String previous = null;
                long rows = count(outcome, "customers");
                long hits = 0;
                long[] binHits = new long[10];
                var bins = new DoubleSummaryStatistics[10];
                Arrays.setAll(bins, index -> new DoubleSummaryStatistics());
                for (long j = 0; j < rows; j++) {
                    String scoreLine = forecasts.readLine(), labelLine = labels.readLine();
                    require(scoreLine != null && labelLine != null, "Missing forecast or outcome");
                    var score = StrictJson.parse(scoreLine);
                    var label = StrictJson.parse(labelLine);
                    String buyer = OrdersDataset.identifier(score.get("customer_id"));
                    require(previous == null || OrdersDataset.CODEPOINT.compare(previous, buyer) < 0,
                            "Incorrect forecast key order");
                    previous = buyer;
                    StrictJson.keys(label, "snapshot_time", "customer_id", "label_end", "history_order_count",
                            "status", "label");
                    equalText(score, "snapshot_time", date);
                    equalText(label, "snapshot_time", date);
                    equalText(label, "customer_id", buyer);
                    equalText(label, "label_end", end);
                    equalText(label, "status", "complete");
                    StrictJson.integer(label.get("history_order_count"), 1, Long.MAX_VALUE);
                    long y = StrictJson.integer(label.get("label"), 0, 1);
                    hits += y;
                    same(frozen, score, "model_version", "horizon_days");
                    same(snapshot, score, "data_version", "history_coverage", "warnings");
                    require(PurchaseReportMetrics.number(score.get("b0_probability"), 0, 1) == baseline,
                            "Inconsistent baseline probability");
                    double probability = PurchaseReportMetrics.number(score.get("p_purchase"), 0, 1);
                    int bin = 0;
                    while (bin < 9 && probability >= (bin + 1) / 10.0) bin++;
                    bins[bin].accept(probability);
                    binHits[bin] += y;
                }
                var fold = folds.get(i);
                require(hits == count(fold, "validation_positives"), "Inconsistent outcome count");
                var saved = fold.at("/models/B3/reliability_bins");
                for (int k = 0; k < bins.length; k++) {
                    var cell = saved.path(k);
                    require(count(cell, "rows") == bins[k].getCount() && count(cell, "positives") == binHits[k],
                            "Inconsistent forecast bin counts");
                    if (bins[k].getCount() > 0) require(Math.abs(PurchaseReportMetrics.number(
                            cell.get("mean_prediction"), 0, 1) - bins[k].getAverage()) < 1e-12,
                            "Inconsistent forecast bin average");
                }
            }
            require(forecasts.readLine() == null && labels.readLine() == null, "Unexpected forecast or outcome");
        }
    }
}
