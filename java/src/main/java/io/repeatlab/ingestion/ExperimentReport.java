package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** An offline, aggregate-only view of the development decision. */
final class ExperimentReport {
    private static final List<String> MODELS = List.of("B0", "B1", "B2", "B3");
    private static final List<String> FIXED = List.of("B3", "B3_calibrated");
    private static final Map<String, String> GROUPS = Map.of(
            "one", "Один заказ", "multiple", "Несколько заказов", "recent_only", "Только последние 90 дней",
            "earlier", "Есть более ранние покупки", "regular", "Обычная сумма", "large", "Крупная сумма");

    private ExperimentReport() {}

    static void write(Path path, JsonNode log) throws IOException {
        var entries = log.path("experiments");
        StrictJson.require(entries.isArray() && entries.size() == 3, "Missing experiments");
        var ranking = result(entries.get(0), "ranking");
        var calibration = result(entries.get(1), "calibration");
        var segments = result(entries.get(2), "segments");
        var selection = log.path("selection");
        String title = switch (StrictJson.text(selection.get("reason"))) {
            case "keep_B2" -> "B2 · логистическая регрессия";
            case "keep_B3" -> "B3 · бустинг без калибровки";
            case "calibrate_B3" -> "B3 · бустинг с калибровкой";
            case "insufficient_ranking_data" -> "Недостаточно данных для сравнения B2 и B3";
            case "insufficient_calibration_data" -> "Недостаточно данных для проверки калибровки";
            default -> throw new DiagnosticFailure("Unknown experiment selection");
        };
        var html = new StringBuilder(HEADER);
        html.append("<header><small>Кандидат для следующего этапа</small><h2>").append(title).append("</h2>")
                .append("Решение принято по датам разработки. Финальная проверка ещё не проводилась.");
        if (log.path("data_status").asText().equals("quarantined"))
            html.append("<p>В исходной выборке есть карантин. Исключения учтены при подготовке данных.</p>");
        html.append("</header><div class='pair'>");
        evidence(html, ranking.path("comparison"), true);
        evidence(html, calibration.path("comparison"), false);
        html.append("</div><p>Интервалы 95% рассчитаны парным бутстрэпом по покупателям. ")
                .append("Они описывают наблюдаемые периоды. Прочерк означает, что показатель недоступен.</p>");
        ranking(html, ranking);
        calibration(html, calibration);
        segments(html, segments);
        resources(html, log.path("sources"));
        html.append("<footer>Коммит генератора <code>").append(StrictJson.text(log.get("generator_commit")))
                .append("</code><br>Коммиты четырёх исходных запусков неизвестны. Время и хеши файлов ")
                .append("зафиксированы в experiments.json вместе с параметрами моделей.</footer></main>");
        Files.writeString(path, html, StandardOpenOption.CREATE_NEW);
    }

    private static JsonNode result(JsonNode entry, String name) throws IOException {
        OrdersDataset.equalText(entry, "id", name);
        JsonNode data = entry.get("result");
        StrictJson.require(data != null && data.isObject(), "Missing experiment result");
        return data;
    }

    private static void evidence(StringBuilder html, JsonNode c, boolean ranking) throws IOException {
        String reason = switch (StrictJson.text(c.get("reason"))) {
            case "criteria_met" -> "Критерии выполнены";
            case "gain_below_minimum" -> "Прирост меньше порога";
            case "lower_bound_not_positive" -> "Нижняя граница не выше нуля";
            case "log_loss_gain_not_positive" -> "Log loss не улучшился";
            case "brier_score_worsened" -> "Brier score ухудшился";
            case "requires_three_comparable_dates" -> "Нужны три сопоставимые даты";
            case "too_few_defined_replicates" -> "Недостаточно повторов бутстрэпа";
            default -> throw new DiagnosticFailure("Unknown comparison result");
        };
        var bootstrap = c.path("bootstrap");
        html.append("<article><small>").append(ranking ? "Прирост AP · B3 − B2" : "Снижение log loss · до − после")
                .append("</small><strong>").append(number(c.get(ranking ? "mean_delta_ap" : "mean_log_loss_gain")))
                .append("</strong>95% · [").append(number(bootstrap.get("lower"))).append(" … ")
                .append(number(bootstrap.get("upper"))).append("]<p>").append(reason).append("</p></article>");
    }

