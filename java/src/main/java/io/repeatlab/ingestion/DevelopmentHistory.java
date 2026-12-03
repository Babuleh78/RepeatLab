package io.repeatlab.ingestion;

import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Reconstructs accepted orders at multiple event-time boundaries from one verified input. */
final class DevelopmentHistory {
    record SnapshotResult(List<String> customers, long positives, long undatedRows, long missingInvoiceRows,
                          long quarantinedHistoryInvoices, long quarantinedTargetInvoices,
                          List<Integer> completeWindows, ActivityAnalytics.Result analytics) {}

    private record Window(int index, LocalDateTime time, ExactEventTime cutoff, LocalDateTime labelEnd,
                          ExactEventTime availableEnd, boolean complete, List<Integer> completeDays) {
        int longestComplete() { return completeDays.isEmpty() ? 0 : completeDays.getLast(); }
    }

    // At its earliest exact event time, an invoice can still qualify as an order. At the second
    // distinct time the invoice is permanently conflicted. This remains true for unsorted raw rows.
    private static final class Invoice {
        InvoiceState first = new InvoiceState();
        ExactEventTime second;
        BitSet laterTargets;
        BigDecimal amount;

        void add(EventNormalizer.Event event, CleaningPolicy policy, List<Window> windows) {
            ExactEventTime time = event.time();
            if (first.time != null) {
                int order = time.compareTo(first.time);
                if (order != 0) {
                    ExactEventTime later = order < 0 ? first.time : time;
                    if (second == null || later.compareTo(second) != 0) {
                        if (second == null || later.compareTo(second) < 0) second = later;
                        if (laterTargets == null) laterTargets = new BitSet();
                        // Keep only target-window membership of later rows for quarantine counts.
                        for (Window w : windows) {
                            if (later.compareTo(w.cutoff) < 0) break;
                            if (later.compareTo(w.availableEnd) < 0) laterTargets.set(w.index);
                        }
                    }
                    if (order > 0) return;
                    first = new InvoiceState();
                }
            }
            first.add(event, policy);
        }

        boolean invalidBefore(ExactEventTime bound) {
            return first.invalid || !first.conflicts.isEmpty() || (second != null && second.compareTo(bound) < 0);
        }

        boolean needsAmount(List<Window> windows) {
            for (Window w : windows) {
                if (first.time.compareTo(w.cutoff) >= 0) continue;
                if (invalidBefore(w.cutoff)) break;
                ActivityHistory.Purchase purchase = ActivityHistory.purchaseAt(first, w.cutoff);
                if (purchase != null && purchase.firstWindowDays() <= w.longestComplete()) return true;
            }
            return false;
        }
    }

    private final Map<String, Invoice> invoices = new HashMap<>();
    private final List<Window> windows;
    private final long[] missingByEnd;
    private long undated;

    private DevelopmentHistory(List<Window> windows) {
        this.windows = windows;
        missingByEnd = new long[windows.size()];
    }

    static DevelopmentHistory read(RawDataset raw, CleaningPolicy policy, LocalDateTime from, LocalDateTime until,
                                   List<LocalDateTime> snapshots) throws IOException {
        StrictJson.require(!snapshots.isEmpty(), "Missing snapshot dates");
        List<Window> windows = new ArrayList<>();
        for (LocalDateTime t : snapshots) {
            StrictJson.require(!from.isAfter(t) && !t.isAfter(until)
                    && (windows.isEmpty() || windows.getLast().time.isBefore(t)), "Invalid snapshot dates");
            LocalDateTime end = t.plusDays(DevelopmentCalendar.HORIZON_DAYS);
            StrictJson.require(end.getYear() <= 9999, "Label end outside the supported calendar");
            boolean complete = !until.isBefore(end);
            windows.add(new Window(windows.size(), t, ExactEventTime.of(t), end,
                    ExactEventTime.of(complete ? end : until), complete, ActivityHistory.completeWindows(from, t)));
        }
        var result = new DevelopmentHistory(List.copyOf(windows));
        ExactEventTime lower = ExactEventTime.of(from), upper = windows.getLast().availableEnd;
        var normalizer = new EventNormalizer();
        raw.rows(row -> {
            ExactEventTime time = EventNormalizer.readTime(row, raw.dateSystem);
            if (time == null) { result.undated++; return; }
            if (time.compareTo(upper) >= 0) return;
            StrictJson.require(time.compareTo(lower) >= 0, "Event predates the declared observation start");
            var event = normalizer.normalize(row, time);
            if (event.invoice() == null) {
                for (Window w : windows) {
                    if (time.compareTo(w.availableEnd) < 0) result.missingByEnd[w.index]++;
                }
            } else {
                result.invoices.computeIfAbsent(event.invoice(), ignored -> new Invoice()).add(event, policy, windows);
            }
        });

        long digitLimit = ActivityAmount.digitLimit();
        Map<String, Invoice> monetary = new HashMap<>();
        result.invoices.forEach((id, invoice) -> {
            if (invoice.needsAmount(windows)) monetary.put(id, invoice);
        });
        if (!monetary.isEmpty()) {
            ExactEventTime lastCutoff = windows.getLast().cutoff;
            raw.rows(row -> {
                ExactEventTime time = EventNormalizer.readTime(row, raw.dateSystem);
                if (time == null || time.compareTo(lastCutoff) >= 0) return;
                var event = normalizer.normalize(row, time);
                Invoice invoice = monetary.get(event.invoice());
                if (invoice == null || time.compareTo(invoice.first.time) != 0 || policy.service(event.stock())) return;
                invoice.amount = ActivityAmount.add(invoice.amount, event.price(), event.quantity(), digitLimit);
            });
        }
        return result;
    }

