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
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

enum PurchaseEvaluationCommand {
    BASELINES("purchase-baselines", "repeatlab.baselines", "repeatlab-baseline-metrics", List.of("B0", "B1")),
    MODELS("purchase-models", "repeatlab.purchase_models", "repeatlab-purchase-model-metrics", List.of("B0", "B1", "B2")),
    BOOSTING("purchase-boosting", "repeatlab.boosting", "repeatlab-boosting-metrics", List.of("B0", "B1", "B2", "B3")),
    CALIBRATION("purchase-calibration", "repeatlab.calibration", "repeatlab-calibration-metrics",
            List.of("B3", "B3_calibrated"));

    private static final List<String> ARTIFACTS = List.of("predictions.jsonl", "metrics.json");
    private static final Set<String> OPTIONS = Set.of("--input", "--output", "--python");
    private static final String SKLEARN = "1.9.1";

    private final String command;
    private final String module;
    private final String metricsSchema;
    private final List<String> models;
    private final String failureCode;

    PurchaseEvaluationCommand(String command, String module, String metricsSchema, List<String> models) {
        this.command = command;
        this.module = module;
        this.metricsSchema = metricsSchema;
        this.models = models;
        this.failureCode = command.replace('-', '_').toUpperCase(Locale.ROOT) + "_FAILED";
    }

    static PurchaseEvaluationCommand named(String name) {
        for (var evaluation : values()) if (evaluation.command.equals(name)) return evaluation;
        return null;
    }

