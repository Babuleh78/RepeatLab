package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Project numeric aggregates only. Reconcile denominators before comparing models. */
final class PurchaseReportMetrics {
    private static final List<String> MEASURES = List.of("average_precision", "roc_auc", "log_loss", "brier_score");
    private static final String INVALID = "Inconsistent report metrics";

    private PurchaseReportMetrics() {}

    static long count(JsonNode node, String key) throws IOException {
        return StrictJson.integer(node.get(key), 0, Long.MAX_VALUE);
    }

    static double number(JsonNode node, double minimum, double maximum) throws IOException {
        require(node != null && node.isNumber(), INVALID);
        double value = node.doubleValue();
        require(Double.isFinite(value) && value >= minimum && value <= maximum, INVALID);
        return value;
    }

    private static void check(JsonNode value, Double expected) throws IOException {
        require(expected == null ? value != null && value.isNull()
                : Math.abs(number(value, -Double.MAX_VALUE, Double.MAX_VALUE) - expected) <= 1e-12, INVALID);
    }

    private static JsonNode measure(JsonNode model, String key) throws IOException {
        if (MEASURES.contains(key)) return model.path("metrics").path(key);
        JsonNode group = model.path("top").path(1);
        StrictJson.integer(group.get("percent"), 10, 10);
        return group.path(key.equals("precision_at_10") ? "precision" : "recall");
    }

    // For a constant score every buyer ties. AP is prevalence whenever a positive exists.
    private static void baseline(JsonNode fold, JsonNode model) throws IOException {
        long rows = count(fold, "validation_rows"), hits = count(fold, "validation_positives");
        long train = count(fold, "train_rows");
        long positives = StrictJson.integer(fold.get("train_positives"), 1, train - 1);
        double p = (double) positives / train;
        double rate = (double) hits / rows;
        check(model.at("/metrics/average_precision/value"), hits == 0 ? null : rate);
        check(model.at("/metrics/roc_auc/value"), hits == 0 || hits == rows ? null : 0.5);
        check(model.at("/metrics/brier_score/value"), rate * (1 - p) * (1 - p) + (1 - rate) * p * p);
        check(model.at("/metrics/log_loss/value"), -rate * Math.log(p) - (1 - rate) * Math.log1p(-p));
    }

    private static void quota(JsonNode model, long rows, long positives, boolean available) throws IOException {
        var top = model.path("top");
        require(top.isArray() && top.size() == 3, INVALID);
        int percent = 5;
        for (var group : top) {
            StrictJson.integer(group.get("percent"), percent, percent);
            long slots = Math.ceilDiv(Math.multiplyExact(rows, (long) percent), 100);
            require(count(group, "quota") == slots && count(group, "selected_count") == (available ? slots : 0), INVALID);
            if (available) {
                long hits = StrictJson.integer(group.get("true_positives"), 0, Math.min(slots, positives));
                require(slots > 0 && slots - hits <= rows - positives, INVALID);
                check(group.at("/precision/value"), (double) hits / slots);
                check(group.at("/recall/value"), positives == 0 ? null : (double) hits / positives);
            } else {
                require(group.path("true_positives").isNull() && group.at("/precision/value").isNull()
                        && group.at("/recall/value").isNull(), INVALID);
            }
            percent *= 2;
        }
    }

