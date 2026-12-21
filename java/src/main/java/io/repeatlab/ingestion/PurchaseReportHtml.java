package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/** Offline summary. Only typed dates, numbers and fixed labels reach the page. */
final class PurchaseReportHtml {
    private static final Locale RU = Locale.forLanguageTag("ru");
    private static final String NA = "н/д";
    private static final List<String> DEVELOPMENT = List.of("B0", "B1", "B2", "B3");
    private static final List<String> FINAL = List.of("B0", "B1", "B3");
    private static final List<String> METRICS = List.of(
            "average_precision", "roc_auc", "log_loss", "brier_score", "precision_at_10", "recall_at_10");
    private static final Map<String, String> GROUPS = Map.of(
            "orders/one", "Один заказ", "orders/multiple", "Несколько заказов",
            "activity/recent_only", "Только последние 90 дней", "activity/earlier", "Есть более ранние покупки",
            "spend/regular", "Обычная сумма", "spend/large", "Крупная сумма",
            "orders/unknown", "Заказы · нет данных", "activity/unknown", "Активность · нет данных",
            "spend/unknown", "Сумма · нет данных");
    private static final Map<String, String> STAGES = Map.of(
            "analytics", "Аналитика", "input", "Выборка разработки", "boosting", "Сравнение B0–B3",
            "calibration", "Калибровка", "segments", "Сегменты", "experiments", "Журнал экспериментов",
            "model", "Обучение B3", "frozen", "Фиксация прогнозов", "holdout", "Финальная проверка");
    private final StringBuilder html = new StringBuilder(HEAD);

    private PurchaseReportHtml() {}

    static void write(Path path, JsonNode report) throws IOException {
        var page = new PurchaseReportHtml();
        page.render(report);
        Files.writeString(path, page.html, StandardOpenOption.CREATE_NEW);
    }

    private void render(JsonNode report) throws IOException {
        boolean synthetic = switch (StrictJson.text(report.get("source_kind"))) {
            case "synthetic" -> true;
            case "uci-online-retail-ii" -> false;
            default -> throw new DiagnosticFailure("Unknown report source");
        };
        JsonNode dev = report.get("development"), holdout = report.get("holdout");
        String days = count(report, "horizon_days"), history = count(report, "lookback_days");
        html.append("<header><div class=mast>RepeatLab <span>Сводный отчёт</span></div>")
                .append(synthetic ? "<strong class=alert>Синтетический пример</strong>" : "")
                .append("<h1>Повторная покупка за ").append(days).append(" дней</h1>")
                .append("<p>Кто сделает ещё один заказ? На каждую дату прогноза выбираем известных покупателей ")
                .append("хотя бы с одним заказом за предыдущие ").append(history).append(" дней.</p></header>");
        if ("quarantined".equals(report.path("data_status").textValue()))
            html.append("<p class=alert>Есть карантин. Часть данных исключена. Проверьте паспорт и разбивку по датам.</p>");
        html.append("""
                <nav><a href="#data">Данные</a><a href="#development">Разработка</a>
                <a href="#tests">Эксперименты</a><a href="#groups">Сегменты</a>
                <a href="#final">Финал</a><a href="#cost">Ресурсы</a></nav>
                <div class=pair>
                """);
        chart("Разработка", dev, DEVELOPMENT);
        chart("Финал", holdout, FINAL);
        html.append("""
                </div><p>Average Precision (AP) показывает, насколько высоко в списке оказываются будущие покупатели.
                Чем выше AP, тем лучше. Шкала от 0 до 1. На графиках разные периоды и режимы обучения.
                Каждая доступная дата имеет одинаковый вес. Дробь рядом со средним показывает неполное покрытие дат.</p>
                """);
        data(report.get("data_card"), synthetic, days, history);
        html.append("<section id=development><h2>Разработка · сравнение B0–B3</h2><p>Снимков в календаре — ")
                .append(count(dev, "snapshot_count")).append(". Перед каждой проверкой расширяем обучение ")
                .append("за счёт доступной истории.</p>");
        html.append("""
                <p><b>B0</b> даёт всем долю покупок в обучении. <b>B1</b> ставит выше тех, кто покупал недавно.
                <b>B2</b> — логистическая регрессия. <b>B3</b> — градиентный бустинг.</p>
                <p>Log loss сильнее штрафует за уверенные ошибки. Brier score — средний квадрат разности
                вероятности и исхода. Для обеих ошибок меньшее значение лучше. B1 даёт только порядок.</p>
                <p>В первых 10% списка Precision показывает долю купивших, Recall — долю всех купивших,
                попавших в эту группу. Квоту округляют вверх. При равенстве оценок порядок определяют по стабильному
                хешу покупателя. Н/д означает, что показатель неприменим или данных недостаточно. Например,
                ROC AUC требует обоих классов, AP — хотя бы одной покупки.</p>
                """);
        comparison(dev.get("comparison"), "AP · B3 − B2", "mean_delta_ap");
        scores(dev, DEVELOPMENT);
        calibration(report.get("calibration"), report.get("experiments"));
        groups(report.get("segments"));
        verification(report.get("training"), holdout);
        resources(report.get("resources"));
        html.append("""
                <section><h2>Ограничения</h2>
                <p>Начало журнала ограничивает историю покупок. Отсутствие заказа за горизонт не доказывает уход.
                Крупные суммы сами по себе не подтверждают оптовый статус.</p>
                <p>Один покупатель может попасть в несколько снимков. Парный бутстрэп сохраняет его даты вместе.
                Интервалы описывают наблюдаемые периоды и не гарантируют перенос на будущие месяцы.</p>
                <p>Прогноз покупки не измеряет эффект рассылки, скидки или другой коммуникации.
                По этим данным нельзя оценить дополнительную прибыль от контакта.</p></section>
                <section><h2>Синтетические результаты</h2><p>
                """).append(synthetic
                ? "Все показатели на странице получены на синтетических данных и служат только для демонстрации."
                : "В этом отчёте по UCI синтетические результаты отсутствуют.").append("</p></section></main></html>");
    }

