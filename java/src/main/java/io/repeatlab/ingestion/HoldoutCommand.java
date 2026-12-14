package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.StrictJson.require;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class HoldoutCommand {
    private static final Set<String> FREEZE = Set.of("--input", "--config", "--calendar",
            "--model", "--model-version", "--output");
    private static final Set<String> EVALUATE = Set.of("--input", "--config", "--frozen",
            "--frozen-version", "--observed-until", "--python", "--output");

    private HoldoutCommand() {}

    private record Arguments(boolean freeze, Path input, Path config, Path output, Path source, String pin,
                             Path calendar, LocalDateTime until, String python) {
        static Arguments parse(String[] args) {
            boolean freeze = args[0].equals("purchase-freeze");
            var keys = freeze ? FREEZE : EVALUATE;
            if (args.length != 1 + keys.size() * 2) return null;
            var options = new HashMap<String, String>();
            for (int i = 1; i < args.length; i += 2) {
                if (!keys.contains(args[i]) || args[i + 1].isBlank()
                        || options.putIfAbsent(args[i], args[i + 1]) != null) return null;
            }
            String name = freeze ? "--model" : "--frozen";
            String pin = options.get(name + "-version");
            if (!pin.matches("[0-9a-f]{64}")) return null;
            try {
                return new Arguments(freeze, Path.of(options.get("--input")), Path.of(options.get("--config")),
                        Path.of(options.get("--output")), Path.of(options.get(name)), pin,
                        freeze ? Path.of(options.get("--calendar")) : null,
                        freeze ? null : ObservedOrdersArguments.parseBound(options.get("--observed-until")),
                        freeze ? null : Path.of(options.get("--python")).toString());
            } catch (InvalidPathException | DateTimeParseException invalid) { return null; }
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        var options = Arguments.parse(args);
        if (options == null) return 64;
        TransactionalOutput tx = null;
        var started = Instant.now();
        String phase = "output_reservation";
        try {
            Path output = ObservedOrdersArguments.resolveOutput(options.output());
            Path input = ObservedOrdersArguments.resolveSource(options.input(), output, "raw");
            Path config = ObservedOrdersArguments.resolveSource(options.config(), output, "configuration");
            Path source = ObservedOrdersArguments.resolveSource(options.source(), output, "source");
            Path dates = options.freeze()
                    ? ObservedOrdersArguments.resolveSource(options.calendar(), output, "calendar") : null;
            tx = new TransactionalOutput(output);
            phase = "configuration";
            var policy = CleaningPolicy.read(config);
            String status;
            if (options.freeze()) {
                phase = "freeze";
                status = FrozenBatch.publish(tx, input, policy, dates, source, options.pin(), started);
            } else {
                phase = "frozen_batch";
                var batch = FrozenBatch.copy(source, Files.createDirectory(tx.staging().resolve("batch")),
                        options.pin(), policy, options.until());
                phase = "outcomes";
                var raw = new RawDataset(input, tx.staging());
                batch.verifyRaw(raw);
                var audit = outcomes(batch, raw, policy, options.until());
                raw.releaseSnapshot();
                phase = "evaluation";
                status = evaluate(tx, batch, options, audit, started);
            }
            out.println("Completed: " + args[0]);
            return status.equals("quarantined") ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            String code = options.freeze() ? "PURCHASE_FREEZE_FAILED" : "PURCHASE_HOLDOUT_FAILED";
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", code,
                    "stage", phase, "error_type", failure.getClass().getSimpleName(),
                    "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (tx != null) tx.failed(fatal);
            } catch (IOException cleanup) { err.println(code + ": cleanup or diagnostics incomplete"); }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return 1;
        }
    }

    private record Audit(List<Map<String, Object>> dates, String status, String labelHash) {}

    private static Audit outcomes(FrozenBatch batch, RawDataset raw, CleaningPolicy policy, LocalDateTime until)
            throws IOException {
        var dates = new ArrayList<Map<String, Object>>();
        String status = batch.manifest().get("data_status").textValue();
        Path labels = batch.directory().resolve("labels.jsonl");
        try (var writer = Files.newBufferedWriter(labels, java.nio.file.StandardOpenOption.CREATE_NEW)) {
            for (var time : batch.calendar().times()) {
                var audit = SnapshotCommand.writeOutcomes(raw, policy, time, until, writer);
                var snapshot = batch.manifest().get("snapshots").get(dates.size());
                require(OrdersDataset.count(snapshot, "customers") == (long) audit.get("customers"),
                        "Frozen audience size mismatch");
                for (String key : List.of("undated_rows", "dated_rows_without_invoice",
                        "quarantined_history_invoices", "quarantined_target_invoices")) {
                    if ((long) audit.get(key) > 0) status = "quarantined";
                }
                dates.add(audit);
            }
        }
        return new Audit(dates, status, Json.hash(labels));
    }

    private static String evaluate(TransactionalOutput tx, FrozenBatch batch, Arguments options,
                                   Audit audit, Instant started) throws IOException, InterruptedException {
        Path stage = tx.staging();
        Path worker = Files.createDirectory(stage.resolve("worker"));
        int code = WorkerProcess.run(List.of(options.python(), "-I", "-m", "repeatlab.holdout",
                "--input", batch.directory().toString(), "--output", worker.toString()), stage);
        require(code == 0, "Invalid prediction and outcome pairs or evaluation failure");
        batch.verify();
        var receipt = PurchaseEvaluationCommand.readReceipt(worker);
        StrictJson.keys(receipt, "protocol_version", "inputs", "artifacts", "worker_peak_rss_bytes");
        StrictJson.integer(receipt.get("protocol_version"), 1, 1);
        var inputs = receipt.get("inputs");
        StrictJson.keys(inputs, "manifest.json", "predictions.jsonl", "labels.jsonl");
        OrdersDataset.equalText(inputs, "manifest.json", batch.pin());
        OrdersDataset.equalText(inputs, "predictions.jsonl", batch.predictionsHash());
        OrdersDataset.equalText(inputs, "labels.jsonl", audit.labelHash());
        long memory = StrictJson.integer(receipt.get("worker_peak_rss_bytes"), 1, Long.MAX_VALUE);
        var artifacts = receipt.get("artifacts");
        StrictJson.keys(artifacts, "metrics.json");
        String hash = PurchaseEvaluationCommand.copyVerified(worker, stage, artifacts, "metrics.json");
        var metrics = StrictJson.read(stage.resolve("metrics.json"));
        var labels = batch.directory().resolve("labels.jsonl");
        require(Json.hash(labels).equals(audit.labelHash()), "Outcome data changed during evaluation");
        Files.move(labels, stage.resolve("labels.jsonl"));
        Path report = stage.resolve("report.html");
        HoldoutReport.write(report, metrics, batch, audit.status());
        var hashes = Map.of("metrics.json", hash, "labels.jsonl", audit.labelHash(), "report.html", Json.hash(report));
        var manifest = Json.object("schema", "repeatlab-purchase-holdout", "schema_version", 1,
                "policy_version", "purchase-holdout-v1", "status", "completed", "data_status", audit.status(),
                "frozen_version", batch.pin(), "predictions_sha256", batch.predictionsHash(),
                "observed_until", DevelopmentCalendar.format(options.until()), "outcomes", audit.dates(),
                "sklearn_version", metrics.get("sklearn_version"), "artifacts", hashes);
        for (String key : List.of("model_version", "input", "config_sha256", "horizon_days", "freeze_time",
                "training_cutoff", "observed_from", "snapshot_times")) manifest.put(key, batch.manifest().get(key));
        var run = runInfo(started);
        run.put("worker_peak_rss_bytes", memory);
        tx.publish(List.of("metrics.json", "labels.jsonl", "report.html"), hashes, manifest, run);
        return audit.status();
    }

    static Map<String, Object> runInfo(Instant started) {
        return Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                "finished_at", Instant.now().toString(), "java_version", System.getProperty("java.version"));
    }
}
