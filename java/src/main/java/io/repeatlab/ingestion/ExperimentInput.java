package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

/** Only the completed, matching development journal can authorize the B3 refit. */
record ExperimentInput(Path directory, String manifestHash, JsonNode artifacts) {
    private static final String LOG = "experiments.json";
    private static final String REPORT = "report.html";

    static ExperimentInput copy(Path source, Path target, DevelopmentInput panel) throws IOException {
        Path marker = target.resolve("manifest.json");
        ArtifactFiles.copy(source.resolve("manifest.json"), marker);
        JsonNode manifest = StrictJson.read(marker);
        StrictJson.keys(manifest, "schema", "schema_version", "policy_version", "generator_commit", "status",
                "data_status", "artifacts", "input", "boosting", "calibration", "segments");
        StrictJson.version(manifest);
        equalText(manifest, "schema", "repeatlab-purchase-experiments");
        equalText(manifest, "policy_version", "purchase-experiments-v1");
        equalText(manifest, "status", "completed");
        equalText(manifest, "data_status", panel.dataStatus());
        String revision = StrictJson.text(manifest.get("generator_commit"));
        require(revision.matches("[0-9a-f]{40}"), "Invalid journal revision");
        JsonNode artifacts = manifest.get("artifacts");
        StrictJson.keys(artifacts, LOG, REPORT);
        for (String file : List.of(LOG, REPORT)) PurchaseEvaluationCommand.copyVerified(source, target, artifacts, file);
        JsonNode log = StrictJson.read(target.resolve(LOG));
        StrictJson.keys(log, "schema", "schema_version", "task_version", "generator_commit", "data_hash",
                "data_status", "feature_version", "feature_allowlist", "horizon_days", "sources", "experiments", "selection");
        StrictJson.version(log);
        equalText(log, "schema", "repeatlab-purchase-experiments-log");
        equalText(log, "task_version", "purchase-experiments-v1");
        equalText(log, "generator_commit", revision);
        equalText(log, "data_status", panel.dataStatus());
        equalText(log, "data_hash", panel.manifestHash());
        StrictJson.keys(log.get("sources"), "input", "boosting", "calibration", "segments");
        for (String key : List.of("input", "boosting", "calibration", "segments")) {
            JsonNode pair = manifest.get(key);
            StrictJson.keys(pair, "manifest_sha256", "run_sha256");
            String hash = StrictJson.hash(pair.get("manifest_sha256"));
            String runHash = StrictJson.hash(pair.get("run_sha256"));
            var record = log.get("sources").get(key);
            equalText(record, "manifest_sha256", hash);
            equalText(record, "run_sha256", runHash);
            equalText(record, "run_id", Json.hashText(hash + runHash));
            if (key.equals("input")) require(hash.equals(panel.manifestHash()), "Journal uses another dataset");
        }
        var decision = log.get("selection");
        StrictJson.keys(decision, "model", "reason", "parameters");
        require("B3".equals(StrictJson.nullableText(decision.get("model")))
                        && "keep_B3".equals(StrictJson.text(decision.get("reason"))),
                "Training requires a journal that selected B3 without calibration");
        require(StrictJson.parse(Json.encode(BoostingModel.parameters())).equals(decision.get("parameters")),
                "Unsupported journal parameters");
        return new ExperimentInput(target, Json.hash(marker), artifacts);
    }

    void verify() throws IOException {
        require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                && Json.hash(directory.resolve("manifest.json")).equals(manifestHash), "Journal manifest changed");
        for (String file : List.of(LOG, REPORT))
            require(Json.hash(directory.resolve(file)).equals(artifacts.get(file).textValue()), "Journal artifact changed");
    }
}
