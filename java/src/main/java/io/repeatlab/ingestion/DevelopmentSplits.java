package io.repeatlab.ingestion;

import java.io.IOException;
import java.io.Writer;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/** Assign keys to expanding folds using dates alone, independently of target values. */
final class DevelopmentSplits {
    private static final class Counts {
        long train, validation, immatureTrain;
    }

    private final NavigableMap<LocalDateTime, Counts> folds = new TreeMap<>();

    DevelopmentSplits(List<LocalDateTime> cutoffs) {
        for (LocalDateTime cutoff : cutoffs) folds.put(cutoff, new Counts());
    }

    void write(Writer writer, LocalDateTime snapshot, LocalDateTime labelEnd, boolean complete,
               List<String> customers) throws IOException {
        String time = DevelopmentCalendar.format(snapshot), available = DevelopmentCalendar.format(labelEnd);
        for (var entry : folds.tailMap(snapshot, true).entrySet()) {
            LocalDateTime cutoff = entry.getKey();
            Counts counts = entry.getValue();
            boolean validation = snapshot.equals(cutoff);
            if (validation) {
                if (!complete) continue;
                counts.validation += customers.size();
            } else if (labelEnd.isAfter(cutoff) || !complete) {
                counts.immatureTrain += customers.size();
                continue;
            } else {
                counts.train += customers.size();
            }
            String fold = DevelopmentCalendar.format(cutoff);
            String role = validation ? "validation" : "train";
            for (String customer : customers) {
                Json.line(writer, Json.object("fold_id", fold, "role", role, "customer_id", customer,
                        "snapshot_time", time, "label_available_at", available));
            }
        }
    }

    List<Map<String, Object>> audit() {
        List<Map<String, Object>> result = new ArrayList<>();
        folds.forEach((cutoff, counts) -> result.add(Json.object("fold_id", DevelopmentCalendar.format(cutoff),
                "train_rows", counts.train, "validation_rows", counts.validation,
                "immature_train_rows", counts.immatureTrain)));
        return result;
    }
}
