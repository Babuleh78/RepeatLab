package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reuse published forecasts, pinning both training schedules to the same development dataset. */
final class PurchaseSegmentsCommand {
    private static final Set<String> OPTIONS = Set.of(
            "--input", "--boosting", "--calibration", "--python", "--reference-time", "--output");

    private PurchaseSegmentsCommand() {}

    private record Arguments(Path input, Path boosting, Path calibration, LocalDateTime reference,
                             Path python, Path output) {
        static Arguments parse(String[] args) {
            if (args.length != 1 + 2 * OPTIONS.size()) return null;
            Map<String, String> values = new HashMap<>();
            for (int i = 1; i < args.length; i += 2) {
                if (!OPTIONS.contains(args[i]) || args[i + 1].isBlank()
                        || values.putIfAbsent(args[i], args[i + 1]) != null) return null;
            }
            try {
                return new Arguments(Path.of(values.get("--input")), Path.of(values.get("--boosting")),
                        Path.of(values.get("--calibration")), ObservedOrdersArguments.parseBound(values.get("--reference-time")),
                        Path.of(values.get("--python")), Path.of(values.get("--output")));
            } catch (InvalidPathException | DateTimeParseException invalid) { return null; }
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
            transaction = new TransactionalOutput(output);
            Path stage = transaction.staging();
            phase = "development_validation";
            Path input = Files.createDirectory(stage.resolve("input"));
            DevelopmentInput development = DevelopmentInput.copy(source, input);
            var calendar = development.calendar();
            StrictJson.require(calendar.snapshots().contains(options.reference())
                            && options.reference().isBefore(calendar.validations().getFirst()),
                    "Expected a reference snapshot before the first evaluation");
            String reference = DevelopmentCalendar.format(options.reference());

            phase = "evaluation_validation";
            var boosting = SavedRun.copy(trees, stage.resolve("boosting"), development, PurchaseEvaluationCommand.BOOSTING);
            var calibration = SavedRun.copy(fixed, stage.resolve("calibration"), development, PurchaseEvaluationCommand.CALIBRATION);
            phase = "evaluation";
            Path worker = Files.createDirectory(stage.resolve("worker"));
            int code = WorkerProcess.run(List.of(options.python().toString(), "-I", "-m", "repeatlab.segments",
                    "--input", input.toString(), "--boosting", boosting.path().toString(),
                    "--calibration", calibration.path().toString(), "--reference-time", reference,
                    "--output", worker.toString()), stage);
            StrictJson.require(code == 0, "Inconsistent forecasts or segment evaluation failed");
            development.verify(input);
            boosting.verify();
            calibration.verify();
            JsonNode receipt = PurchaseEvaluationCommand.readReceipt(worker);
            StrictJson.keys(receipt, "protocol_version", "input_manifest_sha256", "boosting_manifest_sha256",
                    "calibration_manifest_sha256", "artifacts");
            StrictJson.integer(receipt.get("protocol_version"), 1, 1);
            OrdersDataset.equalText(receipt, "input_manifest_sha256", development.manifestHash());
            OrdersDataset.equalText(receipt, "boosting_manifest_sha256", boosting.hash());
            OrdersDataset.equalText(receipt, "calibration_manifest_sha256", calibration.hash());
            JsonNode artifacts = receipt.get("artifacts");
            StrictJson.keys(artifacts, "segments.json");
            String hash = PurchaseEvaluationCommand.copyVerified(worker, stage, artifacts, "segments.json");

            phase = "report";
            Path html = stage.resolve("report.html");
            SegmentReport.write(html, StrictJson.read(stage.resolve("segments.json")), calendar, reference);
            phase = "publication";
            var hashes = Map.of("segments.json", hash, "report.html", Json.hash(html));
            var manifest = manifest(development, boosting, calibration, reference, hashes);
            transaction.publish(List.of("segments.json", "report.html"), hashes, manifest,
                    Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                            "finished_at", Instant.now().toString(), "java_version", System.getProperty("java.version")));
            out.println("Completed: " + calendar.validations().size() + " validation dates");
            return development.dataStatus().equals("quarantined") ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", "PURCHASE_SEGMENTS_FAILED",
                    "stage", phase, "error_type", failure.getClass().getSimpleName(), "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (transaction != null) transaction.failed(fatal);
            } catch (IOException cleanup) { err.println("PURCHASE_SEGMENTS_FAILED: cleanup or diagnostics incomplete"); }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return 1;
        }
    }

    static Map<String, Object> manifest(DevelopmentInput development, SavedRun boosting, SavedRun calibration,
                                        String reference, Map<String, String> hashes) {
        return Json.object("schema", "repeatlab-purchase-segments", "schema_version", 1,
                "policy_version", "purchase-segments-v1", "reference_time", reference,
                "status", "completed", "data_status", development.dataStatus(),
                "input", Json.object("manifest_sha256", development.manifestHash(), "artifacts", development.artifacts()),
                "boosting", boosting.provenance(), "calibration", calibration.provenance(), "artifacts", hashes);
    }

    record SavedRun(Path path, String hash, Map<String, String> files) {
        static SavedRun copy(Path source, Path path, DevelopmentInput development, PurchaseEvaluationCommand command)
                throws IOException {
            Files.createDirectory(path);
            Path marker = path.resolve("manifest.json");
            ArtifactFiles.copy(source.resolve("manifest.json"), marker);
            JsonNode manifest = StrictJson.read(marker);
            JsonNode artifacts = manifest.get("artifacts");
            boolean fixed = command == PurchaseEvaluationCommand.CALIBRATION;
            List<String> names = fixed ? List.of("predictions.jsonl", "metrics.json", "calibration.html")
                    : List.of("predictions.jsonl", "metrics.json");
            StrictJson.keys(artifacts, names.toArray(String[]::new));
            Map<String, String> hashes = new LinkedHashMap<>();
            for (String name : names) hashes.put(name, StrictJson.hash(artifacts.get(name)));
            LocalDateTime cutoff = null;
            if (fixed) {
                cutoff = ObservedOrdersArguments.parseBound(StrictJson.text(manifest.get("calibration_time")));
                var calendar = development.calendar();
                StrictJson.require(calendar.snapshots().contains(cutoff)
                                && !cutoff.plusDays(DevelopmentCalendar.HORIZON_DAYS).isAfter(calendar.validations().getFirst()),
                        "Invalid frozen calibration date");
            }
            // Use the writer's exact contract, including the complete source fingerprint.
            var expected = command.manifest(development, hashes, cutoff);
            StrictJson.require(StrictJson.parse(Json.encode(expected)).equals(manifest), "Incompatible evaluation manifest");
            for (String name : names) PurchaseEvaluationCommand.copyVerified(source, path, artifacts, name);
            JsonNode metrics = StrictJson.read(path.resolve("metrics.json"));
            command.verifyMetrics(metrics, development);
            if (fixed) {
                var cohort = metrics.get("calibration");
                OrdersDataset.equalText(cohort, "snapshot_time", DevelopmentCalendar.format(cutoff));
                OrdersDataset.equalText(cohort, "label_end",
                        DevelopmentCalendar.format(cutoff.plusDays(DevelopmentCalendar.HORIZON_DAYS)));
            }
            return new SavedRun(path, Json.hash(marker), hashes);
        }

        void verify() throws IOException {
            StrictJson.require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    && Json.hash(path.resolve("manifest.json")).equals(hash), "Evaluation manifest changed");
            for (var entry : files.entrySet())
                StrictJson.require(Json.hash(path.resolve(entry.getKey())).equals(entry.getValue()), "Evaluation artifact changed");
        }

        Map<String, Object> provenance() {
            return Json.object("manifest_sha256", hash, "artifacts", files);
        }
    }
}
