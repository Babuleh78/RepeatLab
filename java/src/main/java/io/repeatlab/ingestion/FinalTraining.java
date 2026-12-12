package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Prepare a frozen B3 export and publish it only after a full cross-runtime check. */
final class FinalTraining {
    private FinalTraining() {}

    static String run(TransactionalOutput tx, Path dataset, Path experiments, String python,
                      LocalDateTime freeze, String commit, Instant started) throws IOException, InterruptedException {
        Path stage = tx.staging();
        Path input = Files.createDirectory(stage.resolve("input"));
        var panel = DevelopmentInput.copy(dataset, input);
        var calendar = panel.calendar();
        require(!freeze.isBefore(calendar.until()), "Freeze time precedes the training cutoff");
        require(!calendar.snapshots().getLast().plusDays(DevelopmentCalendar.HORIZON_DAYS).isAfter(calendar.until()),
                "All training snapshots must have complete outcomes");
        var journal = ExperimentInput.copy(experiments, Files.createDirectory(stage.resolve("experiments")), panel);
        Path worker = Files.createDirectory(stage.resolve("worker"));
        String frozen = DevelopmentCalendar.format(freeze);
        int code = WorkerProcess.run(List.of(python, "-I", "-m", "repeatlab.training",
                "--input", input.toString(), "--experiments", journal.directory().toString(),
                "--freeze-time", frozen, "--git-commit", commit, "--output", worker.toString()), stage);
        require(code == 0, "Training data, journal evidence or B3 fitting failed validation");
        panel.verify(input);
        journal.verify();

        JsonNode receipt = PurchaseEvaluationCommand.readReceipt(worker);
        StrictJson.keys(receipt, "protocol_version", "input_manifest_sha256", "experiments_manifest_sha256",
                "artifacts", "fit_seconds", "worker_peak_rss_bytes");
        StrictJson.integer(receipt.get("protocol_version"), 1, 1);
        equalText(receipt, "input_manifest_sha256", panel.manifestHash());
        equalText(receipt, "experiments_manifest_sha256", journal.manifestHash());
        JsonNode seconds = receipt.get("fit_seconds");
        require(seconds.isNumber() && Double.isFinite(seconds.doubleValue()) && seconds.doubleValue() >= 0,
                "Invalid training time");
        long memory = StrictJson.integer(receipt.get("worker_peak_rss_bytes"), 1, Long.MAX_VALUE);
        var artifacts = receipt.get("artifacts");
        StrictJson.keys(artifacts, BoostingModel.FILE, "parity.jsonl");
        String version = PurchaseEvaluationCommand.copyVerified(worker, stage, artifacts, BoostingModel.FILE);
        var model = BoostingModel.read(stage.resolve(BoostingModel.FILE));
        var metadata = model.metadata();
        equalText(metadata, "input_manifest_sha256", panel.manifestHash());
        equalText(metadata, "experiments_manifest_sha256", journal.manifestHash());
        equalText(metadata, "training_cutoff", DevelopmentCalendar.format(calendar.until()));
        equalText(metadata, "freeze_time", frozen);
        equalText(metadata, "generator_commit", commit);
        equalText(metadata, "data_status", panel.dataStatus());
        var source = StrictJson.read(input.resolve("manifest.json"));
        equalText(source, "config_sha256", model.configHash());
        equalText(source.get("sql_sha256"), "activity_features.sql", model.sqlHash());
        Path reference = worker.resolve("parity.jsonl");
        require(StrictJson.hash(artifacts.get("parity.jsonl")).equals(Json.hash(reference)),
                "Reference checksum mismatch");
        var parity = PredictionParity.verify(input, reference, calendar, model);
        var run = Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                "finished_at", Instant.now().toString(), "java_version", System.getProperty("java.version"),
                "resources", Json.object("fit_seconds", seconds, "worker_peak_rss_bytes", memory),
                "parity", Json.object("rows", parity.rows(), "max_absolute_error", parity.maximumError(),
                        "tolerance", PredictionParity.TOLERANCE));
        tx.publish(List.of(BoostingModel.FILE), Map.of(BoostingModel.FILE, version), model.manifest(version), run);
        return panel.dataStatus();
    }
}
