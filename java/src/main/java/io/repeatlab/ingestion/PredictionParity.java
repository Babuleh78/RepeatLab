package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;

/** Check the exported trees against scikit-learn without publishing training keys or scores. */
record PredictionParity(long rows, double maximumError) {
    static final double TOLERANCE = 1e-12;

    private record Layout(LocalDateTime time, List<Integer> windows, int scale, long ageDays) {}

    static PredictionParity verify(Path input, Path predictions, DevelopmentCalendar calendar,
                                   BoostingModel model) throws IOException {
        JsonNode audit = StrictJson.read(input.resolve("audit.json")).get("snapshots");
        require(audit.isArray() && audit.size() == calendar.snapshots().size(), "Unexpected snapshot count");
        var layouts = new HashMap<String, Layout>();
        long total = 0, positives = 0;
        int observed = 1;
        for (int i = 0; i < audit.size(); i++) {
            var snap = audit.get(i);
            LocalDateTime time = calendar.snapshots().get(i);
            String key = DevelopmentCalendar.format(time);
            equalText(snap, "snapshot_time", key);
            var windows = ActivityHistory.completeWindows(calendar.from(), time);
            int scale = (int) StrictJson.integer(snap.get("decimal_scale"), 0, 38);
            layouts.put(key, new Layout(time, windows, scale, Duration.between(calendar.from(), time).toDays()));
            long n = OrdersDataset.count(snap, "customers");
            StrictJson.integer(snap.get("complete_labels"), n, n);
            total = Math.addExact(total, n);
            positives = Math.addExact(positives, StrictJson.integer(snap.get("positive_labels"), 0, n));
            if (n > 0) observed = Math.max(observed, 1 + 2 * windows.size());
        }
        var data = model.metadata();
        StrictJson.integer(data.get("training_rows"), total, total);
        StrictJson.integer(data.get("training_positives"), positives, positives);
        StrictJson.integer(data.get("training_snapshots"), audit.size(), audit.size());
        require(data.get("observed_features").size() == observed, "Unexpected model feature projection");
        long count = 0;
        double max = 0;
        try (var features = ArtifactFiles.reader(input.resolve("features.jsonl"));
             var reference = ArtifactFiles.reader(predictions)) {
            String line;
            while ((line = features.readLine()) != null) {
                var fields = StrictJson.parse(line);
                String stamp = StrictJson.text(fields.get("snapshot_time"));
                Layout layout = layouts.get(stamp);
                require(layout != null, "Unknown parity snapshot");
                var row = ScoringInput.parseRow(fields, layout.time(), layout.windows(), layout.scale(), layout.ageDays());
                String expected = reference.readLine();
                require(expected != null, "Missing reference prediction");
                var record = StrictJson.parse(expected);
                StrictJson.keys(record, "snapshot_time", "customer_id", "p_purchase");
                equalText(record, "snapshot_time", stamp);
                equalText(record, "customer_id", row.customer());
                var p = record.get("p_purchase");
                require(p.isNumber() && p.doubleValue() >= 0 && p.doubleValue() <= 1, "Invalid reference probability");
                double error = Math.abs(p.doubleValue() - model.probability(row.values()));
                require(error <= TOLERANCE, "Java and Python predictions disagree");
                max = Math.max(error, max);
                count++;
            }
            require(reference.readLine() == null && count == total, "Inconsistent parity count");
        }
        return new PredictionParity(count, max);
    }
}
