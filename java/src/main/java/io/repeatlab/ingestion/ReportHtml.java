package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.NumberFormat;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

final class ReportHtml {
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final Locale RUSSIAN = Locale.forLanguageTag("ru-RU");
    private static final String NA = "н/д";
    private static final String PAGE = """
            <!doctype html>
            <html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
            <title>RepeatLab · Покупки и возвращаемость клиентов</title>
            <style>
            *{box-sizing:border-box}html{background:#f6f5ef;color:#172e2c;font:100%/1.5 system-ui,sans-serif}
            body{max-width:76rem;margin:auto;padding:2rem clamp(1rem,4vw,4rem) 4rem}
            header{border-top:5px solid #16604e;padding:1.6rem 0;border-bottom:1px solid #bec8bd}
            h1,h2{font-family:Georgia,serif;font-weight:normal;line-height:1.13;text-wrap:balance}
            h1{font-size:clamp(2.4rem,5vw,4.6rem);max-width:19ch;margin:.4rem 0 1.2rem}
            h2{font-size:clamp(1.65rem,3vw,2.4rem);margin:.3rem 0 1rem}
            p{max-width:82ch}.source,small{color:#425851}.source{font-size:.92rem}a{color:#145344}
            figure{margin:2rem 0 0;padding:1.4rem clamp(.8rem,2.5vw,2rem);background:#fff;border:1px solid #cad4ca;border-radius:.5rem}
            nav{display:flex;flex-wrap:wrap;gap:.45rem 1.25rem}nav a{font-size:.9rem}
            .scroll{overflow:auto;max-height:28rem;margin:1.1rem 0}.scroll:focus-visible{outline:2px solid #16604e}
            table{border-collapse:collapse;font-variant-numeric:tabular-nums;width:100%;font-size:.9rem}
            caption{text-align:left;color:#425851;margin-bottom:.6rem}th,td{text-align:right;padding:.45rem .6rem;border-bottom:1px solid #dfe4de}
            thead th{position:sticky;top:0;background:#fff;color:#304a41;font-weight:600;vertical-align:bottom}th:first-child{text-align:left}
            tbody th{font-weight:550;white-space:nowrap}td{white-space:nowrap}small{display:block;font-size:.8rem}
            .meter{display:block;width:100%;min-width:5rem;background:#e6eeea;height:.4rem;margin-top:.24rem;border-radius:.2rem}
            .meter i{height:100%;display:block;background:#26715d;border-radius:inherit}
            #cancellations .meter i{background:#aa543d}.insight{font-family:Georgia,serif;font-size:1.15rem;max-width:80ch}
            .notes{border-top:1px solid #c7d2ca;padding-top:.7rem}.notes p{margin:.35rem 0}
            .heat td{text-align:center}.heat small{font-size:.72rem;color:inherit}
            .shade0{background:#f0f5f0}.shade1{background:#c9e2d4}.shade2{background:#93c6b0}
            .shade3{background:#37765d;color:white}.shade4{background:#18513f;color:white}
            .unknown{background:repeating-linear-gradient(45deg,#f6f4ef,#f6f4ef 4px,#e6e3da 4px,#e6e3da 5px)}
            @media print{html{background:white}body{max-width:none;padding:0}figure{padding:.5rem;border:0}
            .scroll{overflow:visible;max-height:none}thead th{position:static}.heat{font-size:7pt}
            .heat td,.heat th{padding:1pt}tr,figcaption,.notes{break-inside:avoid}}
            </style></head><body><header><p class="source">RepeatLab · Аналитический отчёт</p>
            <h1>Покупки и возвращаемость клиентов</h1>
            """;

    private ReportHtml() {}

