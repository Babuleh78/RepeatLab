package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PurchaseBaselinesCommand {
    private static final List<String> ARTIFACTS = List.of("predictions.jsonl", "metrics.json");
    private static final Set<String> OPTIONS = Set.of("--input", "--output", "--python");
    private static final String SKLEARN = "1.9.1";

    private PurchaseBaselinesCommand() {}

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
            Path input = ObservedOrdersArguments.resolveSource(paths.get("--input"), output, "development");
            transaction = new TransactionalOutput(output);
            Path stage = transaction.staging();
            phase = "development_validation";
            Path snapshot = Files.createDirectory(stage.resolve("input"));
            DevelopmentInput development = DevelopmentInput.copy(input, snapshot);

            phase = "evaluation";
            Path worker = Files.createDirectory(stage.resolve("worker"));
            int code = WorkerProcess.run(List.of(paths.get("--python").toString(), "-I", "-m", "repeatlab.baselines",
                    "--input", snapshot.toString(), "--output", worker.toString()), stage);
            StrictJson.require(code == 0, "Baseline worker failed: " + code);
            development.verify(snapshot);
            Map<String, String> hashes = collect(worker, stage, development);

            phase = "publication";
            var manifest = Json.object("schema", "repeatlab-purchase-baselines", "schema_version", 1,
                    "policy_version", "purchase-baselines-v1", "status", "completed",
                    "data_status", development.dataStatus(), "models", List.of("B0", "B1"), "horizon_days", 30,
                    "ranking_percentages", List.of(5, 10, 20), "tie_break", "sha256-utf8-then-id",
                    "input", Json.object("manifest_sha256", development.manifestHash(), "artifacts", development.artifacts()),
                    "engine", Json.object("name", "scikit-learn", "version", SKLEARN), "artifacts", hashes);
            var run = Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                    "finished_at", Instant.now().toString(), "java_version", System.getProperty("java.version"));
            transaction.publish(ARTIFACTS, hashes, manifest, run);
            out.println("Completed: " + development.calendar().validations().size() + " validation dates");
            return development.dataStatus().equals("quarantined") ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", "PURCHASE_BASELINES_FAILED",
                    "stage", phase, "error_type", failure.getClass().getSimpleName(), "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (transaction != null) transaction.failed(fatal);
            } catch (IOException diagnosticFailure) { err.println("PURCHASE_BASELINES_FAILED: cleanup or diagnostics incomplete"); }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return 1;
        }
    }

    private static Map<String, String> collect(Path worker, Path stage, DevelopmentInput development) throws IOException {
        StrictJson.require(Files.isDirectory(worker, LinkOption.NOFOLLOW_LINKS), "Invalid worker output directory");
        byte[] bytes;
        try (var stream = ArtifactFiles.open(worker.resolve("receipt.json"))) { bytes = stream.readNBytes(1025); }
        StrictJson.require(bytes.length <= 1024, "Invalid worker receipt size");
        JsonNode receipt = StrictJson.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        StrictJson.keys(receipt, "protocol_version", "input_manifest_sha256", "artifacts");
        StrictJson.integer(receipt.get("protocol_version"), 1, 1);
        StrictJson.require(StrictJson.hash(receipt.get("input_manifest_sha256")).equals(development.manifestHash()),
                "Different development input in worker receipt");
        JsonNode artifacts = receipt.get("artifacts");
        StrictJson.keys(artifacts, ARTIFACTS.toArray(String[]::new));
        Map<String, String> hashes = new LinkedHashMap<>();
        for (String name : ARTIFACTS) {
            String expected = StrictJson.hash(artifacts.get(name));
            ArtifactFiles.copy(worker.resolve(name), stage.resolve(name));
            StrictJson.require(Json.hash(stage.resolve(name)).equals(expected), "Invalid worker artifact checksum");
            hashes.put(name, expected);
        }
        JsonNode metrics = StrictJson.read(stage.resolve("metrics.json"));
        StrictJson.keys(metrics, "schema", "schema_version", "sklearn_version", "folds", "macro");
        StrictJson.version(metrics);
        OrdersDataset.equalText(metrics, "schema", "repeatlab-baseline-metrics");
        OrdersDataset.equalText(metrics, "sklearn_version", SKLEARN);
        StrictJson.keys(metrics.get("macro"), "B0", "B1");
        var dates = development.calendar().validations();
        JsonNode folds = metrics.get("folds");
        StrictJson.require(folds.isArray() && folds.size() == dates.size(), "Invalid evaluation fold count");
        for (int i = 0; i < dates.size(); i++) {
            OrdersDataset.equalText(folds.get(i), "fold_id", DevelopmentCalendar.format(dates.get(i)));
            StrictJson.keys(folds.get(i).get("models"), "B0", "B1");
        }
        return hashes;
    }
}
