package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;

/** Offline report. Only checked dates, numbers and static text are rendered. */
final class HoldoutReport {
    private static final List<String> MODELS = List.of("B3", "B1", "B0");
    private static final List<String> METRICS = List.of("average_precision", "roc_auc", "log_loss", "brier_score");
    private static final String HEAD = """
            <!doctype html><html lang="ru"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
            <title>RepeatLab · Финальная проверка</title>
            <style>
            *{box-sizing:border-box}body{margin:auto;padding:2rem 4%;max-width:1120px;color:#192f45;background:#f6f7f5;
            font:16px/1.5 system-ui,sans-serif;font-variant-numeric:tabular-nums}h1{font-size:clamp(2rem,4vw,3rem);
            letter-spacing:-.04em;line-height:1.12;margin:.6rem 0}h2{margin:2rem 0 .6rem}small,figcaption{color:#415772}
            header{border-top:5px solid #176a65;padding-top:1rem}strong{color:#096158}
            section{overflow:auto;background:white;border-radius:10px}table{width:100%;border-collapse:collapse;
            text-align:right;white-space:nowrap}th,td{padding:.55rem .55rem;font-size:.92rem;border-bottom:1px solid #dae1e3}
            th:first-child,td:first-child{text-align:left}thead{background:#193248;color:white}
            .primary{background:#e2f3ed}.notice{padding:.65rem;background:#fff0d1;border-left:4px solid #ad6119}
            .grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(225px,1fr));gap:1rem}
            figure,article{margin:0;background:white;border-radius:10px;padding:1rem}article b{display:block;
            font-size:1.6rem;color:#095c54}svg{width:100%;max-height:270px;display:block}svg text{font-size:12px;fill:#415772}
            @media screen and (max-width:980px){
            thead{display:none}tbody,table,tr,th{display:block}tr{padding:.5rem}th{color:#095c54}
            td{display:flex;justify-content:space-between;white-space:normal;gap:.5rem}
            td:before{content:attr(data-label);text-align:left;color:#415772}}
            @media print{body{padding:0;font-size:10pt}section,figure,article{break-inside:avoid}h2{break-after:avoid}
            thead{color:#192f45}th,td{padding:.2rem;font-size:8pt;white-space:normal}.grid{grid-template-columns:repeat(3,1fr)}}
            </style><main><header><strong>RepeatLab · Финальная проверка</strong>
            <h1>Повторная покупка за 30 дней</h1>
            <p>B3 — зафиксированный бустинг. B1 упорядочивает покупателей по давности заказа.
            B0 даёт всем долю положительных исходов в обучении.</p></header>
            """;

    private HoldoutReport() {}