    static void write(Path stage, LocalDateTime from, LocalDateTime until, Map<String, Object> card)
            throws IOException {
        var activity = monthly(stage.resolve("monthly_activity.jsonl"));
        var missing = monthly(stage.resolve("missing_customer.jsonl"));
        var periods = periods(activity, from, until);
        boolean uci = "uci-online-retail-ii".equals(card.get("source_kind"));
        String unit = uci ? "GBP" : "ден. ед.";
        try (Writer out = Files.newBufferedWriter(stage.resolve("report.html"), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW)) {
            out.write(PAGE);
            out.write("<p>Наблюдение с " + from.toString().replace('T', ' ') + " до " + until.toString().replace('T', ' ')
                    + ", верхняя граница исключена. Время события определяет отбор строк до очистки и проверки конфликтов счёта.</p>");
            out.write(uci ? "<p class=\"source\">Источник — Daqing Chen (2012), <a href=\"https://doi.org/10.24432/C5CG6D\">Online Retail II</a>, UCI Machine Learning Repository. <a href=\"https://creativecommons.org/licenses/by/4.0/\">CC BY 4.0</a>. Отчёт построен по очищенным и агрегированным данным выбранного периода.</p>"
                    : "<p class=\"source\">Источник — синтетические данные.</p>");
            if (card.get("counts") instanceof Map<?, ?> counts) {
                NumberFormat integers = NumberFormat.getIntegerInstance(RUSSIAN);
                out.write("<p>Строк данных в исходной книге — " + integers.format(counts.get("source_data_rows"))
                        + ", в выбранном периоде — <b>" + integers.format(counts.get("in_period_rows"))
                        + "</b>. Товарных строк после очистки — " + integers.format(counts.get("product_rows"))
                        + ", строк в карантине — " + integers.format(counts.get("quarantined_rows"))
                        + ". Положительных заказов — <b>" + integers.format(counts.get("sale_orders"))
                        + "</b>, отменных счетов — <b>" + integers.format(counts.get("cancellation_orders")) + "</b>.</p>");
            }
            if (card.get("service_code_count") instanceof Number count && count.longValue() == 0) {
                out.write("<p>Список служебных кодов пуст. Все коды участвовали в обработке по общим правилам, поэтому в итоговые суммы могли попасть доставка и комиссии.</p>");
            }
            if (uci) out.write("<p>В тексте суммы в GBP округлены до ближайшего пенса. В таблицах приведены точные суммы.</p>");
            out.write("""
                    <p><a href="data_card.json">Паспорт данных и параметры расчёта (JSON)</a></p>
                    <nav aria-label="Разделы отчёта"><a href="#sales">Продажи</a><a href="#cancellations">Отмены</a>
                    <a href="#missing-id">Покрытие ID</a><a href="#repeats">Повторы</a><a href="#cohorts">Когорты</a>
                    <a href="#concentration">Концентрация</a></nav></header><main>
                    """);
            amounts(out, periods, activity, true, unit);
            amounts(out, periods, activity, false, unit);
            missingId(out, periods, missing);
            repeats(out, stage.resolve("repeat_rates.jsonl"));
            cohorts(out, stage.resolve("cohort_activity.jsonl"), until);
            concentration(out, stage.resolve("sales_concentration.jsonl"), unit);
            out.write("</main></body></html>\n");
        }
    }

    private record Bucket(YearMonth month, String kind) {}
    private record Period(YearMonth first, YearMonth last, boolean partial) {
        String label() {
            if (!first.equals(last)) return first + " … " + last;
            return first + (partial ? " (часть месяца)" : "");
        }
    }

    private static Map<Bucket, JsonNode> monthly(Path path) throws IOException {
        Map<Bucket, JsonNode> result = new HashMap<>();
        for (JsonNode row : OrdersDataset.rows(path)) {
            var month = YearMonth.parse(row.required("month").asText());
            result.put(new Bucket(month, row.required("kind").asText()), row);
        }
        return result;
    }

    // Consecutive empty months need only one zero row, even across a long observation interval.
    private static List<Period> periods(Map<Bucket, JsonNode> activity, LocalDateTime from, LocalDateTime until) {
        var first = YearMonth.from(from);
        var last = YearMonth.from(until.minusNanos(1));
        var months = new TreeSet<>(List.of(first, last));
        activity.keySet().forEach(key -> months.add(key.month()));
        List<Period> result = new ArrayList<>();
        YearMonth previous = null;
        for (YearMonth month : months) {
            if (previous != null && previous.plusMonths(1).isBefore(month)) {
                result.add(new Period(previous.plusMonths(1), month.minusMonths(1), false));
            }
            boolean partial = month.atDay(1).atStartOfDay().isBefore(from)
                    || month.plusMonths(1).atDay(1).atStartOfDay().isAfter(until);
            result.add(new Period(month, month, partial));
            previous = month;
        }
        return result;
    }

    // A missing month/kind bucket has zero activity within the declared observation interval.
    private static BigDecimal value(JsonNode row, String key) {
        return row == null ? ZERO : new BigDecimal(row.required(key).asText());
    }

    private static String number(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString().replace('.', ',');
    }

