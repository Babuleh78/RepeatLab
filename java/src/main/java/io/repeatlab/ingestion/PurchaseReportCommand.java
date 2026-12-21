package io.repeatlab.ingestion;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Summarize existing runs without invoking training, scoring or evaluation. */
final class PurchaseReportCommand {
    static final List<String> STAGES = List.of("analytics", "input", "boosting", "calibration",
            "segments", "experiments", "model", "frozen", "holdout");
    private static final List<String> FILES = List.of("report.json", "report.html");

    private PurchaseReportCommand() {}

    private record Arguments(Map<String, Path> directories, String pin, Path output) {
        static Arguments parse(String[] args) {
            if (args.length != 1 + (STAGES.size() + 2) * 2) return null;
            var options = new HashMap<String, String>();
            for (int i = 1; i < args.length; i += 2) {
                if (args[i + 1].isBlank() || options.putIfAbsent(args[i], args[i + 1]) != null) return null;
            }
            String pin = options.getOrDefault("--frozen-version", "");
            if (!pin.matches("[0-9a-f]{64}") || !options.containsKey("--output")) return null;
            try {
                var folders = new LinkedHashMap<String, Path>();
                for (String stage : STAGES) {
                    String path = options.get("--" + stage);
                    if (path == null) return null;
                    folders.put(stage, Path.of(path));
                }
                return new Arguments(folders, pin, Path.of(options.get("--output")));
            } catch (InvalidPathException invalid) { return null; }
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        var options = Arguments.parse(args);
        if (options == null) return 64;
        TransactionalOutput tx = null;
        var started = Instant.now();
        String phase = "output_reservation";
        try {
            var output = ObservedOrdersArguments.resolveOutput(options.output());
            var inputs = new LinkedHashMap<String, Path>();
            for (var item : options.directories().entrySet()) {
                inputs.put(item.getKey(), ObservedOrdersArguments.resolveSource(item.getValue(), output, item.getKey()));
            }
            tx = new TransactionalOutput(output);
            phase = "source_verification";
            var stage = tx.staging();
            var sources = PurchaseReportInputs.load(inputs, options.pin(), stage);
            phase = "report";
            var report = PurchaseReport.build(sources);
            Json.write(stage.resolve("report.json"), report);
            PurchaseReportHtml.write(stage.resolve("report.html"), report);
            phase = "publication";
            Map<String, String> hashes = new LinkedHashMap<>();
            for (String file : FILES) hashes.put(file, Json.hash(stage.resolve(file)));
            var manifest = Json.object("schema", "repeatlab-purchase-report-manifest", "schema_version", 1,
                    "status", "completed", "data_status", sources.dataStatus(), "source_kind", report.get("source_kind"),
                    "inputs", sources.provenance(), "frozen_version", options.pin(),
                    "model_version", sources.manifest("model").get("model_version"), "artifacts", hashes);
            sources.verify();
            tx.publish(FILES, hashes, manifest, HoldoutCommand.runInfo(started));
            out.println("Completed: purchase-report");
            return sources.dataStatus().equals("quarantined") ? 2 : 0;
        } catch (Exception failure) {
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", "PURCHASE_REPORT_FAILED",
                    "stage", phase, "error_type", failure.getClass().getSimpleName(),
                    "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (tx != null) tx.failed(fatal);
            } catch (IOException cleanup) { err.println("PURCHASE_REPORT_FAILED: cleanup or diagnostics incomplete"); }
            return 1;
        }
    }
}