    private void data(JsonNode card, boolean synthetic, String days, String history) throws IOException {
        JsonNode counts = card.get("counts");
        html.append("<section id=data><h2>Паспорт данных и очистка</h2><p>")
                .append(synthetic ? "Синтетический набор данных." : "Daqing Chen, Online Retail II, UCI. DOI 10.24432/C5CG6D · CC BY 4.0.")
                .append(" Дата получения — ").append(LocalDate.parse(StrictJson.text(card.get("retrieved_on"))))
                .append(". Период наблюдения [").append(date(card.get("observed_from"))).append(", ")
                .append(date(card.get("observed_until"))).append(") по времени журнала.</p>");
        table("Строки", "Количество", "Показатели за период", "Количество");
        row("В источнике", count(counts, "source_data_rows"), "Товарные строки", count(counts, "product_rows"));
        row("Без даты", count(counts, "undated_rows"), "Возможные повторы",
                count(counts, "possible_duplicate_excess_product_rows"));
        row("В периоде", count(counts, "in_period_rows"), "Служебные строки", count(counts, "service_rows"));
        row("В карантине за период", count(counts, "quarantined_rows"), "Заказы", count(counts, "sale_orders"));
        row("Без покупателя за период", count(counts, "missing_customer_rows"), "Счета отмен", count(counts, "cancellation_orders"));
        html.append("""
                </tbody></table></div><p>Счёт с ошибками целиком попадает в карантин. Служебные позиции исключены,
                возможные повторы сохранены. Строки с положительными ценой и количеством в счёте продажи
                образуют один заказ. Отмены учитываются отдельно и не меняют прошлое.
                Анонимные заказы входят в итоги магазина и исключаются из персонального прогноза.</p>
                <h3>Что известно на дату снимка t</h3><p>Одна строка — покупатель на дату t.
                """).append("Для отбора используем [t − ").append(history).append(" дней, t), для признаков — события до t. ")
                .append("Цель — хотя бы один заказ в [t, t + ").append(days).append(" дней). ")
                .append("В обучение входят только снимки, у которых к моменту обучения закончился весь горизонт. ")
                .append("При неполном горизонте исход неизвестен.</p></section>");
    }