    private static Map<String, Object> scores(JsonNode dataset, JsonNode fold, List<String> names) throws IOException {
        var rows = new LinkedHashMap<String, Object>();
        boolean macro = fold == null;
        var models = macro ? dataset.path("macro") : fold.path("models");
        StrictJson.keys(models, names.toArray(String[]::new));
        for (String name : names) {
            var model = models.get(name);
            var metrics = new LinkedHashMap<String, Object>();
            var defined = new LinkedHashMap<String, Long>();
            boolean available = !macro && "ok".equals(StrictJson.text(model.get("status")));
            if (!macro) {
                if (!available) equalText(model, "status", "unavailable");
                long n = count(fold, "validation_rows");
                require(count(model, "prediction_rows") == (available ? n : 0), INVALID);
                quota(model, n, count(fold, "validation_positives"), available);
                if (dataset.has("probability_gains")) {
                    require(available == (n > 0), INVALID);
                    if (available && name.equals("B0")) baseline(fold, model);
                }
            }
            for (String key : List.of("average_precision", "roc_auc", "log_loss", "brier_score",
                    "precision_at_10", "recall_at_10")) {
                var cell = measure(model, key);
                JsonNode value = cell.get(macro ? "mean" : "value");
                require(value != null, INVALID);
                if (macro) {
                    var values = new ArrayList<Double>();
                    for (var date : dataset.get("folds")) {
                        var point = measure(date.path("models").path(name), key).path("value");
                        if (!point.isNull()) values.add(number(point, 0, Double.MAX_VALUE));
                    }
                    require(count(cell, "total_folds") == dataset.get("folds").size()
                            && count(cell, "defined_folds") == values.size(), INVALID);
                    check(value, mean(values));
                    defined.put(key, (long) values.size());
                } else {
                    long y = count(fold, "validation_positives");
                    boolean expected = available && switch (key) {
                        case "average_precision", "recall_at_10" -> y > 0;
                        case "roc_auc" -> y > 0 && y < count(fold, "validation_rows");
                        case "log_loss", "brier_score" -> !name.equals("B1");
                        default -> true;
                    };
                    require(expected == !value.isNull(), INVALID);
                }
                metrics.put(key, value.isNull() ? null : number(value, 0, key.equals("log_loss") ? Double.MAX_VALUE : 1));
            }
            if (macro) metrics.put("defined_folds", defined);
            rows.put(name, metrics);
        }
        return rows;
    }

    private static Double mean(List<Double> values) {
        return values.isEmpty() ? null : values.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    }

    static Map<String, Object> summary(JsonNode dataset, List<String> names) throws IOException {
        return summary(dataset, names, null, null);
    }

    static Map<String, Object> summary(JsonNode dataset, List<String> names, JsonNode outcomes,
                                       JsonNode snapshots) throws IOException {
        JsonNode folds = dataset.path("folds");
        require(folds.isArray() && !folds.isEmpty(), INVALID);
        var dates = new ArrayList<Object>();
        for (var fold : folds) {
            long rows = count(fold, "validation_rows");
            long positives = StrictJson.integer(fold.get("validation_positives"), 0, rows);
            String date = StrictJson.text(fold.get("fold_id"));
            ObservedOrdersArguments.parseBound(date);
            check(fold.get("prevalence"), rows > 0 ? (double) positives / rows : null);
            var row = Json.object("fold_id", date, "train_rows", count(fold, "train_rows"), "validation_rows", rows,
                    "validation_positives", positives, "prevalence", fold.get("prevalence"),
                    "models", scores(dataset, fold, names));
            if (outcomes != null) {
                var audit = outcomes.path(dates.size());
                var snapshot = snapshots.path(dates.size());
                row.put("history_coverage", snapshot.get("history_coverage"));
                row.put("warnings", snapshot.get("warnings"));
                equalText(audit, "snapshot_time", date);
                require(count(audit, "customers") == rows, INVALID);
                Double predicted = prediction(fold.at("/models/B3/reliability_bins"), rows, positives);
                row.put("mean_prediction", predicted);
                row.put("prediction_minus_prevalence", predicted == null ? null : predicted - (double) positives / rows);
                for (String key : List.of("quarantined_history_invoices", "quarantined_target_invoices",
                        "undated_rows", "dated_rows_without_invoice")) row.put(key, count(audit, key));
            }
            dates.add(row);
        }
        boolean calibrated = names.contains("B3_calibrated");
        String reference = calibrated ? "B3" : outcomes == null ? "B2" : "B1";
        var result = Json.object("folds", dates, "macro", scores(dataset, null, names),
                "comparison", comparison(dataset, "comparison", reference, calibrated ? "B3_calibrated" : "B3"));
        if (outcomes != null)
            result.put("probability_gains", comparison(dataset, "probability_gains", "B0", "B3"));
        return result;
    }

