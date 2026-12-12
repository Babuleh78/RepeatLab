package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Offline summary of the two training schedules. Only aggregate values reach the page. */
final class SegmentReport {
    private static final Map<String, String> LABELS = Map.of(
            "orders/one", "Один заказ", "orders/multiple", "Несколько заказов",
            "activity/recent_only", "Только последние 90 дней", "activity/earlier", "Есть более ранние покупки",
            "spend/regular", "Обычная сумма", "spend/large", "Крупная сумма",
            "orders/unknown", "Заказы · нет данных", "activity/unknown", "Активность · нет данных",
            "spend/unknown", "Сумма · нет данных");
    private static final List<String> EXPANDING = List.of("B0", "B1", "B2", "B3");
    private static final List<String> FROZEN = List.of("B3", "B3_calibrated");
    private static final Locale RU = Locale.forLanguageTag("ru");

    private SegmentReport() {}

    static void write(Path path, JsonNode metrics, DevelopmentCalendar calendar, String reference) throws IOException {
        StrictJson.keys(metrics, "schema", "schema_version", "reference_time", "reference_rows", "large_threshold",
                "minimum_rows", "minimum_class", "folds", "macro");
        StrictJson.version(metrics);
        OrdersDataset.equalText(metrics, "schema", "repeatlab-segment-metrics");
        OrdersDataset.equalText(metrics, "reference_time", reference);
        StrictJson.integer(metrics.get("minimum_rows"), 100, 100);
        StrictJson.integer(metrics.get("minimum_class"), 10, 10);
        long count = size(metrics, "reference_rows");
        String threshold = StrictJson.nullableText(metrics.get("large_threshold"));
        StrictJson.require(count == 0 ? threshold == null
                        : threshold != null && threshold.length() <= 40 && threshold.matches("[0-9]+([.][0-9]+)?"),
                "Invalid reference threshold");
        var dates = calendar.validations();
        JsonNode folds = metrics.get("folds");
        StrictJson.require(folds.isArray() && folds.size() == dates.size(), "Invalid segment dates");
        var html = new StringBuilder(HEADER);
        html.append("<p>Граница крупных сумм на ").append(date(ObservedOrdersArguments.parseBound(reference)))
                .append(" · <b>").append(threshold == null ? "нет данных" : threshold.replace('.', ','))
                .append("</b> · ").append(count).append(" наблюдений. В крупную группу входят суммы от 90-го перцентиля включительно.</p>")
                .append("<nav><a href='#summary'>Средние</a>");
        for (int i = 0; i < dates.size(); i++)
            html.append("<a href='#date-").append(i).append("'>").append(date(dates.get(i))).append("</a>");
        html.append("</nav><section id='summary'><h2>Средние по датам</h2>")
                .append("<p>Каждая дата имеет равный вес. Дробь рядом с числом показывает неполное покрытие дат. ")
                .append("Прочерк означает, что показатель недоступен.</p>");
        tables(html, metrics.get("macro"), true);
        html.append("</section>");
        for (int i = 0; i < dates.size(); i++) {
            JsonNode fold = folds.get(i);
            OrdersDataset.equalText(fold, "fold_id", DevelopmentCalendar.format(dates.get(i)));
            verifyCounts(fold);
            html.append("<section id='date-").append(i).append("'><h2>").append(date(dates.get(i))).append("</h2>")
                    .append("<p>Купили ").append(size(fold, "validation_positives")).append(" из ")
                    .append(size(fold, "validation_rows")).append(" покупателей.</p>");
            tables(html, fold.get("groups"), false);
            html.append("</section>");
        }
        html.append("<footer>Показатели описывают покупки в течение 30 дней. ")
                .append("Для каждого разреза один покупатель входит ровно в одну группу на дату.</footer>");
        Files.writeString(path, html, StandardOpenOption.CREATE_NEW);
    }