    private static String money(BigDecimal value, String unit) {
        if (!unit.equals("GBP")) return number(value) + " " + unit;
        var format = NumberFormat.getNumberInstance(RUSSIAN);
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(2);
        format.setRoundingMode(RoundingMode.HALF_UP);
        return format.format(value) + " GBP";
    }

    private static BigDecimal percent(BigDecimal part, BigDecimal base, int scale) {
        return part.movePointRight(2).divide(base, scale, RoundingMode.HALF_UP);
    }

    private static String share(BigDecimal part, BigDecimal base) {
        if (base.signum() == 0) return NA;
        BigDecimal rounded = percent(part, base, 1);
        if (rounded.signum() == 0 && part.signum() > 0) return "&lt;0,1 %";
        if (rounded.intValue() == 100 && part.compareTo(base) < 0) return "&gt;99,9 %";
        return number(rounded) + " %";
    }

    private static String fraction(BigDecimal part, BigDecimal base) {
        return number(part) + " / " + number(base);
    }

    private static String bar(BigDecimal part, BigDecimal base) {
        if (base.signum() == 0) return "";
        return "<span class=\"meter\" aria-hidden=\"true\"><i style=\"width:"
                + percent(part, base, 3).toPlainString() + "%\"></i></span>";
    }

    private static String rateCell(BigDecimal part, BigDecimal base) {
        return "<td>" + share(part, base) + "<small>" + fraction(part, base) + "</small>"
                + bar(part, base) + "</td>";
    }

    private static void figure(Writer out, String id, String title, String definition) throws IOException {
        out.write("<figure id=\"" + id + "\"><figcaption><h2>" + title + "</h2><p>" + definition
                + "</p></figcaption>");
    }

    private static void table(Writer out, String caption, String... columns) throws IOException {
        out.write("<div class=\"scroll\" tabindex=\"0\"><table><caption>" + caption + "</caption><thead><tr>");
        for (String column : columns) out.write("<th scope=\"col\">" + column + "</th>");
        out.write("</tr></thead><tbody>");
    }

    private static void notes(Writer out, String observation, String limit, String question) throws IOException {
        out.write("</tbody></table></div><p class=\"insight\">" + observation + "</p><div class=\"notes\"><p><b>Ограничение.</b> "
                + limit + "</p><p><b>Следующий вопрос.</b> " + question + "</p></div></figure>");
    }

    private static void amounts(Writer out, List<Period> periods, Map<Bucket, JsonNode> rows,
                                boolean sales, String unit) throws IOException {
        String kind = sales ? "sale" : "cancellation";
        BigDecimal peak = ZERO, total = ZERO, orders = ZERO;
        BigDecimal fullPeak = ZERO;
        YearMonth peakMonth = null;
        for (Period p : periods) {
            JsonNode row = rows.get(new Bucket(p.first(), kind));
            BigDecimal amount = value(row, "total_amount").abs();
            peak = peak.max(amount);
            total = total.add(amount);
            orders = orders.add(value(row, "order_count"));
            if (!p.partial() && amount.compareTo(fullPeak) > 0) {
                fullPeak = amount;
                peakMonth = p.first();
            }
        }
        figure(out, sales ? "sales" : "cancellations", sales ? "Положительные продажи по месяцам" : "Отмены по месяцам",
                sales ? "Сумма товарных строк положительных заказов. Один счёт даёт один заказ."
                        : "Модуль суммы отрицательных событий в месяце оформления отмены. Длина полосы отражает объём отмен.");
        table(out, "Полосы сравнивают месячные суммы. Для пустых месяцев внутри покрытия показан ноль.",
                "Месяц", (sales ? "Сумма" : "Модуль суммы") + ", " + unit, "Заказы", "Товарные строки", "Покупатели с ID");
        for (Period p : periods) {
            JsonNode row = rows.get(new Bucket(p.first(), kind));
            BigDecimal amount = value(row, "total_amount").abs();
            out.write("<tr><th scope=\"row\">" + p.label() + "</th><td>" + number(amount) + bar(amount, peak)
                    + "</td><td>" + number(value(row, "order_count")) + "</td><td>" + number(value(row, "product_line_count"))
                    + "</td><td>" + number(value(row, "customer_count")) + "</td></tr>");
        }
        String observation = (sales ? "Объём положительных продаж" : "Объём отмен") + " за период — "
                + money(total, unit) + ". Число " + (sales ? "заказов" : "отменных счетов") + " — " + number(orders) + ".";
        if (peakMonth != null) observation += " Максимум среди полных месяцев достигнут в " + peakMonth
                + " и составил " + money(fullPeak, unit) + ".";
        notes(out, observation,
                sales ? "Отмены учитываются отдельно. По этой сумме нельзя определить чистую выручку. Неполные месяцы охватывают только часть периода."
                        : "Связь с исходным заказом неизвестна. Для отмены, зарегистрированной в этом месяце, покупка могла произойти раньше.",
                sales ? "Совпадает ли месяц пиковых продаж с месяцем наибольшего числа заказов?"
                        : "Сохраняется ли пик отмен после пересчёта на один отменный счёт?");
    }