    private void chart(String name, JsonNode phase, List<String> models) throws IOException {
        String title = name + " · средняя AP";
        html.append("<figure><figcaption>").append(title).append("</figcaption><svg role=img aria-label='")
                .append(title).append("' viewBox='0 0 376 116'>");
        int y = models.size() == 3 ? 19 : 13;
        for (String model : models) {
            var metrics = phase.path("macro").path(model);
            var ap = metrics.path("average_precision");
            html.append("<g transform='translate(0 ").append(y).append(")'><text y='5'>").append(model)
                    .append("</text><rect x='30' y='-5' width='229' height='10' rx='2' fill='#e4ebea'/>");
            if (ap.isNumber()) {
                StrictJson.require(ap.doubleValue() >= 0 && ap.doubleValue() <= 1, "Invalid average precision");
                html.append("<rect x='30' y='-5' width='").append(229 * ap.doubleValue())
                        .append("' height='10' rx='2' fill='").append(model.equals("B3") ? "#007365" : "#587488").append("'/>");
            }
            html.append("<text x='375' y='5' text-anchor='end'>")
                    .append(metric(metrics, "average_precision", phase.get("folds").size())).append("</text></g>");
            y += models.size() == 3 ? 39 : 29;
        }
        html.append("</svg></figure>");
    }

    private void scores(JsonNode phase, List<String> names) throws IOException {
        JsonNode folds = phase.get("folds");
        html.append("<h3>Средние по датам</h3>");
        metrics(phase.get("macro"), names, folds.size());
        html.append("<h3>Результаты по датам</h3>");
        for (var fold : folds) {
            html.append("<div class=month><b>").append(date(fold.get("fold_id"))).append("</b> · в обучении ")
                    .append(count(fold, "train_rows")).append(" строк · купили ")
                    .append(count(fold, "validation_positives")).append(" из ").append(count(fold, "validation_rows"))
                    .append(" (").append(percent(fold.get("prevalence"))).append(")");
            if (fold.has("history_coverage") && fold.get("history_coverage").size() < 4)
                html.append("<p class=alert>Неполная история. Полностью наблюдаемые окна в днях — ")
                        .append(fold.get("history_coverage")).append(".</p>");
            if (fold.has("mean_prediction"))
                html.append("<br>Средний прогноз B3 — ").append(percent(fold.get("mean_prediction")))
                        .append(" · прогноз минус факт — ").append(gap(fold.get("prediction_minus_prevalence")))
                        .append(". Счета в карантине в истории — ").append(count(fold, "quarantined_history_invoices"))
                        .append(", в окне цели — ").append(count(fold, "quarantined_target_invoices"))
                        .append(". Строк без даты — ").append(count(fold, "undated_rows"))
                        .append(", с датой без номера счёта — ").append(count(fold, "dated_rows_without_invoice")).append(".");
            metrics(fold.get("models"), names, 0);
            html.append("</div>");
        }
        html.append("</section>");
    }

    private void metrics(JsonNode models, List<String> names, int dates) throws IOException {
        table("Модель", "AP ↑", "ROC AUC ↑", "Log loss ↓", "Brier ↓", "Precision@10%", "Recall@10%");
        for (String name : names) {
            html.append("<tr><th scope=row>").append(name.equals("B3_calibrated") ? "B3 с поправкой" : name).append("</th>");
            for (String key : METRICS)
                html.append("<td>").append(metric(models.get(name), key, dates)).append("</td>");
            html.append("</tr>");
        }
        html.append("</tbody></table></div>");
    }

    private static String metric(JsonNode model, String key, int dates) throws IOException {
        String result = number(model.get(key));
        if (dates > 0 && model.path(key).isNumber()) {
            long n = StrictJson.integer(model.path("defined_folds").get(key), 0, dates);
            if (n < dates) result += " (" + n + "/" + dates + ")";
        }
        return result;
    }

    private void comparison(JsonNode pair, String title, String field) throws IOException {
        html.append("<p class=delta>").append(title).append(" <b>").append(number(pair.get(field)))
                .append("</b> · 95%-й интервал ");
        if (pair.path("lower").isNumber() && pair.path("upper").isNumber())
            html.append("[").append(number(pair.get("lower"))).append(" … ").append(number(pair.get("upper"))).append("]");
        else html.append(NA);
        html.append("</p><p>Сопоставимые даты — ").append(dates(pair)).append(".</p>");
    }