    SnapshotResult writeSnapshot(LocalDateTime t, Path stage, Writer features, Writer labels)
            throws IOException, SQLException {
        Window w = windows.stream().filter(window -> window.time.equals(t)).findFirst().orElseThrow();
        var purchases = new ArrayList<ActivityHistory.Purchase>();
        var customers = new TreeSet<String>(OrdersDataset.CODEPOINT);
        Set<String> futureBuyers = new HashSet<>();
        long invalidHistory = 0, invalidTarget = 0;
        for (Invoice invoice : invoices.values()) {
            InvoiceState first = invoice.first;
            if (first.time.compareTo(w.cutoff) < 0) {
                if (invoice.laterTargets != null && invoice.laterTargets.get(w.index)) invalidTarget++;
                if (invoice.invalidBefore(w.cutoff)) { invalidHistory++; continue; }
                ActivityHistory.Purchase purchase = ActivityHistory.purchaseAt(first, w.cutoff);
                if (purchase != null) {
                    BigDecimal amount = purchase.firstWindowDays() <= w.longestComplete() ? invoice.amount : null;
                    purchases.add(new ActivityHistory.Purchase(purchase.customer(), purchase.recencyDays(),
                            purchase.firstWindowDays(), amount));
                    customers.add(purchase.customer());
                }
            } else if (first.time.compareTo(w.availableEnd) < 0) {
                if (invoice.invalidBefore(w.availableEnd)) invalidTarget++;
                else if (w.complete && first.hasProduct && "sale".equals(first.kind) && first.customer != null)
                    futureBuyers.add(first.customer);
            }
        }
        List<String> keys = List.copyOf(customers);
        Path scratch = Files.createTempDirectory(stage, "snapshot-");
        try {
            var analytics = ActivityAnalytics.run(purchases, w.completeDays, t, scratch);
            String stamp = t.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            String end = w.labelEnd.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            long positives = 0;
            try (var reader = ArtifactFiles.reader(scratch.resolve("activity_features.jsonl"))) {
                for (String id : keys) {
                    String line = reader.readLine();
                    StrictJson.require(line != null, "Missing feature key");
                    var fields = StrictJson.parse(line);
                    StrictJson.require(id.equals(fields.path("customer_id").textValue())
                            && stamp.equals(fields.path("snapshot_time").textValue()), "Feature and label keys differ");
                    features.write(line);
                    features.write('\n');
                    Integer label = null;
                    if (w.complete) {
                        label = futureBuyers.contains(id) ? 1 : 0;
                        positives += label;
                    }
                    Json.line(labels, Json.object("customer_id", id, "snapshot_time", stamp, "label_end", end,
                            "label", label, "status", w.complete ? "complete" : "censored"));
                }
                StrictJson.require(reader.readLine() == null && analytics.rows() == keys.size(), "Unexpected feature key");
            }
            return new SnapshotResult(keys, positives, undated, missingByEnd[w.index], invalidHistory, invalidTarget,
                    w.completeDays, analytics);
        } finally {
            TransactionalOutput.removeTree(scratch);
        }
    }
}