    private static void missingId(Writer out, List<Period> periods, Map<Bucket, JsonNode> rows) throws IOException {
        figure(out, "missing-id", "Какая часть операций осталась без ID",
                "Для каждого месяца и типа операции доля считается отдельно по товарным строкам и по сумме. Для отмен берётся модуль.");
        table(out, "В каждой ячейке указаны доля и её расчёт (без ID / всего). Обозначение «н/д» означает нулевой знаменатель.",
                "Месяц", "Операция", "Товарные строки", "Сумма");
        BigDecimal missing = ZERO, total = ZERO, lineCount = ZERO, missingLines = ZERO;
        for (Period p : periods) {
            for (String kind : List.of("sale", "cancellation")) {
                JsonNode row = rows.get(new Bucket(p.first(), kind));
                BigDecimal partLines = value(row, "missing_customer_line_count"), lines = value(row, "product_line_count");
                BigDecimal partAmount = value(row, "missing_customer_total_amount").abs(), amount = value(row, "total_amount").abs();
                boolean sale = kind.equals("sale");
                out.write("<tr><th scope=\"row\">" + p.label() + "</th><td>" + (sale ? "Продажа" : "Отмена")
                        + "</td>" + rateCell(partLines, lines) + rateCell(partAmount, amount) + "</tr>");
                if (sale) {
                    missing = missing.add(partAmount);
                    total = total.add(amount);
                    missingLines = missingLines.add(partLines);
                    lineCount = lineCount.add(lines);
                }
            }
        }
        notes(out, "По всем положительным продажам доля суммы без ID составляет " + share(missing, total)
                        + ". Доля товарных строк без ID составляет " + share(missingLines, lineCount)
                        + " (" + fraction(missingLines, lineCount) + ").",
                "Число отдельных покупателей среди заказов без ID неизвестно. В расчёт повторных покупок входят только заказы с ID.",
                "Различается ли средняя сумма товарной строки у продаж с ID и без него в одном месяце?");
    }

    private static void repeats(Writer out, Path path) throws IOException {
        figure(out, "repeats", "Возвращение после первой покупки",
                "Повтором считается положительный заказ со временем строго позже первой наблюдаемой покупки и строго до конца горизонта.");
        table(out, "Полосы показывают долю покупателей с повтором среди покупателей с полностью наблюдаемым горизонтом.",
                "Горизонт, дней", "С повтором / с полным окном", "С неполным окном");
        String observation = "Покупателей с полностью наблюдаемым горизонтом нет.";
        for (var row : OrdersDataset.rows(path)) {
            long days = OrdersDataset.count(row, "horizon_days");
            BigDecimal repeated = value(row, "repeat_customers"), eligible = value(row, "eligible_customers");
            BigDecimal censored = value(row, "censored_customers");
            out.write("<tr><th scope=\"row\">" + days + "</th>" + rateCell(repeated, eligible) + "<td>" + number(censored) + "</td></tr>");
            if (days == 30) observation = "За 30 дней повторная покупка наблюдалась у " + number(repeated) + " из "
                    + number(eligible) + " покупателей с полным окном (" + share(repeated, eligible)
                    + "). Ещё " + number(censored) + " имели неполное окно.";
        }
        notes(out, observation, "Первое появление ID может приходиться на середину истории клиента. Состав доступной аудитории меняется с длиной горизонта.",
                "Сохраняется ли разница между горизонтами при сравнении одних и тех же покупателей с полным 90-дневным окном?");
    }