    private static void ranking(StringBuilder html, JsonNode report) throws IOException {
        html.append("<section><h2>Ранжирование покупателей</h2>")
                .append("<p>Перед каждой датой обучение повторяется. Для выбора B3 нужен средний прирост ")
                .append("Average Precision (AP) от ").append(number(report.path("comparison").get("minimum_mean_delta_ap")))
                .append(" и нижняя граница интервала выше нуля.</p>")
                .append("<div><table><tr><th>Модель</th><th>AP ↑</th><th>ROC AUC ↑</th>")
                .append("<th>Log loss ↓</th><th>Brier ↓</th><th>Precision@10%</th><th>Recall@10%</th></tr>");
        for (String model : MODELS) {
            var row = report.path("macro").path(model);
            String name = switch (model) {
                case "B0" -> "Частота в обучении";
                case "B1" -> "Давность покупки";
                case "B2" -> "Логистическая регрессия";
                default -> "Градиентный бустинг";
            };
            html.append("<tr><th>").append(model).append(" · ").append(name).append("</th>");
            for (String key : List.of("average_precision", "roc_auc", "log_loss", "brier_score"))
                mean(html, row.path("metrics").path(key));
            var top = row.path("top").path(1);
            StrictJson.integer(top.get("percent"), 10, 10);
            mean(html, top.path("precision"));
            mean(html, top.path("recall"));
            html.append("</tr>");
        }
        html.append("</table></div><p>Даты имеют равный вес. Дробь рядом с числом показывает неполное покрытие дат. ")
                .append("B1 задаёт только порядок покупателей.</p>")
                .append("<h3>Average Precision по датам</h3><div><table><tr><th>Снимок</th>")
                .append("<th>Купили / всего</th><th>B0</th><th>B1</th><th>B2</th><th>B3</th></tr>");
        for (var fold : report.path("folds")) {
            html.append("<tr><th>").append(date(fold)).append("</th><td>")
                    .append(count(fold, "validation_positives")).append(" / ")
                    .append(count(fold, "validation_rows")).append("</td>");
            for (String name : MODELS) cell(html, metric(fold, name, "average_precision"));
            html.append("</tr>");
        }
        html.append("</table></div></section>");
    }

    private static void calibration(StringBuilder html, JsonNode report) throws IOException {
        html.append("<section><h2>Калибровка фиксированной B3</h2>")
                .append("<p>Одна модель на все даты. Поправка проверяется отдельно от сравнения B0–B3. ")
                .append("Для её выбора нужен положительный выигрыш по log loss с нижней границей выше нуля ")
                .append("и без роста среднего Brier score. Снижение Brier в среднем — ")
                .append(number(report.path("comparison").get("mean_brier_gain"))).append(".</p>")
                .append("<div><table><tr><th>Снимок</th><th>Log loss до</th><th>После</th>")
                .append("<th>Brier до</th><th>После</th></tr>");
        for (var fold : report.path("folds")) {
            html.append("<tr><th>").append(date(fold)).append("</th>");
            for (String key : List.of("log_loss", "brier_score"))
                for (String model : FIXED) cell(html, metric(fold, model, key));
            html.append("</tr>");
        }
        html.append("</table></div></section>");
    }

    private static void segments(StringBuilder html, JsonNode report) throws IOException {
        html.append("<section><h2>Ошибки по группам</h2><p>Разрезы за 180 дней пересекаются. ")
                .append("Они помогают объяснить результат и не влияют на выбор кандидата. ")
                .append("AP относится к переобучаемой модели, вероятности — к фиксированной B3.</p>");
        if (report.path("groups").isEmpty()) {
            html.append("<p>Нет наблюдений с полным горизонтом.</p></section>");
            return;
        }
        html.append("<div><table class='groups'><tr><th>Снимок</th><th>Группа</th><th>Купили / всего</th>")
                .append("<th>AP B2</th><th>AP B3</th><th>Факт</th><th>До</th><th>После</th></tr>");
        for (var group : report.path("groups")) {
            String id = StrictJson.text(group.get("segment"));
            String label = GROUPS.get(id);
            if ("unknown".equals(id)) label = switch (StrictJson.text(group.get("dimension"))) {
                case "orders" -> "Нет данных о заказах";
                case "activity" -> "Нет истории";
                case "spend" -> "Нет группы по сумме";
                default -> throw new DiagnosticFailure("Unknown dimension");
            };
            StrictJson.require(label != null, "Unknown customer group");
            long size = count(group, "rows"), bought = count(group, "positives");
            html.append("<tr><td>").append(date(group)).append("</td><td>").append(label).append("</td><td>")
                    .append(bought).append(" / ").append(size).append("</td>");
            if (group.path("reason").isNull()) {
                cell(html, group.path("average_precision").get("B2"));
                cell(html, group.path("average_precision").get("B3"));
                html.append("<td>").append(percent((double) bought / size)).append("</td>");
                for (String model : FIXED) {
                    var value = group.path("mean_probability").get(model);
                    html.append("<td>").append(value.isNull() ? "—" : percent(value.doubleValue())).append("</td>");
                }
            } else {
                html.append("<td colspan='5'>Недостаточно данных</td>");
            }
            html.append("</tr>");
        }
        html.append("</table></div></section>");
    }