    private static void verifyCounts(JsonNode fold) throws IOException {
        long rows = size(fold, "validation_rows"), positives = size(fold, "validation_positives");
        for (String dimension : List.of("orders", "activity", "spend")) {
            long total = 0, hits = 0;
            for (var group : fold.path("groups")) {
                if (!dimension.equals(group.path("dimension").textValue())) continue;
                long n = size(group, "rows");
                long y = StrictJson.integer(group.get("positives"), 0, n);
                boolean enough = n >= 100 && y >= 10 && n - y >= 10 && !"unknown".equals(group.path("segment").textValue());
                OrdersDataset.equalText(group, "status", enough ? "ok" : "insufficient_data");
                StrictJson.keys(group.get("boosting"), enough ? EXPANDING.toArray(String[]::new) : new String[0]);
                StrictJson.keys(group.get("calibration"), enough ? FROZEN.toArray(String[]::new) : new String[0]);
                total += n;
                hits += y;
            }
            StrictJson.require(total == rows && hits == positives, "Segment counts do not reconcile");
        }
    }

    private static void tables(StringBuilder html, JsonNode groups, boolean macro) throws IOException {
        StrictJson.require(groups != null && groups.isArray(), "Missing segment groups");
        var seen = new HashSet<String>();
        String heading = "<tr><th>Группа</th>" + (macro ? "" : "<th>Купили / всего</th>") + "<th>Факт</th>";
        var ranking = new StringBuilder(heading + "<th>B0</th><th>B1</th><th>B2</th><th>B3</th></tr>");
        var calibration = new StringBuilder(heading + "<th>Прогноз B3</th><th>С поправкой</th>"
                + "<th>Log loss B3</th><th>С поправкой</th><th>Brier B3</th><th>С поправкой</th></tr>");
        var details = new StringBuilder();
        for (var group : groups) {
            String key = StrictJson.text(group.get("dimension")) + "/" + StrictJson.text(group.get("segment"));
            String name = LABELS.get(key);
            StrictJson.require(name != null && seen.add(key), "Invalid or duplicate segment");
            if (macro && key.endsWith("/unknown")) continue;
            String row = "<tr><th>" + name + "</th>";
            if (macro) row += cell(group.get("prevalence"), true, true);
            else {
                long rows = size(group, "rows"), positives = size(group, "positives");
                if (rows == 0 && key.endsWith("/unknown")) continue;
                row += "<td>" + positives + " / " + rows + "</td>";
                if (group.get("status").textValue().equals("insufficient_data")) {
                    String message = switch (StrictJson.text(group.get("reason"))) {
                        case "too_few_rows" -> "Менее 100 покупателей";
                        case "too_few_positives" -> "Купили менее 10 покупателей";
                        case "too_few_negatives" -> "Менее 10 покупателей без покупки";
                        case "incomplete_window" -> "Неполное окно наблюдения";
                        case "missing_reference" -> "Нет денежной границы";
                        default -> throw new DiagnosticFailure("Unknown segment exclusion");
                    };
                    ranking.append(row).append("<td colspan='5'>").append(message).append("</td></tr>");
                    calibration.append(row).append("<td colspan='7'>").append(message).append("</td></tr>");
                    continue;
                }
                row += "<td>" + percent((double) positives / rows) + "</td>";
            }
            ranking.append(row);
            for (String nameId : EXPANDING)
                ranking.append(cell(group.path("boosting").path(nameId).path("metrics").get("average_precision"), macro, false));
            ranking.append("</tr>");
            calibration.append(row);
            JsonNode frozen = group.path("calibration");
            for (String model : FROZEN) calibration.append(cell(frozen.path(model).get("mean_probability"), macro, true));
            for (String metric : List.of("log_loss", "brier_score"))
                for (String model : FROZEN) calibration.append(cell(frozen.path(model).path("metrics").get(metric), macro, false));
            calibration.append("</tr>");
            if (!macro) {
                details.append("<tr><th colspan='9'>").append(name).append("</th></tr>");
                for (String model : EXPANDING) detail(details, model, group.get("boosting").get(model));
                for (String model : FROZEN) detail(details, model + " · фикс.", frozen.get(model));
            }
        }
        StrictJson.require(seen.equals(LABELS.keySet()), "Missing segment");
        html.append("<h3>Ранжирование · Average Precision</h3>")
                .append("<p>Обучение перед каждой датой. Чем выше значение, тем лучше.</p>")
                .append("<div><table>").append(ranking).append("</table></div>")
                .append("<h3>Вероятности · фиксированная B3</h3>")
                .append("<p>Сопоставьте долю купивших с прогнозом до и после калибровки. Для обеих ошибок меньшее значение лучше.</p>")
                .append("<div><table>").append(calibration).append("</table></div>");
        if (!details.isEmpty())
            html.append("<details><summary>Все модели и верхние группы внутри сегментов</summary>")
                    .append("<p>В последних трёх столбцах приведены precision / recall. B1 задаёт только порядок.</p>")
                    .append("<div><table><tr><th>Модель</th><th>Прогноз</th><th>AP</th><th>AUC</th>")
                    .append("<th>Log loss</th><th>Brier</th><th>5%</th><th>10%</th><th>20%</th></tr>")
                    .append(details).append("</table></div></details>");
    }