    private static void cohorts(Writer out, Path path, LocalDateTime until) throws IOException {
        figure(out, "cohorts", "Активность когорт по возрасту",
                "Когорта объединяет покупателей по месяцу первой наблюдаемой положительной покупки. Возраст 0 — месяц входа, возраст 1 — следующий календарный месяц.");
        BigDecimal activeAtOne = ZERO, buyersAtOne = ZERO;
        long eligibleCohorts = 0;
        try (var reader = ArtifactFiles.reader(path)) {
            var row = OrdersDataset.nextRow(reader);
            out.write("<div class=\"scroll\" tabindex=\"0\"><table class=\"heat\"><caption>Темнее — выше доля активных. Под долей указаны активные / размер когорты. Штриховка (н/д) означает неполный месяц. Пустое место справа — за пределами периода.</caption><thead><tr><th scope=\"col\">Когорта</th>");
            if (row != null) {
                YearMonth first = YearMonth.parse(row.required("cohort_month").asText());
                long maxAge = first.until(YearMonth.from(until.minusNanos(1)), ChronoUnit.MONTHS);
                for (long i = 0; i <= maxAge; i++) out.write("<th scope=\"col\">" + i + "</th>");
            }
            out.write("</tr></thead><tbody>");
            YearMonth previous = null;
            while (row != null) {
                YearMonth cohort = YearMonth.parse(row.required("cohort_month").asText());
                if (!cohort.equals(previous)) {
                    if (previous != null) out.write("</tr>");
                    out.write("<tr><th scope=\"row\">" + cohort + "<small>n = " + number(value(row, "cohort_customers")) + "</small></th>");
                    previous = cohort;
                }
                if (row.required("status").asText().equals("complete")) {
                    BigDecimal active = value(row, "active_customers"), buyers = value(row, "cohort_customers");
                    int shade = active.multiply(BigDecimal.valueOf(4)).divideToIntegralValue(buyers).intValueExact();
                    out.write("<td class=\"shade" + shade + "\">" + share(active, buyers) + "<small>" + fraction(active, buyers) + "</small></td>");
                    if (OrdersDataset.count(row, "age_months") == 1) {
                        activeAtOne = activeAtOne.add(active);
                        buyersAtOne = buyersAtOne.add(buyers);
                        eligibleCohorts++;
                    }
                } else {
                    out.write("<td class=\"unknown\">н/д</td>");
                }
                row = OrdersDataset.nextRow(reader);
            }
            if (previous != null) out.write("</tr>");
        }
        notes(out, "В возрасте 1 месяц доля активных составила " + share(activeAtOne, buyersAtOne) + " ("
                        + fraction(activeAtOne, buyersAtOne) + "). Когорт с полным месяцем этого возраста — " + eligibleCohorts + ".",
                "Участие определяется первой доступной покупкой. Сравнение при одном возрасте учитывает только полностью наблюдаемые месяцы активности.",
                "Сохраняется ли различие между когортами, если сравнить их сначала в возрасте одного месяца, затем в возрасте двух?");
    }

    private static void concentration(Writer out, Path path, String unit) throws IOException {
        figure(out, "concentration", "Доля продаж у крупнейших покупателей",
                "Покупатели с ID упорядочены по положительным продажам за весь период. Размер верхней группы округляется вверх, равенство на границе разрешается по ID.");
        table(out, "Одна сумма группы сопоставляется с двумя базами, в " + unit + ".",
                "Верхняя группа", "Покупатели группы / с ID", "От продаж с ID", "От всех продаж");
        String observation = "Идентифицированных покупателей нет.";
        for (var row : OrdersDataset.rows(path)) {
            long top = OrdersDataset.count(row, "top_percent");
            BigDecimal buyers = value(row, "top_buyers"), eligible = value(row, "eligible_buyers");
            BigDecimal part = value(row, "top_sales"), known = value(row, "known_sales"), all = value(row, "all_sales");
            out.write("<tr><th scope=\"row\">" + top + " %</th><td>" + fraction(buyers, eligible)
                    + "</td>" + rateCell(part, known) + rateCell(part, all) + "</tr>");
            if (top == 10) observation = "Верхняя группа 10 % насчитывает " + number(buyers) + " из " + number(eligible)
                    + " покупателей с ID. На неё приходится " + money(part, unit) + ", или " + share(part, known)
                    + " продаж с ID и " + share(part, all) + " всех положительных продаж.";
        }
        notes(out, observation, "Рейтинг использует весь период. Для решения на более раннюю дату состав верхней группы нужно вычислить заново.",
                "Какую долю продаж следующего месяца обеспечивают покупатели, попавшие в верхние 10 % по предыдущим месяцам?");
    }
}
