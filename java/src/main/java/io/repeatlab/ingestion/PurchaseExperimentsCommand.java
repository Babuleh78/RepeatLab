package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import io.repeatlab.ingestion.PurchaseSegmentsCommand.SavedRun;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Combine development results without attributing the generator's commit to earlier runs. */
final class PurchaseExperimentsCommand {
    private static final String POLICY = "purchase-experiments-v1";
    private static final String LOG = "experiments.json";
    private static final Set<String> OPTIONS = Set.of(
            "--input", "--boosting", "--calibration", "--segments", "--python", "--git-commit", "--output");

    private PurchaseExperimentsCommand() {}

    private record Arguments(Path input, Path boosting, Path calibration, Path segments, Path python,
                             String commit, Path output) {
        static Arguments parse(String[] args) {
            if (args.length != 1 + 2 * OPTIONS.size()) return null;
            Map<String, String> values = new HashMap<>();
            for (int i = 1; i < args.length; i += 2) {
                if (!OPTIONS.contains(args[i]) || args[i + 1].isBlank()
                        || values.putIfAbsent(args[i], args[i + 1]) != null) return null;
            }
            String commit = values.get("--git-commit");
            if (!commit.matches("[0-9a-f]{40}")) return null;
            try {
                return new Arguments(Path.of(values.get("--input")), Path.of(values.get("--boosting")),
                        Path.of(values.get("--calibration")), Path.of(values.get("--segments")),
                        Path.of(values.get("--python")), commit, Path.of(values.get("--output")));
            } catch (InvalidPathException invalid) { return null; }
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        Arguments options = Arguments.parse(args);
        if (options == null) return 64;
        TransactionalOutput transaction = null;
        Instant started = Instant.now();
        String phase = "output_reservation";
        try {
            Path output = ObservedOrdersArguments.resolveOutput(options.output());
            Path source = ObservedOrdersArguments.resolveSource(options.input(), output, "development");
            Path trees = ObservedOrdersArguments.resolveSource(options.boosting(), output, "boosting");
            Path fixed = ObservedOrdersArguments.resolveSource(options.calibration(), output, "calibration");
            Path groups = ObservedOrdersArguments.resolveSource(options.segments(), output, "segments");
            transaction = new TransactionalOutput(output);
            Path stage = transaction.staging();
            phase = "development_validation";
            Path input = Files.createDirectory(stage.resolve("input"));
            DevelopmentInput development = DevelopmentInput.copy(source, input);
            phase = "evaluation_validation";
            var boosting = SavedRun.copy(trees, stage.resolve("boosting"), development, PurchaseEvaluationCommand.BOOSTING);
            var calibration = SavedRun.copy(fixed, stage.resolve("calibration"), development, PurchaseEvaluationCommand.CALIBRATION);
            phase = "segment_validation";
            var segments = copySegments(groups, stage.resolve("segments"), development, boosting, calibration);
            phase = "run_validation";
            var sources = Map.of(
                    "input", copyRun(source, input, development.manifestHash()),
                    "boosting", copyRun(trees, boosting.path(), boosting.hash()),
                    "calibration", copyRun(fixed, calibration.path(), calibration.hash()),
                    "segments", copyRun(groups, segments.path(), segments.hash()));

            phase = "evaluation";
            Path worker = Files.createDirectory(stage.resolve("worker"));
            int code = WorkerProcess.run(List.of(options.python().toString(), "-I", "-m", "repeatlab.experiments",
                    "--input", input.toString(), "--boosting", boosting.path().toString(),
                    "--calibration", calibration.path().toString(), "--segments", segments.path().toString(),
                    "--git-commit", options.commit(), "--output", worker.toString()), stage);
            StrictJson.require(code == 0, "Inconsistent experiment inputs or evaluation failed");
            development.verify(input);
            boosting.verify();
            calibration.verify();
            segments.verify();
            String hash = collect(worker, stage, sources, options.commit());

            phase = "report";
            JsonNode log = StrictJson.read(stage.resolve(LOG));
            verifyLog(log, development, sources, options.commit());
            Path html = stage.resolve("report.html");
            ExperimentReport.write(html, log);
            phase = "publication";
            var hashes = Map.of(LOG, hash, "report.html", Json.hash(html));
            var manifest = Json.object("schema", "repeatlab-purchase-experiments", "schema_version", 1,
                    "policy_version", POLICY, "generator_commit", options.commit(), "status", "completed",
                    "data_status", development.dataStatus(), "artifacts", hashes);
            manifest.putAll(sources);
            transaction.publish(List.of(LOG, "report.html"), hashes, manifest,
                    Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                            "finished_at", Instant.now().toString(), "java_version", System.getProperty("java.version")));
            out.println("Completed: " + development.calendar().validations().size() + " validation dates");
            return development.dataStatus().equals("quarantined") ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", "PURCHASE_EXPERIMENTS_FAILED",
                    "stage", phase, "error_type", failure.getClass().getSimpleName(), "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (transaction != null) transaction.failed(fatal);
            } catch (IOException cleanup) { err.println("PURCHASE_EXPERIMENTS_FAILED: cleanup or diagnostics incomplete"); }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return 1;
        }
    }

    private static SavedRun copySegments(Path source, Path target, DevelopmentInput development,
                                         SavedRun boosting, SavedRun calibration) throws IOException {
        Files.createDirectory(target);
        Path marker = target.resolve("manifest.json");
        ArtifactFiles.copy(source.resolve("manifest.json"), marker);
        JsonNode manifest = StrictJson.read(marker);
        var date = ObservedOrdersArguments.parseBound(StrictJson.text(manifest.get("reference_time")));
        var calendar = development.calendar();
        StrictJson.require(calendar.snapshots().contains(date) && date.isBefore(calendar.validations().getFirst()),
                "Invalid segment reference date");
        JsonNode artifacts = manifest.get("artifacts");
        StrictJson.keys(artifacts, "segments.json", "report.html");
        var hashes = Map.of("segments.json", StrictJson.hash(artifacts.get("segments.json")),
                "report.html", StrictJson.hash(artifacts.get("report.html")));
        var expected = PurchaseSegmentsCommand.manifest(development, boosting, calibration,
                DevelopmentCalendar.format(date), hashes);
        StrictJson.require(StrictJson.parse(Json.encode(expected)).equals(manifest), "Incompatible segment manifest");
        for (String file : hashes.keySet()) PurchaseEvaluationCommand.copyVerified(source, target, artifacts, file);
        return new SavedRun(target, Json.hash(marker), hashes);
    }

    // Older manifests do not cover run.json. Capture the exact timing records used by this log.
    private static Map<String, String> copyRun(Path source, Path target, String manifestHash) throws IOException {
        Path run = target.resolve("run.json");
        ArtifactFiles.copy(source.resolve("run.json"), run);
        return Map.of("manifest_sha256", manifestHash, "run_sha256", Json.hash(run));
    }

    private static String collect(Path worker, Path stage, Map<String, Map<String, String>> sources,
                                  String commit) throws IOException {
        for (var entry : sources.entrySet()) {
            Path run = stage.resolve(entry.getKey()).resolve("run.json");
            StrictJson.require(Json.hash(run).equals(entry.getValue().get("run_sha256")), "Run record changed");
        }
        JsonNode receipt = PurchaseEvaluationCommand.readReceipt(worker);
        StrictJson.keys(receipt, "protocol_version", "sources", "generator_commit", "artifacts");
        StrictJson.integer(receipt.get("protocol_version"), 1, 1);
        OrdersDataset.equalText(receipt, "generator_commit", commit);
        StrictJson.require(StrictJson.parse(Json.encode(sources)).equals(receipt.get("sources")),
                "Different experiment inputs in receipt");
        JsonNode artifacts = receipt.get("artifacts");
        StrictJson.keys(artifacts, LOG);
        return PurchaseEvaluationCommand.copyVerified(worker, stage, artifacts, LOG);
    }

    private static void verifyLog(JsonNode log, DevelopmentInput development, Map<String, Map<String, String>> sources,
                                  String commit) throws IOException {
        StrictJson.version(log);
        OrdersDataset.equalText(log, "schema", "repeatlab-purchase-experiments-log");
        OrdersDataset.equalText(log, "task_version", POLICY);
        OrdersDataset.equalText(log, "generator_commit", commit);
        OrdersDataset.equalText(log, "data_hash", development.manifestHash());
        OrdersDataset.equalText(log, "data_status", development.dataStatus());
        OrdersDataset.equalText(log, "feature_version", "activity-v1");
        StrictJson.require(StrictJson.parse(Json.encode(ActivityAnalytics.FEATURES)).equals(log.get("feature_allowlist")),
                "Invalid feature list in experiment log");
        StrictJson.integer(log.get("horizon_days"), DevelopmentCalendar.HORIZON_DAYS, DevelopmentCalendar.HORIZON_DAYS);
        JsonNode actual = log.get("sources");
        StrictJson.keys(actual, sources.keySet().toArray(String[]::new));
        for (var entry : sources.entrySet()) {
            JsonNode source = actual.get(entry.getKey());
            StrictJson.require(source.path("git_commit").isNull(), "Unexpected source revision");
            for (var hash : entry.getValue().entrySet()) OrdersDataset.equalText(source, hash.getKey(), hash.getValue());
        }
    }
}
