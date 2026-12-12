package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** Render only aggregate measurements. Dates have already been checked against the input calendar. */
final class CalibrationReport {
    private CalibrationReport() {}

    static void write(Path file, JsonNode metrics, JsonNode resources, LocalDateTime time) throws IOException {
        JsonNode calibration = metrics.get("calibration");
        OrdersDataset.equalText(calibration, "snapshot_time", DevelopmentCalendar.format(time));
        OrdersDataset.equalText(calibration, "label_end",
                DevelopmentCalendar.format(time.plusDays(DevelopmentCalendar.HORIZON_DAYS)));
        boolean fitted = "ok".equals(StrictJson.text(calibration.get("status")));
        long trainRows = StrictJson.integer(calibration.get("train_rows"), 0, Long.MAX_VALUE);
        long cohortRows = StrictJson.integer(calibration.get("rows"), 0, Integer.MAX_VALUE);
        StrictJson.integer(calibration.get("positives"), 0, cohortRows);
        if (fitted) {
            StrictJson.require(number(calibration.get("slope")) > 0, "Expected increasing calibration");
            number(calibration.get("intercept"));
        } else OrdersDataset.equalText(calibration, "status", "unavailable");
        StrictJson.keys(resources, "schema_version", "worker_peak_rss_bytes", "base_fit_seconds",
                "calibration_fit_seconds", "predict_seconds");
        for (String key : List.of("base_fit_seconds", "calibration_fit_seconds", "predict_seconds")) {
            var elapsed = resources.get(key);
            StrictJson.require((!fitted && elapsed.isNull()) || number(elapsed) >= 0, "Invalid elapsed time");
        }

        JsonNode comparison = metrics.get("comparison");
        String decision = switch (StrictJson.text(comparison.get("decision"))) {
            case "calibrate_B3" -> "Применить калибровку";
            case "keep_B3" -> "Сохранить исходные вероятности";
            case "insufficient_data" -> "Недостаточно данных для выбора";
            default -> throw new DiagnosticFailure("Unknown calibration decision");
        };
        var interval = comparison.get("bootstrap");
        StringBuilder html = new StringBuilder(HEADER);
        html.append("<header><p>RepeatLab &nbsp; / &nbsp; Прогноз на 30 дней</p>")
                .append("<h1>Калибровка вероятности покупки</h1><p>Модель B3 · Снимок для калибровки ")
                .append(date(time)).append(" · ").append(cohortRows).append(" наблюдений</p></header>")
                .append("<h2>").append(decision).append("</h2>")
                .append("<p>Выигрыш по log loss <b>").append(display(comparison.get("mean_log_loss_gain")))
                .append("</b> · 95%-й интервал [").append(display(interval.get("lower"))).append(", ")
                .append(display(interval.get("upper"))).append("] · Выигрыш по Brier score <b>")
                .append(display(comparison.get("mean_brier_gain"))).append("</b></p>")
                .append("<p>Из исходной ошибки вычтена ошибка после калибровки. Положительная разница означает улучшение. Даты имеют равный вес.</p>")
                .append("<p class='legend'><b>● Исходная B3</b> &nbsp; <strong>◆ После калибровки</strong></p>")
                .append("<p>Каждая точка показывает группу с прогнозами в одном интервале шириной 10 п. п. ")
                .append("Выше диагонали модель занижает вероятность покупки, ниже — завышает.</p><main>");
        for (var fold : metrics.get("folds")) {
            StrictJson.integer(fold.get("train_rows"), trainRows, trainRows);
            long rows = StrictJson.integer(fold.get("validation_rows"), 0, Integer.MAX_VALUE);
            long hits = StrictJson.integer(fold.get("validation_positives"), 0, rows);
            var cutoff = ObservedOrdersArguments.parseBound(StrictJson.text(fold.get("fold_id")));
            html.append("<figure><figcaption>").append(date(cutoff)).append("</figcaption>")
                    .append("<small>Купили ").append(hits).append(" из ").append(rows).append("</small>")
                    .append("<svg viewBox='0 0 350 340' role='img' aria-label='Прогноз и доля покупок'>")
                    .append("<path d='M48 22V292H318' fill='none' stroke='#607483'/>")
                    .append("<path d='M48 292L318 22' stroke='#607483' stroke-dasharray='4 4'/>");
            for (int i = 0; i <= 5; i++) {
                html.append("<text x='").append(48 + 54 * i).append("' y='311'>").append(i * 20)
                        .append("%</text><text x='26' y='").append(296 - 54 * i).append("'>")
                        .append(i * 20).append("%</text>");
            }
            html.append("<text x='183' y='335'>Средний прогноз</text>")
                    .append("<text x='110' y='12'>Доля покупателей</text>");
            JsonNode models = fold.get("models");
            var table = new StringBuilder("<table><tr><th>Модель</th><th>log loss</th><th>Brier</th></tr>");
            series(html, table, models.get("B3"), false, rows);
            series(html, table, models.get("B3_calibrated"), true, fitted ? rows : 0);
            html.append("</svg>").append(table).append("</table></figure>");
        }
        html.append("</main><p>Пустые группы пропущены. Прочерк означает, что оценка недоступна.</p>");
        Files.writeString(file, html, StandardOpenOption.CREATE_NEW);
    }

