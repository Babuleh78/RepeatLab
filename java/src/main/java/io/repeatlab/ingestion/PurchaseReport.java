package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.PurchaseReportMetrics.count;
import static io.repeatlab.ingestion.PurchaseReportMetrics.number;
import static io.repeatlab.ingestion.PurchaseReportMetrics.summary;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Only verified identifiers, dates and aggregates enter the two report formats. */
final class PurchaseReport {
    private static final Map<String, Set<String>> GROUPS = Map.of(
            "orders", Set.of("one", "multiple", "unknown"),
            "activity", Set.of("recent_only", "earlier", "unknown"),
            "spend", Set.of("regular", "large", "unknown"));

    private PurchaseReport() {}

    static JsonNode build(PurchaseReportInputs runs) throws IOException {
        var card = runs.document("analytics", "data_card.json");
        var panel = runs.manifest("input");
        var training = runs.manifest("model");
        var holdout = runs.manifest("holdout");
        var decisions = new ArrayList<Object>();
        for (var entry : runs.document("experiments", "experiments.json").get("experiments"))
            decisions.add(Json.object("id", entry.get("id"), "decision", entry.get("decision")));

        var development = summary(runs.document("boosting", "metrics.json"), List.of("B0", "B1", "B2", "B3"));
        development.put("snapshot_count", panel.at("/calendar/snapshot_times").size());
        var calibration = summary(runs.document("calibration", "metrics.json"), List.of("B3", "B3_calibrated"));
        calibration.put("calibration_time", runs.manifest("calibration").get("calibration_time"));
        var result = summary(runs.document("holdout", "metrics.json"), List.of("B0", "B1", "B3"),
                holdout.get("outcomes"), runs.manifest("frozen").get("snapshots"));
        result.put("observed_until", holdout.get("observed_until"));
        var model = Json.object("model", "B3", "calibrated", false, "training_cutoff", training.get("training_cutoff"),
                "freeze_time", training.get("freeze_time"), "training_snapshots", count(training, "training_snapshots"),
                "training_rows", count(training, "training_rows"), "training_positives", count(training, "training_positives"));
        var data = Json.object("schema", "repeatlab-purchase-report", "schema_version", 1,
                "source_kind", card.get("source_kind"), "data_status", runs.dataStatus(), "data_card", dataCard(card),
                "horizon_days", panel.get("horizon_days"), "lookback_days", panel.get("lookback_days"),
                "development", development, "calibration", calibration, "experiments", decisions,
                "segments", segments(runs.document("segments", "segments.json")), "training", model,
                "holdout", result, "resources", resources(runs));
        return StrictJson.parse(Json.encode(data));
    }

    private static Object dataCard(JsonNode card) throws IOException {
        var source = card.path("counts");
        var counts = new LinkedHashMap<String, Long>();
        for (String key : List.of("source_data_rows", "before_period_rows", "in_period_rows", "after_period_rows",
                "undated_rows", "quarantined_rows", "missing_customer_rows", "possible_duplicate_excess_product_rows",
                "sale_orders", "cancellation_orders", "product_rows", "service_rows"))
            counts.put(key, count(source, key));
        long period = counts.get("in_period_rows");
        long products = counts.get("product_rows");
        require(Math.addExact(Math.addExact(period, counts.get("undated_rows")),
                        Math.addExact(counts.get("before_period_rows"), counts.get("after_period_rows")))
                        == counts.get("source_data_rows")
                && Math.addExact(products, Math.addExact(counts.get("quarantined_rows"), counts.get("service_rows"))) == period
                && counts.get("possible_duplicate_excess_product_rows") <= products
                && counts.get("missing_customer_rows") <= period
                && Math.addExact(counts.get("sale_orders"), counts.get("cancellation_orders")) <= products,
                "Inconsistent data card counts");
        return Json.object("counts", counts, "retrieved_on", card.get("retrieved_on"),
                "observed_from", card.get("observed_from"), "observed_until", card.get("observed_until"),
                "service_code_count", count(card, "service_code_count"));
    }

