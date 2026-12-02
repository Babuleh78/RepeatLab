package io.repeatlab.ingestion;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Rebuild the invoice ledger from data rows dated within the operator's reporting interval. */
record ReportHistory(List<OrdersDataset.Order> orders, Map<String, Object> audit) {
    static ReportHistory read(RawDataset raw, CleaningPolicy policy, LocalDateTime from, LocalDateTime until)
            throws IOException {
        StrictJson.require(from.isBefore(until), "Expected a nonempty report period");
        ExactEventTime start = ExactEventTime.of(from), end = ExactEventTime.of(until);
        EventNormalizer normalizer = new EventNormalizer();
        Map<String, InvoiceState> invoices = new HashMap<>();
        Counts counts = new Counts();
        raw.rows(row -> {
            ExactEventTime time = EventNormalizer.readTime(row, raw.dateSystem);
            if (time == null) { counts.undated++; return; }
            if (time.compareTo(start) < 0) { counts.before++; return; }
            if (time.compareTo(end) >= 0) { counts.after++; return; }
            var event = normalizer.normalize(row, time);
            counts.observe(row, event);
            if (event.invoice() != null)
                invoices.computeIfAbsent(event.invoice(), ignored -> new InvoiceState()).add(event, policy);
        });

        // Wait for every in-period line, including service lines, before deciding invoice membership.
        Map<String, Basket> products = new HashMap<>();
        long digitLimit = ActivityAmount.digitLimit();
        raw.rows(row -> {
            ExactEventTime time = EventNormalizer.readTime(row, raw.dateSystem);
            if (time == null || time.compareTo(start) < 0 || time.compareTo(end) >= 0) return;
            var event = normalizer.normalize(row, time);
            InvoiceState invoice = invoices.get(event.invoice());
            if (invoice == null || invoice.invalid || !invoice.conflicts.isEmpty()) { counts.quarantined++; return; }
            if (policy.service(event.stock())) { counts.service++; return; }
            products.computeIfAbsent(event.invoice(), ignored -> new Basket()).add(event, digitLimit);
            counts.product++;
        });
        List<OrdersDataset.Order> orders = new ArrayList<>(products.size());
        for (var entry : products.entrySet()) {
            String id = entry.getKey();
            InvoiceState invoice = invoices.get(id);
            Basket basket = entry.getValue();
            counts.duplicateExcess += basket.lines - basket.distinctLines.size();
            orders.add(new OrdersDataset.Order(id, invoice.customer, LocalDateTime.parse(invoice.time.formatted()),
                    invoice.kind, basket.lines, basket.quantity, basket.stocks.size(), basket.amount.toString()));
            if ("sale".equals(invoice.kind)) counts.sales++; else counts.cancellations++;
        }
        orders.sort(Comparator.comparing(OrdersDataset.Order::invoice, OrdersDataset.CODEPOINT));
        StrictJson.require(raw.dataRows == counts.inPeriod + counts.undated + counts.before + counts.after
                && counts.inPeriod == counts.product + counts.service + counts.quarantined,
                "Incomplete report row accounting");
        return new ReportHistory(List.copyOf(orders), counts.audit(raw.dataRows));
    }

    private static final class Basket {
        // The invoice, customer, exact time and operation are constant within an accepted basket.
        private record Line(String stock, BigInteger units, BigDecimal price) {}
        private final Set<String> stocks = new HashSet<>();
        private final Set<Line> distinctLines = new HashSet<>();
        private BigInteger quantity = BigInteger.ZERO;
        private BigDecimal amount;
        private long lines;

        void add(EventNormalizer.Event event, long digitLimit) throws IOException {
            lines++;
            stocks.add(event.stock());
            distinctLines.add(new Line(event.stock(), event.quantity(), event.price().stripTrailingZeros()));
            quantity = quantity.add(event.quantity());
            amount = ActivityAmount.add(amount, event.price(), event.quantity(), digitLimit);
        }
    }

    private static final class Counts {
        private long before, after, undated, inPeriod, missingCustomer, quarantined, service, product, sales, cancellations;
        private long duplicateExcess;
        private final Map<String, Long> missing = new TreeMap<>();
        private LocalDate earliest, latest;

        Counts() { Profile.FIELDS.forEach(field -> missing.put(field, 0L)); }

        void observe(RawDataset.Row row, EventNormalizer.Event event) {
            inPeriod++;
            if (event.flags().contains("MISSING_CUSTOMER_ID")) missingCustomer++;
            for (String field : Profile.FIELDS)
                if (row.field(field).empty()) missing.merge(field, 1L, Long::sum);
            LocalDate date = event.time().date();
            if (earliest == null || date.isBefore(earliest)) earliest = date;
            if (latest == null || date.isAfter(latest)) latest = date;
        }

        Map<String, Object> audit(long sourceRows) {
            return Json.object("source_data_rows", sourceRows, "in_period_rows", inPeriod,
                    "before_period_rows", before, "after_period_rows", after, "undated_rows", undated,
                    "missing_customer_rows", missingCustomer, "missing_by_field", Map.copyOf(missing),
                    "min_date", earliest == null ? null : earliest.toString(),
                    "max_date", latest == null ? null : latest.toString(),
                    "quarantined_rows", quarantined, "service_rows", service, "product_rows", product,
                    "possible_duplicate_excess_product_rows", duplicateExcess,
                    "sale_orders", sales, "cancellation_orders", cancellations);
        }
    }
}