    static void write(Path path, JsonNode metrics, FrozenBatch batch, String status) throws IOException {
        var frozen = batch.manifest();
        StrictJson.keys(metrics, "schema", "schema_version", "sklearn_version", "model_version", "folds", "macro",
                "paired_ap", "comparison", "probability_gains");
        StrictJson.version(metrics);
        equalText(metrics, "schema", "repeatlab-holdout-metrics");
        equalText(metrics, "model_version", frozen.get("model_version").textValue());
        equalText(metrics, "sklearn_version", "1.9.1");
        JsonNode folds = metrics.get("folds");
        require(folds.isArray() && folds.size() == 3, "Missing holdout metrics");
        var dates = batch.calendar().stamps();
        for (int i = 0; i < folds.size(); i++) {
            var fold = folds.get(i);
            equalText(fold, "fold_id", dates.get(i));
            long n = OrdersDataset.count(frozen.get("snapshots").get(i), "customers");
            StrictJson.integer(fold.get("validation_rows"), n, n);
            StrictJson.integer(fold.get("validation_positives"), 0, n);
            for (String field : List.of("rows", "positives")) {
                long expected = OrdersDataset.count(frozen, "training_" + field);
                StrictJson.integer(fold.get("train_" + field), expected, expected);
            }
            StrictJson.keys(fold.get("models"), "B0", "B1", "B3");
            for (var model : MODELS)
                StrictJson.integer(fold.get("models").get(model).get("prediction_rows"), n, n);
        }
        var html = new StringBuilder(HEAD);
        html.append("<p>Модель зафиксирована ").append(date(frozen.get("freeze_time")))
                .append(". На каждую дату отобраны покупатели с известным ID и покупкой за предыдущие 180 дней.</p>");
        if (status.equals("quarantined"))
            html.append("<p class=notice>В исходных данных или обучении есть карантин. Подробности в паспортах запусков.</p>");
        for (var snap : frozen.get("snapshots")) {
            if (snap.get("history_coverage").size() < 4)
                html.append("<p class=notice>Неполная история на ").append(date(snap.get("snapshot_time")))
                        .append(". Полные окна в днях — ").append(snap.get("history_coverage")).append(".</p>");
        }
        comparisons(html, metrics);
        html.append("<h2>Средние по датам</h2>");
        table(html, metrics.get("macro"), true);
        html.append("<p>Даты имеют одинаковый вес. Если доступны не все три даты, в скобках указано их число. ")
                .append("Для B1 ошибки вероятностей неприменимы. Причины пропусков записаны в metrics.json.</p>");
        html.append("<h2>Калибровка B3</h2><p>По горизонтали — средняя вероятность, по вертикали — ")
                .append("доля повторных покупок. Каждая точка соответствует непустому интервалу шириной 0,1. ")
                .append("На диагонали прогноз совпадает с наблюдаемой долей.</p><div class=grid>");
        for (var fold : folds) calibration(html, fold);
        html.append("</div><h2>Результаты по датам</h2>");
        for (var fold : folds) {
            html.append("<h3>").append(date(fold.get("fold_id"))).append("</h3><p>Повторные покупки совершили ")
                    .append(fold.get("validation_positives")).append(" из ").append(fold.get("validation_rows"))
                    .append(" покупателей. Доля — ").append(value(fold.get("prevalence"))).append(".</p>");
            table(html, fold.get("models"), false);
        }
        html.append("<p>AP — Average Precision. Для верхних 5, 10 и 20% покупателей показаны Precision и Recall. ")
                .append("Квота округлена вверх, ничьи разрешены стабильным хешем ID.</p>")
                .append("<small>Результаты описывают наблюдаемые покупки. По ним нельзя судить об эффекте рассылки ")
                .append("или о доходе от неё. Модель не переобучалась и не выбиралась по этим датам.</small></main></html>");
        Files.writeString(path, html, StandardOpenOption.CREATE_NEW);
    }

    private static void comparisons(StringBuilder html, JsonNode metrics) throws IOException {
        JsonNode ap = metrics.get("comparison"), gains = metrics.get("probability_gains");
        equalText(ap, "reference", "B1");
        equalText(gains, "reference", "B0");
        for (var comparison : List.of(ap, gains)) {
            equalText(comparison, "candidate", "B3");
            StrictJson.integer(comparison.get("total_dates"), 3, 3);
            require(comparison.get("comparable_dates").isArray(), "Missing comparable dates");
        }
        JsonNode interval = ap.get("bootstrap");
        html.append("<div class=grid><article>Разница AP · B3 − B1<b>").append(value(ap.get("mean_delta_ap")))
                .append("</b><small>");
        if (interval.get("lower").isNull() && interval.get("upper").isNull()) {
            html.append("Для 95%-го интервала недостаточно данных");
        } else {
            html.append("95%-й интервал от ").append(value(interval.get("lower"))).append(" до ")
                    .append(value(interval.get("upper")));
        }
        html.append("<br>Дат в сравнении — ").append(ap.get("comparable_dates").size()).append("</small></article>");
        for (var metric : List.of("log_loss", "brier")) {
            html.append("<article>").append(metric.equals("brier") ? "Brier score" : "Log loss")
                    .append(" · B0 − B3<b>").append(value(gains.get("mean_" + metric + "_gain")))
                    .append("</b><small>Дат в сравнении — ").append(gains.get("comparable_dates").size())
                    .append("</small></article>");
        }
        html.append("</div><p>Положительная разница означает преимущество B3. Парный бутстрэп сохраняет ")
                .append("все даты каждого покупателя вместе. Интервал относится к этим периодам и не гарантирует ")
                .append("тот же результат в будущем.</p>");
    }