    private void calibration(JsonNode calibration, JsonNode tests) throws IOException {
        html.append("""
                <section id=tests><h2>Разработка · калибровка B3</h2>
                <p>В отдельном эксперименте использована одна фиксированная модель. Для обучения сигмоиды
                использован отдельный снимок от\s""").append(date(calibration.get("calibration_time")))
                .append(". Положительная разность ошибок означает улучшение после калибровки.</p>");
        var pair = calibration.get("comparison");
        comparison(pair, "Log loss · до − после", "mean_log_loss_gain");
        html.append("<p>Brier score до поправки минус после — ").append(number(pair.get("mean_brier_gain")))
                .append(". Поправку принимают, если выигрыш по log loss и нижняя граница интервала ")
                .append("выше нуля, а средний Brier score не ухудшился.</p>");
        scores(calibration, List.of("B3", "B3_calibrated"));
        html.append("<section><h2>Журнал экспериментов</h2>");
        table("Гипотеза или проверка", "Решение");
        var rejected = new StringJoiner(" ");
        for (JsonNode test : tests) {
            String name = switch (StrictJson.text(test.get("id"))) {
                case "ranking" -> "Бустинг повышает AP по сравнению с логистической регрессией";
                case "calibration" -> "Калибровка снижает log loss без роста Brier score";
                case "segments" -> "Диагностика ошибок по сегментам";
                default -> throw new DiagnosticFailure("Unknown experiment");
            };
            row(name, switch (StrictJson.text(test.get("decision"))) {
                case "keep" -> "Оставить";
                case "reject" -> { rejected.add(name + "."); yield "Отклонить"; }
                case "insufficient_data" -> "Недостаточно данных";
                default -> throw new DiagnosticFailure("Unknown experiment decision");
            });
        }
        html.append("</tbody></table></div><h3>Отвергнутые гипотезы</h3><p>")
                .append(rejected.setEmptyValue("Нет отклонённых гипотез.")).append("</p></section>");
    }

    private void groups(JsonNode data) throws IOException {
        String threshold = StrictJson.nullableText(data.get("large_threshold"));
        StrictJson.require(threshold == null || threshold.matches("[0-9]+([.][0-9]+)?"), "Invalid segment threshold");
        html.append("<section id=groups><h2>Разработка · ошибки по сегментам</h2>")
                .append("<p>Порог крупной суммы — 90-й перцентиль на ").append(date(data.get("reference_time")))
                .append(" (").append(threshold == null ? NA : threshold.replace('.', ',')).append("). ")
                .append("Группы по числу заказов, давности и сумме пересекаются. Они не влияют на выбор модели.</p>")
                .append("<p>B3 обучена заново к каждой дате. Отклонение — средний прогноз минус доля купивших ")
                .append("в процентных пунктах. Для оценки нужно определить группу и набрать минимум 100 покупателей, ")
                .append("из них хотя бы по 10 с покупкой и без неё.</p>");
        table("Снимок", "Группа", "Купили / всего", "Доля", "Прогноз B3", "Отклонение, п. п.", "AP");
        for (var group : data.path("groups")) {
            String key = group.path("dimension").asText() + "/" + group.path("segment").asText();
            StrictJson.require(GROUPS.containsKey(key), "Invalid segment");
            long n = OrdersDataset.count(group, "rows"), y = StrictJson.integer(group.get("positives"), 0, n);
            if (n == 0 && key.endsWith("/unknown")) continue;
            boolean valid = n > 0 && "ok".equals(group.path("status").textValue());
            JsonNode prediction = group.get("mean_prediction");
            row(date(group.get("fold_id")), GROUPS.get(key), y + " / " + n,
                    valid ? String.format(RU, "%.1f%%", 100.0 * y / n) : NA, valid ? percent(prediction) : NA,
                    valid && prediction.isNumber()
                            ? String.format(RU, "%+.1f", 100 * (prediction.doubleValue() - (double) y / n)) : NA,
                    valid ? number(group.get("average_precision")) : NA);
        }
        html.append("</tbody></table></div></section>");
    }

