package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;

/** Private, checksum-bound input for an evaluation worker. */
record DevelopmentInput(String manifestHash, JsonNode artifacts, String dataStatus, DevelopmentCalendar calendar) {
    static DevelopmentInput copy(Path source, Path target) throws IOException {
        Path marker = target.resolve("manifest.json");
        ArtifactFiles.copy(source.resolve("manifest.json"), marker);
        JsonNode manifest = StrictJson.read(marker);
        StrictJson.keys(manifest, "schema", "schema_version", "policy_version", "feature_version", "status",
                "data_status", "input", "config_sha256", "calendar", "calendar_sha256", "lookback_days",
                "horizon_days", "feature_allowlist", "engine", "sql_sha256", "artifacts");
        StrictJson.version(manifest);
        OrdersDataset.equalText(manifest, "schema", "repeatlab-development-dataset");
        OrdersDataset.equalText(manifest, "policy_version", "event-time-v1");
        OrdersDataset.equalText(manifest, "feature_version", "activity-v1");
        OrdersDataset.equalText(manifest, "status", "completed");
        String status = StrictJson.text(manifest.get("data_status"));
        StrictJson.require(Set.of("ok", "quarantined").contains(status), "Invalid dataset quality");
        StrictJson.integer(manifest.get("lookback_days"), 180, 180);
        StrictJson.integer(manifest.get("horizon_days"), 30, 30);
        StrictJson.require(StrictJson.parse(Json.encode(ActivityAnalytics.FEATURES)).equals(manifest.get("feature_allowlist")),
                "Unknown activity features");
        DevelopmentCalendar calendar = DevelopmentCalendar.parse(manifest.get("calendar"));
        String canonical = Json.encode(calendar.canonical());
        StrictJson.require(StrictJson.parse(canonical).equals(manifest.get("calendar"))
                && Json.hashText(canonical).equals(StrictJson.hash(manifest.get("calendar_sha256"))), "Invalid calendar checksum");
        StrictJson.hash(manifest.get("config_sha256"));
        JsonNode raw = manifest.get("input");
        StrictJson.keys(raw, "manifest_sha256", "source_sha256", "artifacts", "date_system");
        StrictJson.hash(raw.get("manifest_sha256"));
        StrictJson.hash(raw.get("source_sha256"));
        StrictJson.require(Set.of("1900", "1904").contains(StrictJson.text(raw.get("date_system"))), "Invalid date system");
        JsonNode rawFiles = raw.get("artifacts");
        StrictJson.keys(rawFiles, TransactionalOutput.ARTIFACTS.toArray(String[]::new));
        for (String name : TransactionalOutput.ARTIFACTS) StrictJson.hash(rawFiles.get(name));
        StrictJson.keys(manifest.get("engine"), "name", "version");
        OrdersDataset.equalText(manifest.get("engine"), "name", "DuckDB");
        StrictJson.require(!StrictJson.text(manifest.get("engine").get("version")).isBlank(), "Missing engine version");
        StrictJson.keys(manifest.get("sql_sha256"), "activity_features.sql");
        StrictJson.hash(manifest.get("sql_sha256").get("activity_features.sql"));
        JsonNode artifacts = manifest.get("artifacts");
        StrictJson.keys(artifacts, DevelopmentDatasetCommand.ARTIFACTS.toArray(String[]::new));
        for (String name : DevelopmentDatasetCommand.ARTIFACTS) {
            StrictJson.hash(artifacts.get(name));
            ArtifactFiles.copy(source.resolve(name), target.resolve(name));
        }
        var result = new DevelopmentInput(Json.hash(marker), artifacts, status, calendar);
        result.verify(target);
        return result;
    }

    void verify(Path directory) throws IOException {
        StrictJson.require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                && manifestHash.equals(Json.hash(directory.resolve("manifest.json"))), "Development manifest changed");
        for (String name : DevelopmentDatasetCommand.ARTIFACTS) {
            StrictJson.require(Json.hash(directory.resolve(name)).equals(artifacts.get(name).textValue()),
                    "Development artifact checksum mismatch: " + name);
        }
    }
}