    private static void table(StringBuilder html, JsonNode models, boolean mean) throws IOException {
        StrictJson.keys(models, "B0", "B1", "B3");
        html.append("<section><table><thead><tr><th>Модель</th><th>AP</th><th>ROC AUC</th><th>Log loss</th>")
                .append("<th>Brier</th><th>P / R · 5%</th><th>P / R · 10%</th><th>P / R · 20%</th></tr></thead><tbody>");
        for (String key : MODELS) {
            var model = models.get(key);
            html.append(key.equals("B3") ? "<tr class=primary>" : "<tr>").append("<th>").append(key).append("</th>");
            for (String metric : METRICS) {
                String label = switch (metric) {
                    case "average_precision" -> "AP";
                    case "roc_auc" -> "ROC AUC";
                    case "log_loss" -> "Log loss";
                    default -> "Brier";
                };
                html.append("<td data-label='").append(label).append("'>")
                        .append(metric(model.get("metrics").get(metric), mean)).append("</td>");
            }
            var top = model.get("top");
            require(top.isArray() && top.size() == 3, "Missing quota results");
            int quota = 5;
            for (var group : top) {
                StrictJson.integer(group.get("percent"), quota, quota);
                html.append("<td data-label='P / R · ").append(quota).append("%'>")
                        .append(metric(group.get("precision"), mean)).append(" / ")
                        .append(metric(group.get("recall"), mean)).append("</td>");
                quota *= 2;
            }
            html.append("</tr>");
        }
        html.append("</tbody></table></section>");
    }

    private static String metric(JsonNode metric, boolean mean) throws IOException {
        if (!mean) return value(metric.get("value"));
        long defined = StrictJson.integer(metric.get("defined_folds"), 0, 3);
        StrictJson.integer(metric.get("total_folds"), 3, 3);
        return value(metric.get("mean")) + (defined == 3 ? "" : " (" + defined + ")");
    }

    private static void calibration(StringBuilder html, JsonNode fold) throws IOException {
        var bins = fold.at("/models/B3/reliability_bins");
        require(bins.isArray() && bins.size() == 10, "Invalid calibration bins");
        html.append("<figure><figcaption>").append(date(fold.get("fold_id")))
                .append("</figcaption><svg viewBox='0 0 230 225' role='img' aria-label='Калибровка B3'>")
                .append("<path d='M25 10V200H215' stroke='#58738c' fill='none'/>")
                .append("<path d='M25 200L215 10' stroke='#7895a8' stroke-dasharray='4 4'/>")
                .append("<text x='8' y='16'>1</text><text x='9' y='204'>0</text><text x='210' y='217'>1</text>");
        long total = 0, positives = 0;
        for (var bin : bins) {
            long rows = OrdersDataset.count(bin, "rows");
            total = Math.addExact(total, rows);
            positives = Math.addExact(positives, StrictJson.integer(bin.get("positives"), 0, rows));
            if (rows == 0) continue;
            double x = numeric(bin.get("mean_prediction")), y = numeric(bin.get("event_rate"));
            require(x >= 0 && x <= 1 && y >= 0 && y <= 1, "Invalid calibration point");
            html.append("<circle r='4' fill='#096158' cx='").append(25 + 190 * x).append("' cy='")
                    .append(200 - 190 * y).append("'><title>").append(rows).append(" чел. · ")
                    .append(value(bin.get("mean_prediction"))).append(" → ").append(value(bin.get("event_rate")))
                    .append("</title></circle>");
        }
        require(total == fold.get("validation_rows").longValue()
                && positives == fold.get("validation_positives").longValue(), "Calibration counts disagree");
        html.append("</svg></figure>");
    }

    private static String date(JsonNode value) throws IOException {
        var time = HoldoutCalendar.time(value);
        String day = time.toLocalDate().format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.uuuu"));
        return "<time datetime='" + value.textValue() + "'>" + day + " " + time.toLocalTime() + "</time>";
    }

    private static double numeric(JsonNode value) throws IOException {
        require(value != null && value.isNumber() && Double.isFinite(value.doubleValue()), "Invalid metric");
        return value.doubleValue();
    }

    private static String value(JsonNode value) throws IOException {
        return value != null && value.isNull() ? "—" : String.format(Locale.ROOT, "%.5f", numeric(value));
    }
}