    private static Object segments(JsonNode segments) throws IOException {
        String threshold = StrictJson.nullableText(segments.get("large_threshold"));
        require(count(segments, "reference_rows") == 0 ? threshold == null
                : threshold != null && threshold.length() <= 40 && threshold.matches("[0-9]+([.][0-9]+)?"),
                "Invalid reference threshold");
        var groups = new ArrayList<Object>();
        for (var fold : segments.get("folds")) {
            var entries = fold.path("groups");
            require(entries.isArray() && entries.size() == 9, "Incomplete segment list");
            for (var dimension : List.of("orders", "activity", "spend")) {
                var seen = new HashSet<String>();
                long total = 0, positives = 0;
                for (var group : entries) {
                    if (!dimension.equals(group.path("dimension").textValue())) continue;
                    String segment = StrictJson.text(group.get("segment"));
                    require(seen.add(segment), "Duplicate segment");
                    long n = count(group, "rows");
                    long y = StrictJson.integer(group.get("positives"), 0, n);
                    total = Math.addExact(total, n);
                    positives = Math.addExact(positives, y);
                    boolean enough = !segment.equals("unknown") && n >= 100 && y >= 10 && n - y >= 10;
                    equalText(group, "status", enough ? "ok" : "insufficient_data");
                    StrictJson.keys(group.get("boosting"), enough ? new String[]{"B0", "B1", "B2", "B3"} : new String[0]);
                    StrictJson.keys(group.get("calibration"), enough ? new String[]{"B3", "B3_calibrated"} : new String[0]);
                    var b3 = group.at("/boosting/B3");
                    groups.add(Json.object("fold_id", fold.get("fold_id"), "dimension", dimension,
                            "segment", segment, "rows", n, "positives", y, "status", group.get("status"),
                            "average_precision", enough ? number(b3.at("/metrics/average_precision/value"), 0, 1) : null,
                            "mean_prediction", enough ? number(b3.get("mean_probability"), 0, 1) : null));
                }
                require(seen.equals(GROUPS.get(dimension)) && total == count(fold, "validation_rows")
                        && positives == count(fold, "validation_positives"), "Inconsistent segment counts");
            }
        }
        return Json.object("reference_time", segments.get("reference_time"), "large_threshold", threshold, "groups", groups);
    }

    private static List<Object> resources(PurchaseReportInputs runs) throws IOException {
        var result = new ArrayList<>();
        for (String role : PurchaseReportCommand.STAGES) {
            var run = runs.run(role);
            var cost = run.path("resources");
            var elapsed = Duration.between(Instant.parse(run.get("started_at").textValue()),
                    Instant.parse(run.get("finished_at").textValue()));
            var item = Json.object("stage", role, "elapsed_seconds", elapsed.getSeconds() + elapsed.getNano() * 1e-9,
                    "worker_peak_rss_bytes", null, "java_peak_bytes", null);
            if (Set.of("boosting", "calibration", "model", "holdout").contains(role)) {
                JsonNode memory = (role.equals("holdout") ? run : cost).get("worker_peak_rss_bytes");
                item.put("worker_peak_rss_bytes", StrictJson.integer(memory, 1, Long.MAX_VALUE));
            }
            if (role.equals("model")) item.put("fit_seconds", seconds(cost.get("fit_seconds")));
            if (role.equals("calibration")) {
                item.put("fit_seconds", seconds(cost.get("base_fit_seconds")) + seconds(cost.get("calibration_fit_seconds")));
                item.put("predict_seconds", seconds(cost.get("predict_seconds")));
            }
            if (role.equals("boosting")) {
                var dates = runs.manifest("input").at("/calendar/validation_times");
                var folds = cost.path("folds");
                require(folds.isArray() && folds.size() == dates.size(), "Missing fold resources");
                double b2 = 0, b3 = 0;
                for (int i = 0; i < dates.size(); i++) {
                    var fold = folds.get(i);
                    equalText(fold, "fold_id", dates.get(i).textValue());
                    b2 += seconds(fold.at("/fit_predict_seconds/B2"));
                    b3 += seconds(fold.at("/fit_predict_seconds/B3"));
                }
                item.put("b2_fit_predict_seconds", b2);
                item.put("b3_fit_predict_seconds", b3);
            }
            result.add(item);
        }
        return result;
    }

    private static double seconds(JsonNode node) throws IOException {
        return number(node, 0, Long.MAX_VALUE);
    }
}