    int run(String[] args, PrintStream out, PrintStream err) {
        int optionCount = OPTIONS.size() + (this == CALIBRATION ? 1 : 0);
        if (args.length != 1 + 2 * optionCount) return 64;
        Map<String, Path> paths = new HashMap<>();
        LocalDateTime calibration = null;
        try {
            for (int i = 1; i < args.length; i += 2) {
                if (this == CALIBRATION && args[i].equals("--calibration-time") && calibration == null) {
                    calibration = ObservedOrdersArguments.parseBound(args[i + 1]);
                    continue;
                }
                if (!OPTIONS.contains(args[i]) || args[i + 1].isBlank()
                        || paths.putIfAbsent(args[i], Path.of(args[i + 1])) != null) return 64;
            }
        } catch (InvalidPathException | DateTimeParseException invalid) { return 64; }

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
            if (calibration != null) {
                var calendar = development.calendar();
                StrictJson.require(calendar.snapshots().contains(calibration)
                                && !calibration.plusDays(DevelopmentCalendar.HORIZON_DAYS)
                                        .isAfter(calendar.validations().getFirst()),
                        "Expected a calibration snapshot with mature outcomes before evaluation");
            }

            phase = "evaluation";
            Path worker = Files.createDirectory(stage.resolve("worker"));
            var invocation = new ArrayList<>(List.of(paths.get("--python").toString(), "-I", "-m", module,
                    "--input", snapshot.toString(), "--output", worker.toString()));
            if (calibration != null)
                invocation.addAll(List.of("--calibration-time", DevelopmentCalendar.format(calibration)));
            int code = WorkerProcess.run(invocation, stage);
            if (this == MODELS && code == 3)
                throw new DiagnosticFailure("B2 fit did not converge or produced invalid probabilities");
            if ((this == BOOSTING || this == CALIBRATION) && code == 3)
                throw new DiagnosticFailure("Purchase model fit or scoring failed the numeric checks");
            StrictJson.require(code == 0, "Baseline worker failed: " + code);
            development.verify(snapshot);
            Evaluation result = collect(worker, stage, development, calibration);

            phase = "publication";
            var manifest = manifest(development, result.hashes(), calibration);
            var run = Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                    "finished_at", Instant.now().toString(), "java_version", System.getProperty("java.version"));
            if (result.resources() != null) run.put("resources", result.resources());
            transaction.publish(List.copyOf(result.hashes().keySet()), result.hashes(), manifest, run);
            out.println("Completed: " + development.calendar().validations().size() + " validation dates");
            return development.dataStatus().equals("quarantined") ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", failureCode,
                    "stage", phase, "error_type", failure.getClass().getSimpleName(), "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (transaction != null) transaction.failed(fatal);
            } catch (IOException diagnosticFailure) { err.println(failureCode + ": cleanup or diagnostics incomplete"); }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return 1;
        }
    }

    Map<String, Object> manifest(DevelopmentInput development, Map<String, String> hashes, LocalDateTime calibration) {
        var result = Json.object("schema", "repeatlab-" + command, "schema_version", 1,
                "policy_version", command + "-v1", "status", "completed",
                "data_status", development.dataStatus(), "models", models, "horizon_days", 30,
                "ranking_percentages", List.of(5, 10, 20), "tie_break", "sha256-utf8-then-id",
                "input", Json.object("manifest_sha256", development.manifestHash(), "artifacts", development.artifacts()),
                "engine", Json.object("name", "scikit-learn", "version", SKLEARN), "artifacts", hashes);
        if (calibration != null) result.put("calibration_time", DevelopmentCalendar.format(calibration));
        return result;
    }

    private record Evaluation(Map<String, String> hashes, JsonNode resources) {}

    private Evaluation collect(Path worker, Path stage, DevelopmentInput development, LocalDateTime calibration)
            throws IOException {
        JsonNode receipt = readReceipt(worker);
        StrictJson.keys(receipt, "protocol_version", "input_manifest_sha256", "artifacts");
        StrictJson.integer(receipt.get("protocol_version"), 1, 1);
        StrictJson.require(StrictJson.hash(receipt.get("input_manifest_sha256")).equals(development.manifestHash()),
                "Different development input in worker receipt");
        JsonNode artifacts = receipt.get("artifacts");
        boolean measured = this == BOOSTING || this == CALIBRATION;
        if (measured) StrictJson.keys(artifacts, "metrics.json", "predictions.jsonl", "resources.json");
        else StrictJson.keys(artifacts, ARTIFACTS.toArray(String[]::new));
        Map<String, String> hashes = new LinkedHashMap<>();
        for (String name : ARTIFACTS) hashes.put(name, copyVerified(worker, stage, artifacts, name));
        JsonNode metrics = StrictJson.read(stage.resolve("metrics.json"));
        verifyMetrics(metrics, development);
        JsonNode resources = null;
        if (measured) {
            copyVerified(worker, stage, artifacts, "resources.json");
            resources = StrictJson.read(stage.resolve("resources.json"));
            StrictJson.version(resources);
            StrictJson.integer(resources.get("worker_peak_rss_bytes"), 1, Long.MAX_VALUE);
            if (this == CALIBRATION) {
                Path report = stage.resolve("calibration.html");
                CalibrationReport.write(report, metrics, resources, calibration);
                hashes.put("calibration.html", Json.hash(report));
            } else verifyResources(resources, metrics.get("folds"));
        }
        return new Evaluation(hashes, resources);
    }

    static JsonNode readReceipt(Path worker) throws IOException {
        StrictJson.require(Files.isDirectory(worker, LinkOption.NOFOLLOW_LINKS), "Invalid worker output directory");
        byte[] bytes;
        try (var stream = ArtifactFiles.open(worker.resolve("receipt.json"))) { bytes = stream.readNBytes(1025); }
        StrictJson.require(bytes.length <= 1024, "Invalid worker receipt size");
        return StrictJson.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }

    static String copyVerified(Path worker, Path stage, JsonNode artifacts, String name) throws IOException {
        String expected = StrictJson.hash(artifacts.get(name));
        ArtifactFiles.copy(worker.resolve(name), stage.resolve(name));
        StrictJson.require(Json.hash(stage.resolve(name)).equals(expected), "Invalid worker artifact checksum");
        return expected;
    }

    void verifyMetrics(JsonNode metrics, DevelopmentInput development) throws IOException {
        if (this == CALIBRATION) {
            StrictJson.keys(metrics, "schema", "schema_version", "sklearn_version", "folds", "macro",
                    "model_config", "calibration", "comparison");
            StrictJson.keys(metrics.get("model_config"), "B3", "B3_calibrated");
            OrdersDataset.equalText(metrics.get("comparison"), "candidate", "B3_calibrated");
            OrdersDataset.equalText(metrics.get("comparison"), "reference", "B3");
        } else if (this == BOOSTING) {
            StrictJson.keys(metrics, "schema", "schema_version", "sklearn_version", "folds", "macro",
                    "model_config", "paired_ap", "comparison");
            StrictJson.keys(metrics.get("paired_ap"), "B2-B0", "B2-B1", "B3-B2");
            StrictJson.keys(metrics.get("model_config"), "B2", "B3");
            var comparison = metrics.get("comparison");
            OrdersDataset.equalText(comparison, "candidate", "B3");
            OrdersDataset.equalText(comparison, "reference", "B2");
        } else if (this == MODELS) {
            StrictJson.keys(metrics, "schema", "schema_version", "sklearn_version", "folds", "macro", "model_config", "paired_ap");
            StrictJson.keys(metrics.get("paired_ap"), "B2-B0", "B2-B1");
            StrictJson.require(metrics.get("model_config").isObject(), "Missing model configuration");
        } else {
            StrictJson.keys(metrics, "schema", "schema_version", "sklearn_version", "folds", "macro");
        }
        StrictJson.version(metrics);
        OrdersDataset.equalText(metrics, "schema", metricsSchema);
        OrdersDataset.equalText(metrics, "sklearn_version", SKLEARN);
        String[] modelNames = models.toArray(String[]::new);
        StrictJson.keys(metrics.get("macro"), modelNames);
        var dates = development.calendar().validations();
        JsonNode folds = metrics.get("folds");
        StrictJson.require(folds.isArray() && folds.size() == dates.size(), "Invalid evaluation fold count");
        for (int i = 0; i < dates.size(); i++) {
            OrdersDataset.equalText(folds.get(i), "fold_id", DevelopmentCalendar.format(dates.get(i)));
            StrictJson.keys(folds.get(i).get("models"), modelNames);
        }
    }

    private static void verifyResources(JsonNode resources, JsonNode metricFolds) throws IOException {
        StrictJson.keys(resources, "schema_version", "worker_peak_rss_bytes", "folds");
        JsonNode folds = resources.get("folds");
        StrictJson.require(folds.isArray() && folds.size() == metricFolds.size(), "Invalid resource fold count");
        for (int i = 0; i < folds.size(); i++) {
            JsonNode fold = folds.get(i), metrics = metricFolds.get(i);
            StrictJson.keys(fold, "fold_id", "fit_predict_seconds");
            OrdersDataset.equalText(fold, "fold_id", StrictJson.text(metrics.get("fold_id")));
            JsonNode times = fold.get("fit_predict_seconds");
            StrictJson.keys(times, "B2", "B3");
            for (String model : List.of("B2", "B3")) {
                boolean fitted = StrictJson.text(metrics.get("models").get(model).get("status")).equals("ok");
                JsonNode elapsed = times.get(model);
                StrictJson.require(fitted ? elapsed.isNumber() && Double.isFinite(elapsed.doubleValue())
                        && elapsed.doubleValue() >= 0 : elapsed.isNull(), "Invalid model elapsed time");
            }
        }
    }
}
