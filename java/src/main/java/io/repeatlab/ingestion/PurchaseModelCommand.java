package io.repeatlab.ingestion;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

final class PurchaseModelCommand {
    private static final Set<String> TRAIN = Set.of("--input", "--experiments", "--freeze-time",
            "--python", "--git-commit", "--output");
    private static final Set<String> SCORE = Set.of("--input", "--model", "--model-version", "--output");
    private static final String PREDICTIONS = "predictions.jsonl";

    private PurchaseModelCommand() {}

    private record Arguments(boolean train, Path input, Path source, Path output, String revision,
                             LocalDateTime freeze, String python) {
        static Arguments parse(String[] args) {
            boolean train = args[0].equals("purchase-train");
            var options = train ? TRAIN : SCORE;
            if (args.length != 1 + 2 * options.size()) return null;
            Map<String, String> values = new HashMap<>();
            for (int i = 1; i < args.length; i += 2) {
                if (!options.contains(args[i]) || args[i + 1].isBlank()
                        || values.putIfAbsent(args[i], args[i + 1]) != null) return null;
            }
            String revision = values.get(train ? "--git-commit" : "--model-version");
            if (!revision.matches(train ? "[0-9a-f]{40}" : "[0-9a-f]{64}")) return null;
            try {
                return new Arguments(train, Path.of(values.get("--input")),
                        Path.of(values.get(train ? "--experiments" : "--model")), Path.of(values.get("--output")),
                        revision, train ? ObservedOrdersArguments.parseBound(values.get("--freeze-time")) : null,
                        train ? Path.of(values.get("--python")).toString() : null);
            } catch (InvalidPathException | DateTimeParseException invalid) { return null; }
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        var options = Arguments.parse(args);
        if (options == null) return 64;
        TransactionalOutput tx = null;
        Instant started = Instant.now();
        String phase = "output_reservation";
        try {
            Path output = ObservedOrdersArguments.resolveOutput(options.output());
            Path input = ObservedOrdersArguments.resolveSource(options.input(), output, "data");
            Path source = ObservedOrdersArguments.resolveSource(options.source(), output,
                    options.train() ? "experiments" : "model");
            tx = new TransactionalOutput(output);
            phase = options.train() ? "training" : "scoring";
            String status = options.train()
                    ? FinalTraining.run(tx, input, source, options.python(), options.freeze(), options.revision(), started)
                    : score(tx, input, source, options.revision(), started);
            out.println("Completed: " + args[0]);
            return status.equals("quarantined") ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            String code = options.train() ? "PURCHASE_TRAIN_FAILED" : "PURCHASE_SCORE_FAILED";
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", code,
                    "stage", phase, "error_type", failure.getClass().getSimpleName(), "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (tx != null) tx.failed(fatal);
            } catch (IOException cleanup) { err.println(code + ": cleanup or diagnostics incomplete"); }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return 1;
        }
    }

    private static String score(TransactionalOutput tx, Path snapshot, Path source, String version,
                                Instant started) throws IOException {
        Path stage = tx.staging();
        var model = BoostingModel.load(source, stage, version);
        var input = ScoringInput.copy(snapshot, Files.createDirectory(stage.resolve("input")),
                model.freezeTime(), model.configHash(), model.sqlHash());
        String status = model.status().equals("quarantined") ? model.status() : input.dataStatus();
        Path file = stage.resolve(PREDICTIONS);
        Map<String, Object> summary;
        try (var writer = Files.newBufferedWriter(file, StandardOpenOption.CREATE_NEW)) {
            summary = writeSnapshot(input, model, version, writer, (prediction, row) -> {});
        }
        var hashes = Map.of(PREDICTIONS, Json.hash(file));
        var manifest = Json.object("schema", "repeatlab-purchase-scores", "schema_version", 1,
                "policy_version", "purchase-score-v1", "status", "completed", "data_status", status,
                "model_version", version, "features_sha256", input.artifactHash(),
                "horizon_days", DevelopmentCalendar.HORIZON_DAYS, "artifacts", hashes);
        manifest.putAll(summary);
        tx.publish(List.of(PREDICTIONS), hashes, manifest,
                Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                        "finished_at", Instant.now().toString(), "java_version", System.getProperty("java.version")));
        return status;
    }

    static Map<String, Object> writeSnapshot(ScoringInput input, BoostingModel model, String version,
                                             Writer writer, BiConsumer<Map<String, Object>, ScoringInput.Row> extras)
            throws IOException {
        var warnings = new ArrayList<String>();
        if (!input.windows().contains(180)) warnings.add("incomplete_history");
        if (input.dataStatus().equals("quarantined")) warnings.add("quarantined_history");
        if (model.status().equals("quarantined")) warnings.add("quarantined_training");
        var seen = new HashSet<String>();
        Duration age = Duration.between(input.observedFrom(), input.snapshot());
        long orders = 0;
        String stamp = DevelopmentCalendar.format(input.snapshot());
        try (var reader = ArtifactFiles.reader(input.file())) {
            String line;
            while ((line = reader.readLine()) != null) {
                var row = ScoringInput.parseRow(StrictJson.parse(line), input.snapshot(),
                        input.windows(), input.scale(), age);
                StrictJson.require(seen.add(row.customer()), "Duplicate customer in activity snapshot");
                orders = Math.addExact(orders, row.knownOrders());
                var prediction = Json.object("customer_id", row.customer(), "snapshot_time", stamp,
                        "horizon_days", DevelopmentCalendar.HORIZON_DAYS, "p_purchase", model.probability(row.values()),
                        "model_version", version, "data_version", input.manifestHash(),
                        "history_coverage", input.windows(), "warnings", warnings);
                extras.accept(prediction, row);
                Json.line(writer, prediction);
            }
        }
        input.verifyRows(seen.size(), orders);
        return Json.object("snapshot_time", stamp, "customers", input.customers(), "data_version", input.manifestHash(),
                "history_coverage", input.windows(), "warnings", warnings);
    }
}