    private static void resources(StringBuilder html, JsonNode sources) throws IOException {
        var ranking = sources.path("boosting").path("resources");
        var fixed = sources.path("calibration").path("resources");
        html.append("<section><h2>Время и память</h2><p>Обучение и прогноз по датам, секунды. ")
                .append("Пик памяти всего Python-процесса при сравнении моделей — ").append(memory(ranking))
                .append(", при проверке калибровки — ").append(memory(fixed)).append(".</p>")
                .append("<div><table><tr><th>Снимок</th><th>B2</th><th>B3</th></tr>");
        for (var fold : ranking.path("folds")) {
            html.append("<tr><th>").append(date(fold)).append("</th>");
            for (String model : List.of("B2", "B3")) cell(html, fold.path("fit_predict_seconds").get(model));
            html.append("</tr>");
        }
        html.append("</table></div><p>Отдельный прогон с фиксированной B3. Обучение — ")
                .append(number(fixed.get("base_fit_seconds"))).append(" с, настройка сигмоиды — ")
                .append(number(fixed.get("calibration_fit_seconds"))).append(" с, прогноз — ")
                .append(number(fixed.get("predict_seconds"))).append(" с.</p></section>");
    }

    private static String memory(JsonNode resources) throws IOException {
        return String.format(Locale.ROOT, "%.1f", count(resources, "worker_peak_rss_bytes") / 1048576.0)
                .replace('.', ',') + " МиБ";
    }

    private static String date(JsonNode fold) throws IOException {
        var t = ObservedOrdersArguments.parseBound(StrictJson.text(fold.get("fold_id")));
        return t.toLocalTime().equals(LocalTime.MIDNIGHT) ? t.toLocalDate().toString() : t.toString();
    }

    private static JsonNode metric(JsonNode fold, String name, String key) {
        return fold.path("models").path(name).path("metrics").path(key).get("value");
    }

    private static long count(JsonNode data, String key) throws IOException {
        return StrictJson.integer(data.get(key), 0, Long.MAX_VALUE);
    }

    private static String number(JsonNode node) throws IOException {
        StrictJson.require(node != null, "Missing journal value");
        if (node.isNull()) return "—";
        StrictJson.require(node.isNumber() && Double.isFinite(node.doubleValue()), "Invalid journal value");
        return String.format(Locale.ROOT, "%.4f", node.doubleValue()).replace('.', ',');
    }

    private static String percent(double value) {
        return String.format(Locale.ROOT, "%.1f%%", value * 100).replace('.', ',');
    }

    private static void cell(StringBuilder html, JsonNode node) throws IOException {
        html.append("<td>").append(number(node)).append("</td>");
    }

    private static void mean(StringBuilder html, JsonNode metric) throws IOException {
        long total = count(metric, "total_folds"), defined = count(metric, "defined_folds");
        html.append("<td>").append(number(metric.get("mean")));
        if (defined > 0 && defined < total) html.append(" <small>").append(defined).append("/").append(total).append("</small>");
        html.append("</td>");
    }

    private static final String HEADER = """
            <!doctype html><html lang="ru"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
            <title>RepeatLab · Журнал экспериментов</title>
            <style>
            body{margin:0;color:#142e44;background:#f3f6f7;font:16px/1.5 system-ui,sans-serif;font-variant-numeric:tabular-nums}
            main{margin:32px auto;max-width:1080px;padding:0 4vw}h1{font-size:clamp(26px,4vw,36px);margin:8px 0 20px}
            h2,h3,p{margin:0 0 10px}p,footer{font-size:15px;color:#425969}p:last-child{margin-bottom:0}
            header,article,section{padding:20px clamp(14px,3vw,26px);background:white;border-radius:8px}
            header{background:#12354c;color:white}header p{margin-top:8px;color:#d4e4eb}header small{color:#8de6da}
            strong{display:block;font-size:30px}small{font-weight:650;color:#007062}article{border-top:3px solid #08786d}
            .pair{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(290px,100%),1fr));gap:16px;margin:16px 0 10px}
            article p{margin-top:6px}section{margin:20px 0}div{overflow:auto}table{width:100%;border-collapse:collapse}
            th,td{font-size:14px;padding:9px 10px;text-align:right;white-space:nowrap;border-bottom:1px solid #dfe7ea}
            th:first-child,td:first-child,.groups td:nth-child(2),.groups th:nth-child(2){text-align:left}tr:first-child{background:#e8f0f3}
            tr:hover{background:#f1f8f6}div+p{margin:10px 0 20px}code{overflow-wrap:anywhere}
            @media print{main{margin:0;padding:0}section,article{break-inside:avoid}div{overflow:visible}th,td{font-size:10px}}
            </style>
            <main><small>RepeatLab · Повторная покупка за 30 дней</small><h1>Журнал экспериментов</h1>
            """;
}
