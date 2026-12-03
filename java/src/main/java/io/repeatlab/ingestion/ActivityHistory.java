package io.repeatlab.ingestion;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Reconstruct purchases known at the cutoff from the already verified raw snapshot. */
record ActivityHistory(List<Purchase> purchases, List<Integer> completeWindows,
                       long undatedRows, long missingInvoiceRows, long quarantinedInvoices) {
    static final List<Integer> WINDOWS = List.of(7, 30, 90, 180);

    record Purchase(String customer, int recencyDays, int firstWindowDays, BigDecimal amount) {}

    static ActivityHistory read(RawDataset raw, CleaningPolicy policy, LocalDateTime from, LocalDateTime cutoff)
            throws IOException {
        ExactEventTime end = ExactEventTime.of(cutoff);
        EventNormalizer normalizer = new EventNormalizer();
        Ledger ledger = new Ledger();
        ledger.classify(raw, normalizer, policy, ExactEventTime.of(from), end);
        Map<String, Purchase> eligible = ledger.select(end);

        List<Integer> complete = completeWindows(from, cutoff);
        int longest = complete.isEmpty() ? 0 : complete.getLast();
        long digitLimit = ActivityAmount.digitLimit();
        if (eligible.values().stream().anyMatch(p -> p.firstWindowDays() <= longest)) {
            ExactEventTime start = ExactEventTime.of(cutoff.minusDays(longest));
            // Only confirmed, eligible invoices can consume the monetary budget.
            raw.rows(row -> {
                ExactEventTime time = EventNormalizer.readTime(row, raw.dateSystem);
                if (time == null || time.compareTo(start) < 0 || time.compareTo(end) >= 0) return;
                var event = normalizer.normalize(row, time);
                Purchase purchase = eligible.get(event.invoice());
                if (purchase == null || policy.service(event.stock())) return;
                BigDecimal total = ActivityAmount.add(purchase.amount(), event.price(), event.quantity(), digitLimit);
                eligible.put(event.invoice(), new Purchase(purchase.customer(), purchase.recencyDays(),
                        purchase.firstWindowDays(), total));
            });
        }
        return new ActivityHistory(List.copyOf(eligible.values()), complete,
                ledger.undated, ledger.missingInvoice, ledger.quarantined);
    }

    static List<Integer> completeWindows(LocalDateTime from, LocalDateTime cutoff) {
        long coveredDays = ChronoUnit.DAYS.between(from, cutoff);
        return WINDOWS.stream().filter(days -> days <= coveredDays).toList();
    }

    // Called with a valid invoice observed strictly before cutoff.
    static Purchase purchaseAt(InvoiceState invoice, ExactEventTime cutoff) {
        if (!invoice.hasProduct || invoice.customer == null || !"sale".equals(invoice.kind)) return null;
        int dateDifference = Math.toIntExact(cutoff.date().toEpochDay() - invoice.time.date().toEpochDay());
        int timeDifference = cutoff.secondsOfDay().compareTo(invoice.time.secondsOfDay());
        int fullDays = dateDifference - (timeDifference < 0 ? 1 : 0);
        // Compare exact instants before flooring recency; the window includes its left endpoint.
        int ceilingDays = dateDifference + (timeDifference > 0 ? 1 : 0);
        for (int days : WINDOWS) {
            if (ceilingDays <= days) return new Purchase(invoice.customer, fullDays, days, null);
        }
        return null;
    }

    private static final class Ledger {
        private final Map<String, InvoiceState> invoices = new HashMap<>();
        private long undated, missingInvoice, quarantined;

        void classify(RawDataset raw, EventNormalizer normalizer, CleaningPolicy policy,
                      ExactEventTime from, ExactEventTime cutoff) throws IOException {
            raw.rows(row -> {
                ExactEventTime time = EventNormalizer.readTime(row, raw.dateSystem);
                if (time == null) { undated++; return; }
                if (time.compareTo(cutoff) >= 0) return;
                StrictJson.require(time.compareTo(from) >= 0, "Event predates the declared observation start");
                var event = normalizer.normalize(row, time);
                if (event.invoice() == null) { missingInvoice++; return; }
                invoices.computeIfAbsent(event.invoice(), ignored -> new InvoiceState()).add(event, policy);
            });
        }

        Map<String, Purchase> select(ExactEventTime cutoff) {
            var eligible = new HashMap<String, Purchase>();
            for (var entry : invoices.entrySet()) {
                InvoiceState invoice = entry.getValue();
                if (invoice.invalid || !invoice.conflicts.isEmpty()) { quarantined++; continue; }
                Purchase purchase = purchaseAt(invoice, cutoff);
                if (purchase != null) eligible.put(entry.getKey(), purchase);
            }
            invoices.clear();
            return eligible;
        }
    }
}
