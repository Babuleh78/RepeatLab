package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A trusted external digest binds all dates, the raw source, the model and the prediction bytes. */
record FrozenBatch(JsonNode manifest, HoldoutCalendar calendar, Path directory, String pin, String predictionsHash) {
    private static final String SCHEMA = "repeatlab-purchase-freeze";
    private static final String PREDICTIONS = "predictions.jsonl";

    static String publish(TransactionalOutput tx, Path input, CleaningPolicy policy, Path dates, Path source,
                          String version, Instant started) throws IOException, SQLException {
        Path stage = tx.staging();
        var model = BoostingModel.load(source, stage, version);
        var calendar = HoldoutCalendar.read(StrictJson.read(dates.toRealPath()), model.freezeTime());
        equalText(model.metadata(), "config_sha256", policy.hash());
        var raw = new RawDataset(input, stage);
        var result = FrozenPredictions.write(raw, policy, calendar.from(), calendar.times(), model, stage);
        raw.releaseSnapshot();
        var hashes = Map.of(PREDICTIONS, Json.hash(stage.resolve(PREDICTIONS)));
        var manifest = Json.object("schema", SCHEMA, "schema_version", 1, "policy_version", "purchase-freeze-v1",
                "status", "completed", "data_status", result.dataStatus(), "input", raw.provenance(),
                "config_sha256", policy.hash(), "model_version", version, "horizon_days", DevelopmentCalendar.HORIZON_DAYS,
                "observed_from", DevelopmentCalendar.format(calendar.from()), "snapshot_times", calendar.stamps(),
                "snapshots", result.snapshots(), "artifacts", hashes);
        for (String key : List.of("training_rows", "training_positives", "training_cutoff", "freeze_time",
                "feature_version", "feature_allowlist", "sql_sha256")) manifest.put(key, model.metadata().get(key));
        tx.publish(List.of(PREDICTIONS), hashes, manifest, HoldoutCommand.runInfo(started));
        return result.dataStatus();
    }

    static FrozenBatch copy(Path source, Path directory, String pin, CleaningPolicy policy, LocalDateTime until)
            throws IOException {
        var marker = directory.resolve("manifest.json");
        ArtifactFiles.copy(source.resolve("manifest.json"), marker);
        require(pin.equals(Json.hash(marker)), "Frozen manifest does not match the pinned SHA-256");
        JsonNode node = StrictJson.read(marker);
        StrictJson.keys(node, "schema", "schema_version", "policy_version", "status", "data_status", "input",
                "config_sha256", "model_version", "horizon_days", "observed_from", "snapshot_times", "snapshots",
                "artifacts", "training_rows", "training_positives", "training_cutoff", "freeze_time", "feature_version",
                "feature_allowlist", "sql_sha256");
        StrictJson.version(node);
        equalText(node, "schema", SCHEMA);
        equalText(node, "policy_version", "purchase-freeze-v1");
        equalText(node, "status", "completed");
        equalText(node, "config_sha256", policy.hash());
        equalText(node, "feature_version", "activity-v1");
        require(StrictJson.parse(Json.encode(ActivityAnalytics.FEATURES)).equals(node.get("feature_allowlist")),
                "Invalid frozen feature schema");
        StrictJson.keys(node.get("sql_sha256"), "activity_features.sql");
        StrictJson.hash(node.get("sql_sha256").get("activity_features.sql"));
        StrictJson.hash(node.get("model_version"));
        StrictJson.integer(node.get("horizon_days"), 30, 30);
        long rows = StrictJson.integer(node.get("training_rows"), 2, Long.MAX_VALUE);
        StrictJson.integer(node.get("training_positives"), 1, rows - 1);
        var freeze = HoldoutCalendar.time(node.get("freeze_time"));
        require(!freeze.isBefore(HoldoutCalendar.time(node.get("training_cutoff"))), "Invalid training cutoff");
        var calendar = HoldoutCalendar.parse(node, freeze);
        calendar.requireComplete(until);
        validateDates(node, calendar);
        var artifacts = node.get("artifacts");
        StrictJson.keys(artifacts, PREDICTIONS);
        String hash = PurchaseEvaluationCommand.copyVerified(source, directory, artifacts, PREDICTIONS);
        return new FrozenBatch(node, calendar, directory, pin, hash);
    }

    private static void validateDates(JsonNode node, HoldoutCalendar calendar) throws IOException {
        JsonNode snapshots = node.get("snapshots");
        require(snapshots.isArray() && snapshots.size() == calendar.times().size(), "Missing frozen predictions");
        boolean quarantine = false;
        boolean training = false;
        for (int i = 0; i < snapshots.size(); i++) {
            var snap = snapshots.get(i);
            StrictJson.keys(snap, "snapshot_time", "customers", "data_version", "history_coverage", "warnings");
            var time = calendar.times().get(i);
            equalText(snap, "snapshot_time", DevelopmentCalendar.format(time));
            OrdersDataset.count(snap, "customers");
            StrictJson.hash(snap.get("data_version"));
            var windows = ActivityHistory.completeWindows(calendar.from(), time);
            require(StrictJson.parse(Json.encode(windows)).equals(snap.get("history_coverage")),
                    "Invalid frozen window coverage");
            var warnings = new ArrayList<String>();
            require(snap.get("warnings").isArray(), "Invalid frozen warnings");
            for (var field : snap.get("warnings")) {
                String warning = StrictJson.text(field);
                require(Set.of("incomplete_history", "quarantined_training", "quarantined_history").contains(warning)
                        && !warnings.contains(warning), "Invalid frozen warning");
                warnings.add(warning);
            }
            require(warnings.contains("incomplete_history") == !windows.contains(180), "Invalid frozen history warning");
            if (i == 0) training = warnings.contains("quarantined_training");
            require(training == warnings.contains("quarantined_training"), "Inconsistent training status");
            quarantine |= training || warnings.contains("quarantined_history");
        }
        equalText(node, "data_status", quarantine ? "quarantined" : "ok");
    }

    void verifyRaw(RawDataset raw) throws IOException {
        require(StrictJson.parse(Json.encode(raw.provenance())).equals(manifest.get("input")),
                "Frozen predictions belong to a different raw dataset");
    }

    void verify() throws IOException {
        require(pin.equals(Json.hash(directory.resolve("manifest.json")))
                && predictionsHash.equals(Json.hash(directory.resolve(PREDICTIONS))), "Frozen input changed");
    }
}
