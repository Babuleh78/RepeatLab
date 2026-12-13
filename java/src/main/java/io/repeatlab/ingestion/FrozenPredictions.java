package io.repeatlab.ingestion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Score each date from its own history, using one fixed model and training prevalence. */
final class FrozenPredictions {
    record Result(List<Map<String, Object>> snapshots, String dataStatus) {}

    private FrozenPredictions() {}

    static Result write(RawDataset raw, CleaningPolicy policy, LocalDateTime from, List<LocalDateTime> times,
                        BoostingModel model, Path stage) throws IOException, SQLException {
        var snapshots = new ArrayList<Map<String, Object>>();
        String version = Json.hash(stage.resolve(BoostingModel.FILE));
        var metadata = model.metadata();
        double b0 = metadata.get("training_positives").doubleValue() / metadata.get("training_rows").doubleValue();
        boolean quarantined = model.status().equals("quarantined");
        Path pending = stage.resolve("predictions.partial");
        try (var writer = Files.newBufferedWriter(pending, StandardOpenOption.CREATE_NEW)) {
            for (var time : times) {
                Path dir = Files.createDirectory(stage.resolve("activity-" + snapshots.size()));
                var history = ActivityHistory.read(raw, policy, from, time);
                var features = ActivityAnalytics.run(history, time, dir);
                var activity = ActivityFeaturesCommand.describe(raw, policy, from, time, history, features, dir);
                Json.write(dir.resolve("manifest.json"), activity.manifest());

                // Use the same manifest, SQL, cleaning policy and row checks as purchase-score.
                var input = ScoringInput.copy(dir, Files.createDirectory(dir.resolve("checked")),
                        model.freezeTime(), model.configHash(), model.sqlHash());
                quarantined |= input.dataStatus().equals("quarantined");
                snapshots.add(PurchaseModelCommand.writeSnapshot(input, model, version, writer, (prediction, row) -> {
                    prediction.put("b0_probability", b0);
                    prediction.put("b1_score", -(int) row.values()[0]); // Validated integer recency in days.
                }));
                TransactionalOutput.removeTree(dir);
            }
        }
        Files.move(pending, stage.resolve("predictions.jsonl"));
        return new Result(List.copyOf(snapshots), quarantined ? "quarantined" : "ok");
    }
}
