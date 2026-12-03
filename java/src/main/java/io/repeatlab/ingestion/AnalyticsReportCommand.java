package io.repeatlab.ingestion;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class AnalyticsReportCommand {
    private static final Set<String> OPTIONS = Set.of("--input", "--config", "--observed-from",
            "--observed-until", "--source", "--retrieved-on", "--output");
    private static final List<String> ARTIFACTS = List.of("report.html", "data_card.json");
    private static final String VERSION = "report-v1";

    private AnalyticsReportCommand() {}

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length != 1 + 2 * OPTIONS.size()) return 64;
        Map<String, String> options = new HashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if (!OPTIONS.contains(args[i]) || args[i + 1].isBlank()
                    || options.putIfAbsent(args[i], args[i + 1]) != null) return 64;
        }
        LocalDateTime from, until;
        LocalDate retrieved;
        Path input, output, config;
        String source = options.get("--source");
        if (!Set.of("synthetic", "uci-online-retail-ii").contains(source)) return 64;
        try {
            from = ObservedOrdersArguments.parseBound(options.get("--observed-from"));
            until = ObservedOrdersArguments.parseBound(options.get("--observed-until"));
            retrieved = LocalDate.parse(options.get("--retrieved-on"));
            if (!from.isBefore(until) || retrieved.getYear() < 1 || retrieved.getYear() > 9999
                    || !retrieved.toString().equals(options.get("--retrieved-on"))) return 64;
            input = Path.of(options.get("--input"));
            config = Path.of(options.get("--config"));
            output = Path.of(options.get("--output"));
        } catch (DateTimeParseException | InvalidPathException invalid) { return 64; }

        Instant started = Instant.now();
        TransactionalOutput transaction = null;
        String phase = "output_reservation";
        try {
            output = ObservedOrdersArguments.resolveOutput(output);
            input = ObservedOrdersArguments.resolveSource(input, output, "raw");
            config = ObservedOrdersArguments.resolveSource(config, output, "config");
            transaction = new TransactionalOutput(output);
            Path stage = transaction.staging();
            phase = "config";
            CleaningPolicy policy = CleaningPolicy.read(config);
            phase = "raw_validation";
            RawDataset raw = new RawDataset(input, stage);
            phase = "history";
            ReportHistory history = ReportHistory.read(raw, policy, from, until);
            String lower = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(from);
            String upper = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(until);
            var card = Json.object("schema", "repeatlab-report-data-card", "schema_version", 1,
                    "report_version", VERSION, "source_kind", source, "source", sourceInfo(source),
                    "source_sha256", raw.sourceHash, "retrieved_on", retrieved.toString(),
                    "workbook", raw.reportProfile(), "observed_from", lower, "observed_until", upper,
                    "counts", history.audit(), "cleaning_policy", CleaningPolicy.VERSION,
                    "service_code_count", policy.serviceCodeCount(), "config_sha256", policy.hash(),
                    "scope", "Event time in [observed_from, observed_until), before invoice validation",
                    "row_policy", "Retain possible duplicate lines. Quarantine invalid rows and every line of an affected invoice. Check invoice customer, operation and exact event time before excluding configured service codes.",
                    "duplicate_measure", "Among included product lines, count each line after the first with the same invoice, stock, integer quantity and numerically equal price. All lines contribute to totals.",
                    "sale_policy", "Positive quantity and price, valid product code, no cancellation prefix. Record negative-quantity cancellations with a cancellation prefix and positive unit price separately.",
                    "time_policy", "Source-local times, without an assumed zone. Select using the exact event time. The order ledger stores microseconds rounded down.",
                    "money_policy", "Sum exact quantity times unit price. DuckDB aggregates require an exact DECIMAL representation with up to 38 digits.",
                    "customer_policy", "Anonymous orders contribute to store totals. Customer measures use identified buyers.",
                    "observation_limits", "First observed purchases may follow earlier purchases. Repeat rates require complete follow-up.");
            raw.releaseSnapshot();
            phase = "sql";
            var monthly = SqlAnalytics.run(history.orders(), stage);
            var cohorts = CohortAnalytics.run(history.orders(), from, until, stage);
            var profile = SalesProfileAnalytics.concentration(history.orders(), stage);
            Map<String, String> queries = new LinkedHashMap<>(monthly.sqlHashes());
            queries.putAll(cohorts.sqlHashes());
            queries.putAll(profile.sqlHashes());
            phase = "report";
            ReportHtml.write(stage, from, until, card);
            Json.write(stage.resolve("data_card.json"), card);
            phase = "publication";
            Map<String, String> hashes = new LinkedHashMap<>();
            for (String file : ARTIFACTS) hashes.put(file, Json.hash(stage.resolve(file)));
            boolean quarantined = ((Number) history.audit().get("quarantined_rows")).longValue() > 0
                    || ((Number) history.audit().get("undated_rows")).longValue() > 0;
            var manifest = Json.object("schema", "repeatlab-analytics-report", "schema_version", 1,
                    "report_version", VERSION, "status", "completed", "data_status", quarantined ? "quarantined" : "ok",
                    "input", raw.provenance(), "source_kind", source, "retrieved_on", retrieved.toString(),
                    "config_sha256", policy.hash(), "observed_from", lower, "observed_until", upper,
                    "engine", Json.object("name", "DuckDB", "version", monthly.engine()), "decimal_scale", monthly.scale(),
                    "counts", history.audit(), "sql_sha256", queries, "artifacts", hashes);
            transaction.publish(ARTIFACTS, hashes, manifest,
                    Json.object("schema_version", 1, "status", "execution_finished", "started_at", started.toString(),
                            "finished_at", Instant.now().toString()));
            out.println("Completed: analytics report");
            return quarantined ? 2 : 0;
        } catch (Exception | LinkageError failure) {
            var fatal = Json.object("schema_version", 1, "status", "failed", "code", "ANALYTICS_REPORT_FAILED",
                    "stage", phase, "error_type", failure.getClass().getSimpleName(),
                    "message", DiagnosticFailure.describe(failure));
            try {
                err.println(Json.encode(fatal));
                if (transaction != null) transaction.failed(fatal);
            } catch (IOException diagnosticFailure) {
                err.println("ANALYTICS_REPORT_FAILED: cleanup or failure diagnostics incomplete");
            }
            return 1;
        }
    }

    private static Map<String, Object> sourceInfo(String source) {
        if (source.equals("synthetic"))
            return Json.object("title", "Synthetic workbook", "attribution", "operator declaration");
        return Json.object("title", "Online Retail II", "author", "Daqing Chen",
                "publisher", "UCI Machine Learning Repository", "doi", "10.24432/C5CG6D",
                "url", "https://archive.ics.uci.edu/dataset/502/online+retail+ii",
                "license", "CC BY 4.0", "currency", "GBP", "attribution", "operator declaration");
    }
}