    // Weight each bin by its population. An empty audience has no mean prediction.
    static Double prediction(JsonNode bins, long rows, long positives) throws IOException {
        require(bins.isArray() && bins.size() == 10, INVALID);
        double total = 0;
        long seen = 0, hits = 0;
        for (int i = 0; i < 10; i++) {
            var bin = bins.get(i);
            check(bin.get("lower"), i / 10.0);
            check(bin.get("upper"), (i + 1) / 10.0);
            long n = StrictJson.integer(bin.get("rows"), 0, rows - seen);
            long y = StrictJson.integer(bin.get("positives"), 0, n);
            check(bin.get("event_rate"), n == 0 ? null : (double) y / n);
            if (n == 0) check(bin.get("mean_prediction"), null);
            else total += number(bin.get("mean_prediction"), i / 10.0 - 1e-14, (i + 1) / 10.0 + 1e-14) * n;
            seen += n;
            hits = Math.addExact(hits, y);
        }
        require(seen == rows && hits == positives, "Inconsistent calibration counts");
        return rows == 0 ? null : total / rows;
    }

    private static Map<String, Object> comparison(JsonNode dataset, String field, String reference,
                                                   String candidate) throws IOException {
        var source = dataset.path(field);
        equalText(source, "reference", reference);
        equalText(source, "candidate", candidate);
        var dates = new ArrayList<String>();
        var main = new ArrayList<Double>();
        var brier = new ArrayList<Double>();
        boolean ranking = source.has("mean_delta_ap");
        require(ranking == (reference.equals("B1") || reference.equals("B2")), INVALID);
        for (var fold : dataset.path("folds")) {
            var before = fold.path("models").path(reference).path("metrics");
            var after = fold.path("models").path(candidate).path("metrics");
            String metric = ranking ? "average_precision" : "log_loss";
            var a = before.path(metric).path("value");
            var b = after.path(metric).path("value");
            if (a.isNull() || b.isNull()) continue;
            dates.add(StrictJson.text(fold.get("fold_id")));
            main.add(ranking ? b.doubleValue() - a.doubleValue() : a.doubleValue() - b.doubleValue());
            if (!ranking) brier.add(before.at("/brier_score/value").doubleValue()
                    - after.at("/brier_score/value").doubleValue());
        }
        require(count(source, "total_dates") == dataset.get("folds").size()
                && StrictJson.parse(Json.encode(dates)).equals(source.get("comparable_dates")), INVALID);
        String key = ranking ? "mean_delta_ap" : "mean_log_loss_gain";
        check(source.get(key), mean(main));
        var result = Json.object("candidate", candidate, "reference", reference,
                "comparable_dates", dates, key, source.get(key));
        if (!ranking) {
            check(source.get("mean_brier_gain"), mean(brier));
            result.put("mean_brier_gain", source.get("mean_brier_gain"));
        }
        if (field.equals("comparison")) {
            var interval = source.path("bootstrap");
            equalText(interval, "unit", "customer");
            equalText(interval, "method", "paired_percentile");
            check(interval.get("confidence_level"), 0.95);
            long defined = StrictJson.integer(interval.get("defined"), 0, 2000);
            require(count(interval, "requested") == 2000 && count(interval, "seed") == 42
                    && count(interval, "minimum_defined") == 1900, INVALID);
            require(count(interval, "undefined") == 2000 - defined && (!dates.isEmpty() || defined == 0), INVALID);
            if (defined >= 1900) {
                double bound = ranking ? 1 : Double.MAX_VALUE;
                double lower = number(interval.get("lower"), -bound, bound);
                number(interval.get("upper"), lower, bound);
            } else {
                check(interval.get("lower"), null);
                check(interval.get("upper"), null);
            }
            result.put("lower", interval.get("lower"));
            result.put("upper", interval.get("upper"));
            for (String name : List.of("defined", "requested", "customers"))
                result.put(name, count(interval, name));
        }
        return result;
    }
}
