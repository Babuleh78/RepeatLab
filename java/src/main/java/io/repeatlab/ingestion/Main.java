package io.repeatlab.ingestion;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Main {
    static final String VERSION = "0.1.0";
    static final String INGEST_VERSION = "0.1.1";
    private static final String HELP = """
            RepeatLab data CLI
            Usage: java -jar repeatlab-data.jar ingest --input <xlsx> --output <new-directory>
                   java -jar repeatlab-data.jar clean --input <ingest-dir> --config <json> --output <new-directory>
                   java -jar repeatlab-data.jar snapshot --input <ingest-dir> --config <json> --snapshot-time <timestamp> --observed-until <timestamp> --output <new-directory> [--lookback-days <days>] [--horizon-days <days>]
                   java -jar repeatlab-data.jar activity-features --input <ingest-dir> --config <json> --observed-from <timestamp> --snapshot-time <timestamp> --output <new-directory>
                   java -jar repeatlab-data.jar development-dataset --input <ingest-dir> --config <json> --calendar <json> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-baselines --input <development-dir> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-models --input <development-dir> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-boosting --input <development-dir> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-calibration --input <development-dir> --calibration-time <timestamp> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-segments --input <development-dir> --boosting <boosting-dir> --calibration <calibration-dir> --reference-time <timestamp> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-train --input <development-dir> --experiments <journal-dir> --freeze-time <timestamp> --git-commit <generator-sha> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-freeze --input <ingest-dir> --config <json> --calendar <json> --model <model-dir> --model-version <sha256> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-holdout --input <ingest-dir> --config <json> --frozen <frozen-dir> --frozen-version <sha256> --observed-until <timestamp> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-report --analytics <analytics-dir> --input <development-dir> --boosting <boosting-dir> --calibration <calibration-dir> --segments <segments-dir> --experiments <journal-dir> --model <model-dir> --frozen <frozen-dir> --frozen-version <sha256> --holdout <holdout-dir> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-score --model <model-dir> --model-version <sha256> --input <activity-features-dir> --output <new-directory>
                   java -jar repeatlab-data.jar purchase-experiments --input <development-dir> --boosting <boosting-dir> --calibration <calibration-dir> --segments <segments-dir> --python <python-executable> --git-commit <generator-sha> --output <new-directory>
                   java -jar repeatlab-data.jar analytics-report --input <ingest-dir> --config <json> --observed-from <timestamp> --observed-until <timestamp> --source synthetic|uci-online-retail-ii --retrieved-on <YYYY-MM-DD> --output <new-directory>
                   java -jar repeatlab-data.jar analyze --input <clean-dir> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar duplicate-sensitivity --input <clean-dir> --python <python-executable> --output <new-directory>
                   java -jar repeatlab-data.jar cohorts --input <orders-dir> --observed-from <timestamp> --observed-until <timestamp> --output <new-directory>
                   java -jar repeatlab-data.jar sales-profile --input <orders-dir> --observed-from <timestamp> --observed-until <timestamp> --output <new-directory>
                   java -jar repeatlab-data.jar product-repeats --input <orders-dir> --clean <clean-dir> --observed-from <timestamp> --observed-until <timestamp> --output <new-directory>
                   java -jar repeatlab-data.jar --help
            Exit codes: 0 completed; 2 completed with data errors; 1 file/structure/I/O failure;
                        64 invalid invocation. Warnings alone return 0.
            A completed manifest is required for consumption of ingest, clean, or orders datasets.
            """;

    private Main() {}

    public static void main(String[] args) { System.exit(run(args, System.out, System.err)); }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 1 && args[0].equals("--help")) { out.print(HELP); return 0; }
        if (args.length > 0 && (args[0].equals("purchase-freeze") || args[0].equals("purchase-holdout"))) {
            int result = HoldoutCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && (args[0].equals("purchase-train") || args[0].equals("purchase-score"))) {
            int result = PurchaseModelCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("purchase-report")) {
            int result = PurchaseReportCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("purchase-experiments")) {
            int result = PurchaseExperimentsCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("purchase-segments")) {
            int result = PurchaseSegmentsCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        var evaluation = args.length == 0 ? null : PurchaseEvaluationCommand.named(args[0]);
        if (evaluation != null) {
            int result = evaluation.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("development-dataset")) {
            int result = DevelopmentDatasetCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("analytics-report")) {
            int result = AnalyticsReportCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("activity-features")) {
            int result = ActivityFeaturesCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("snapshot")) {
            int result = SnapshotCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("duplicate-sensitivity")) {
            int result = DuplicateSensitivityCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("product-repeats")) {
            int result = ProductRepeatsCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("sales-profile")) {
            int result = SalesProfileCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("cohorts")) {
            int result = CohortsCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("analyze")) {
            int result = AnalyzeCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length > 0 && args[0].equals("clean")) {
            int result = CleanCommand.run(args, out, err);
            if (result == 64) err.print(HELP);
            return result;
        }
        if (args.length != 5 || !args[0].equals("ingest")) { err.print(HELP); return 64; }
        Map<String, String> parameters = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if ((!args[i].equals("--input") && !args[i].equals("--output")) || args[i + 1].isBlank()
                    || parameters.putIfAbsent(args[i], args[i + 1]) != null) { err.print(HELP); return 64; }
        }
        if (parameters.size() != 2) { err.print(HELP); return 64; }
        Path input, output;
        try { input = Path.of(parameters.get("--input")); output = Path.of(parameters.get("--output")); }
        catch (InvalidPathException invalid) { err.print(HELP); return 64; }
        TransactionalOutput transaction = null;
        String stageName = "output_reservation";
        Instant started = Instant.now();
        try {
            output = ObservedOrdersArguments.resolveOutput(output);
            input = ObservedOrdersArguments.resolveSource(input, output, "workbook");
            transaction = new TransactionalOutput(output);
            stageName = "snapshot";
            Path stage = transaction.staging();
            Path snapshot = stage.resolve("source.xlsx");
            ArtifactFiles.copy(input.toRealPath(), snapshot);
            String sourceHash = Json.hash(snapshot);
            stageName = "workbook";
            WorkbookReader workbook;
            QualityAudit audit;
            try (var raw = Files.newBufferedWriter(stage.resolve("raw_transactions.jsonl"), StandardCharsets.UTF_8);
                 var issues = Files.newBufferedWriter(stage.resolve("issues.jsonl"), StandardCharsets.UTF_8)) {
                audit = new QualityAudit(issues, sourceHash);
                workbook = new WorkbookReader(raw, audit, sourceHash);
                workbook.read(snapshot);
            }
            Files.delete(snapshot);
            stageName = "publication";
            Json.write(stage.resolve("audit.json"), audit.summary(workbook.sheets()));
            Map<String, String> hashes = new LinkedHashMap<>();
            for (String artifact : TransactionalOutput.ARTIFACTS) hashes.put(artifact, Json.hash(stage.resolve(artifact)));
            Object stableParameters = Json.object("command", "ingest", "profile", Profile.VERSION);
            Object manifest = Json.object("schema_version", 1, "tool_version", INGEST_VERSION, "profile", Profile.VERSION,
                    "status", "completed", "data_status", audit.dataStatus(), "date_system", workbook.dateSystem(),
                    "source", Json.object("basename", input.getFileName().toString(), "sha256", sourceHash),
                    "parameters", stableParameters, "parameters_sha256", Json.hashText(Json.encode(stableParameters)),
                    "sheets", workbook.sheets(), "artifacts", hashes);
            Object run = Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                    "finished_at", Instant.now().toString(), "java_version", System.getProperty("java.version"));
            transaction.publish(hashes, manifest, run);
            out.println("Completed: " + audit.dataStatus());
            return audit.hasErrors() ? 2 : 0;
        } catch (Exception failure) {
            Map<String, Object> fatal = Json.object("schema_version", 1, "status", "failed", "code", "INGESTION_FAILED",
                    "stage", stageName,
                    "error_type", failure.getClass().getSimpleName(), "message", DiagnosticFailure.describe(failure),
                    "started_at", started.toString(), "finished_at", Instant.now().toString());
            if (failure instanceof WorkbookFailure workbookFailure) {
                fatal.put("sheet_index", workbookFailure.sheetIndex);
                fatal.put("row_number", workbookFailure.rowNumber);
            }
            try {
                err.println(Json.encode(fatal));
                // The sheet title is useful locally and can contain customer-provided text.
                if (failure instanceof WorkbookFailure workbookFailure) fatal.put("sheet_name", workbookFailure.sheetName);
                if (transaction != null) transaction.failed(fatal);
            } catch (Exception diagnosticFailure) {
                err.println("INGESTION_FAILED: cleanup or failure diagnostics incomplete: " + diagnosticFailure.getClass().getSimpleName());
            }
            return 1;
        }
    }
}