    private static void detail(StringBuilder html, String model, JsonNode data) throws IOException {
        html.append("<tr><td>").append(model).append("</td>").append(cell(data.get("mean_probability"), false, true));
        for (String metric : List.of("average_precision", "roc_auc", "log_loss", "brier_score"))
            html.append(cell(data.path("metrics").get(metric), false, false));
        for (var group : data.path("top"))
            html.append("<td>").append(value(group.path("precision").get("value"), true)).append(" / ")
                    .append(value(group.path("recall").get("value"), true)).append("</td>");
        html.append("</tr>");
    }

    private static String cell(JsonNode metric, boolean macro, boolean probability) throws IOException {
        StrictJson.require(metric != null, "Missing segment measurement");
        JsonNode number = metric.isObject() ? metric.get(macro ? "mean" : "value") : metric;
        String text = value(number, probability);
        if (macro) {
            long total = size(metric, "total_folds"), defined = StrictJson.integer(metric.get("defined_folds"), 0, total);
            if (defined > 0 && defined < total) text += " <small>" + defined + "/" + total + "</small>";
        }
        return "<td>" + text + "</td>";
    }

    private static String value(JsonNode node, boolean probability) throws IOException {
        StrictJson.require(node != null, "Missing segment score");
        if (node.isNull()) return "—";
        StrictJson.require(node.isNumber() && Double.isFinite(node.doubleValue()), "Invalid segment score");
        return probability ? percent(node.doubleValue()) : String.format(RU, "%.4f", node.doubleValue());
    }

    private static long size(JsonNode node, String key) throws IOException {
        return StrictJson.integer(node.get(key), 0, Integer.MAX_VALUE);
    }

    private static String percent(double number) { return String.format(RU, "%.1f%%", number * 100); }

    private static String date(LocalDateTime value) {
        var day = value.format(DateTimeFormatter.ofPattern("d MMMM uuuu", RU));
        return value.toLocalTime().equals(LocalTime.MIDNIGHT) ? day : day + " " + value.toLocalTime();
    }

    private static final String HEADER = """
            <!doctype html><html lang="ru"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
            <title>RepeatLab · Ошибки по сегментам</title>
            <style>
            body{margin:0 auto;padding:32px 4vw;max-width:1180px;background:#f4f6f7;color:#183346;
                 font:16px/1.5 system-ui,sans-serif;font-variant-numeric:tabular-nums}
            h1,h2,h3,p{margin:0 0 .45em}h1{font-size:clamp(24px,4vw,36px)}h3{margin-top:20px}
            nav{display:flex;flex-wrap:wrap;gap:8px 24px;margin:20px 0}
            a,summary,header{color:#006d65;font-weight:650}summary{cursor:pointer}header{margin-bottom:8px}
            section{padding:24px clamp(12px,2vw,28px);background:white;margin-bottom:20px;border-top:3px solid #08786d}
            p,footer{font-size:15px;color:#425969}div{overflow:auto}table{width:100%;border-collapse:collapse;font-size:14px}
            th,td{padding:8px 10px;text-align:right;white-space:nowrap;border-bottom:1px solid #dfe7ea}
            th:first-child,td:first-child{text-align:left}tr:first-child,th[colspan]{background:#e8f0f3}
            tr:hover{background:#f1f8f6}td[colspan]{text-align:left;color:#775531}details{margin-top:20px}
            small{color:#76532b}@media print{body{padding:0}section{break-before:page}div{overflow:visible}table{font-size:10px}}
            </style>
            <header>RepeatLab · Повторная покупка за 30 дней</header>
            <h1>Качество прогноза по группам покупателей</h1>
            <p>За предыдущие 180 дней покупателей разделили по числу заказов, времени покупок и сумме.
            Более ранняя активность означает покупку вне последних 90 дней в пределах этого окна.</p>
            """;
}