    private void verification(JsonNode training, JsonNode holdout) throws IOException {
        JsonNode pair = holdout.get("comparison"), gains = holdout.get("probability_gains");
        html.append("<section id=final><h2>Финальная проверка · B0, B1 и B3</h2>")
                .append("<p>По итогам разработки выбрана B3 без калибровки. На ")
                .append(date(training.get("training_cutoff"))).append(" в обучении было ")
                .append(count(training, "training_snapshots")).append(" снимков, ")
                .append(count(training, "training_rows")).append(" строк и ")
                .append(count(training, "training_positives")).append(" положительных исходов.</p>")
                .append("<p>Дата фиксации — ").append(date(training.get("freeze_time")))
                .append(". Граница наблюдения исходов — ").append(date(holdout.get("observed_until")))
                .append(" (не включается). Признаки обновляются к каждому снимку. По финальным исходам ")
                .append("модель не выбирали и не переобучали.</p>");
        comparison(pair, "AP · B3 − B1", "mean_delta_ap");
        html.append("<p>Отрицательное отклонение среднего прогноза от факта означает, что модель ")
                .append("недооценила долю покупателей, которые вернулись. Положительное означает переоценку.</p>");
        html.append("<p class=delta>Ошибки · B0 − B3 &nbsp; Log loss <b>").append(number(gains.get("mean_log_loss_gain")))
                .append("</b> · Brier score <b>").append(number(gains.get("mean_brier_gain"))).append("</b></p>")
                .append("<p>Сопоставимые даты для ошибок — ").append(dates(gains))
                .append(". Положительная разница в каждом сравнении говорит в пользу B3, отрицательная — в пользу ")
                .append("базовой модели. Сравниваются одни и те же покупатели внутри даты.</p>");
        scores(holdout, FINAL);
    }

    private static String dates(JsonNode comparison) throws IOException {
        var list = new StringJoiner(", ");
        for (var value : comparison.path("comparable_dates")) list.add(date(value));
        return list.setEmptyValue(NA).toString();
    }

    private void resources(JsonNode stages) throws IOException {
        html.append("""
                <section id=cost><h2>Время и память</h2>
                <p>Показатели отдельных запусков. Время обучения и прогноза входит в длительность этапа.
                Пики памяти разных процессов не складываются. Н/д означает отсутствие замера.</p>
                """);
        table("Этап", "Время, с", "Обучение, с", "Пик RSS Python, МиБ", "Пик Java, МиБ");
        for (var stage : stages) {
            String id = StrictJson.text(stage.get("stage"));
            StrictJson.require(STAGES.containsKey(id), "Unknown report stage");
            row(STAGES.get(id), number(stage.get("elapsed_seconds")), number(stage.path("fit_seconds")),
                    memory(stage.get("worker_peak_rss_bytes")), memory(stage.get("java_peak_bytes")));
            if (id.equals("calibration"))
                html.append("<tr><td colspan=5>Прогноз при проверке калибровки — ")
                        .append(number(stage.path("predict_seconds"))).append(" с.</td></tr>");
            if (id.equals("boosting"))
                html.append("<tr><td colspan=5>Обучение и прогноз по всем датам разработки · B2 — ")
                        .append(number(stage.path("b2_fit_predict_seconds"))).append(" с, B3 — ")
                        .append(number(stage.path("b3_fit_predict_seconds"))).append(" с.</td></tr>");
        }
        html.append("</tbody></table></div></section>");
    }

    private void table(String... labels) {
        html.append("<div class=scroll tabindex=0><table><thead><tr>");
        for (String label : labels) html.append("<th scope=col>").append(label).append("</th>");
        html.append("</tr></thead><tbody>");
    }

    private void row(String label, String... cells) {
        html.append("<tr><th scope=row>").append(label).append("</th>");
        for (String value : cells) html.append("<td>").append(value).append("</td>");
        html.append("</tr>");
    }

    private static String date(JsonNode value) throws IOException {
        LocalDateTime t = ObservedOrdersArguments.parseBound(StrictJson.text(value));
        return t.toLocalDate() + (t.toLocalTime().equals(LocalTime.MIDNIGHT) ? "" : " " + t.toLocalTime());
    }

    private static String count(JsonNode data, String key) throws IOException {
        return String.format(RU, "%,d", OrdersDataset.count(data, key));
    }