    private static String date(LocalDateTime value) {
        String day = value.format(DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.forLanguageTag("ru")));
        return value.toLocalTime().equals(LocalTime.MIDNIGHT) ? day : day + " " + value.toLocalTime();
    }

    private static void series(StringBuilder html, StringBuilder table, JsonNode model, boolean adjusted, long rowsAvailable)
            throws IOException {
        String name = adjusted ? "С калибровкой" : "Исходная";
        JsonNode bins = model.path("reliability_bins");
        StrictJson.require(bins.isArray() && bins.size() == 10, "Invalid reliability bins");
        long total = 0;
        for (var bin : bins) {
            long rows = StrictJson.integer(bin.get("rows"), 0, Integer.MAX_VALUE);
            long hits = StrictJson.integer(bin.get("positives"), 0, rows);
            total += rows;
            if (rows == 0) continue;
            double x = number(bin.get("mean_prediction"));
            double y = number(bin.get("event_rate"));
            StrictJson.require(x >= 0 && x <= 1 && y == (double) hits / rows, "Invalid reliability point");
            String title = String.format(Locale.ROOT, "<title>%s · прогноз %.1f%% · купили %d из %d</title>",
                    name, x * 100, hits, rows);
            html.append("<g transform='translate(").append(48 + x * 270).append(" ").append(292 - y * 270)
                    .append(")'>");
            if (adjusted) html.append("<path d='M0 -5L5 0L0 5L-5 0Z' fill='#b64819'>").append(title).append("</path>");
            else html.append("<circle r='6' fill='#057674'>").append(title).append("</circle>");
            html.append("</g>");
        }
        StrictJson.integer(model.get("prediction_rows"), total, total);
        boolean available = "ok".equals(StrictJson.text(model.get("status")));
        StrictJson.require(total == (available ? rowsAvailable : 0) && (!available || total > 0),
                "Prediction count does not match the validation cohort");
        JsonNode scores = model.path("metrics");
        table.append("<tr><td>").append(name).append("</td><td>")
                .append(display(scores.path("log_loss").get("value"))).append("</td><td>")
                .append(display(scores.path("brier_score").get("value"))).append("</td></tr>");
    }

    private static String display(JsonNode value) throws IOException {
        return value != null && value.isNull() ? "—" : String.format(Locale.ROOT, "%.5f", number(value));
    }

    private static double number(JsonNode node) throws IOException {
        StrictJson.require(node != null && node.isNumber() && Double.isFinite(node.doubleValue()),
                "Expected a finite measurement");
        return node.doubleValue();
    }

    private static final String HEADER = """
            <!doctype html><html lang="ru"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
            <title>RepeatLab · Калибровка B3</title>
            <style>
            body{font:16px/1.5 system-ui,sans-serif;color:#193446;background:#f4f6f7;
                 max-width:1240px;margin:auto;padding:3vw;font-variant-numeric:tabular-nums}
            header{border-bottom:1px solid #becdd3}h1,h2,p{margin:.5em 0}h1{font-size:clamp(24px,4vw,36px)}
            .legend{margin-top:1.75em}.legend b{color:#057674}strong{color:#b64819}
            main{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,335px),1fr));gap:16px}
            figure{margin:8px 0;background:white;padding:16px;break-inside:avoid}
            figcaption{font-weight:bold}svg{display:block;width:100%;margin:16px 0}
            text{font:12px system-ui;fill:#3a5365;text-anchor:middle}
            table{width:100%;font-size:14px;border-collapse:collapse}
            th,td{border-top:1px solid #dae1e5;text-align:right;padding:6px 0}
            th:first-child,td:first-child{text-align:left}
            </style>
            """;
}