    private static String number(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.doubleValue()) ? String.format(RU, "%.4f", value.doubleValue()) : NA;
    }

    private static String percent(JsonNode value) {
        return value.isNumber() ? String.format(RU, "%.1f%%", value.doubleValue() * 100) : NA;
    }

    private static String gap(JsonNode value) {
        return value.isNumber() ? String.format(RU, "%+.1f п. п.", 100 * value.doubleValue()) : NA;
    }

    private static String memory(JsonNode value) {
        return value.isNumber() ? String.format(RU, "%.1f", value.doubleValue() / 1048576.0) : NA;
    }

    private static final String HEAD = """
            <!doctype html><html lang="ru"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'">
            <title>RepeatLab · Сводный отчёт о повторных покупках</title>
            <style>
            *{box-sizing:border-box}body{margin:0;background:#f5f6f3;color:#152f40;font:16px/1.55 system-ui,sans-serif;
            font-variant-numeric:tabular-nums}main{max-width:1100px;margin:auto;padding:2rem 4vw 4rem}
            h1,h2,h3,p,figure{margin:0}h1,h2,h3{line-height:1.16;letter-spacing:-.032em;text-wrap:balance}
            h1{font-size:clamp(2rem,4.5vw,3.45rem);margin-top:1.35rem}h2{font-size:clamp(1.45rem,3vw,2rem)}
            h3{margin:1.55rem 0 .7rem;font-size:1.17rem}p{color:#415767;max-width:91ch;margin-top:.75rem}
            header{padding:clamp(1.2rem,4vw,2.5rem);background:#123346;color:white;border-radius:12px}
            .mast{display:flex;flex-wrap:wrap;gap:1em;justify-content:space-between;align-items:center;font-weight:750}
            .mast span{font-size:.75rem;text-transform:uppercase;letter-spacing:.12em;color:#a2e6d9}
            header p{color:#d5e3e9;max-width:65ch;font-size:1.05rem}.alert{display:block;padding:.7rem 1rem;
            border-left:4px solid #d98729;background:#fff0cf;color:#6d3909;margin-top:1rem}
            nav{display:flex;gap:.6rem 1.4rem;flex-wrap:wrap;padding:1.25rem 0}a{color:#00645b;font-weight:650;
            text-underline-offset:.28em;text-decoration-color:#8bb9b1}a:hover{color:#142f40;text-decoration-color:currentColor}
            .pair{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(310px,100%),1fr));gap:1rem}
            section,figure{background:white;border:1px solid #dae2e2;border-radius:10px;padding:clamp(1rem,2.6vw,1.65rem)}
            section{margin-top:1.5rem;scroll-margin-top:1rem}figcaption{font-weight:700}
            svg{display:block;width:100%;margin-top:.65rem;font-size:13px;fill:#183b4d}
            .delta{max-width:none;padding:.7rem 1rem;background:#e2f3ee;color:#005d53;border-left:4px solid #008171}
            .delta b{font-size:1.1em}.month{margin-top:1.25rem;font-size:.93rem}.month b{color:#00655d}
            .scroll{overflow:auto;margin-top:.75rem}table{border-collapse:collapse;width:100%;text-align:right;
            font-size:.88rem}th,td{padding:.55rem .6rem;border-bottom:1px solid #dde5e5;white-space:nowrap}
            th:first-child,td[colspan]{text-align:left;white-space:normal}thead{background:#eaf0f2;color:#315164}
            tbody tr:hover{background:#f2f9f7}#groups :is(th,td):nth-child(2),#data :is(th,td):nth-child(3){text-align:left}
            @media(max-width:640px){main{padding-top:1rem}body{font-size:15px}th,td{padding:.45rem}
            th:first-child{position:sticky;left:0;background:#f0f5f5;max-width:42vw;min-width:5rem}}
            @media print{body{font-size:10pt;background:white}main{padding:0}nav{display:none}
            header,header p,.mast span{color:#152f40;background:white}section,figure,header{padding:.65rem}
            figure,.month,tr{break-inside:avoid}h2,h3{break-after:avoid}th,td{white-space:normal;padding:.25rem}
            table{font-size:8pt}.scroll{overflow:visible}.pair{grid-template-columns:1fr 1fr}}
            </style><main>
            """;
}
