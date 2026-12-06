package io.repeatlab.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Snapshot dates and prediction cutoffs in the source journal's time scale. */
record DevelopmentCalendar(LocalDateTime from, LocalDateTime until, List<LocalDateTime> snapshots,
                           List<LocalDateTime> validations) {
    static final int HORIZON_DAYS = 30;

    static DevelopmentCalendar read(Path path) throws IOException {
        return parse(StrictJson.read(path.toRealPath()));
    }

    static DevelopmentCalendar parse(JsonNode node) throws IOException {
        StrictJson.keys(node, "schema_version", "observed_from", "observed_until", "snapshot_times", "validation_times");
        StrictJson.version(node);
        LocalDateTime from = time(node.get("observed_from")), until = time(node.get("observed_until"));
        StrictJson.require(from.isBefore(until), "Expected a nonempty observation interval");
        List<LocalDateTime> snapshots = dates(node.get("snapshot_times"));
        List<LocalDateTime> validations = dates(node.get("validation_times"));
        StrictJson.require(!snapshots.getFirst().isBefore(from) && !snapshots.getLast().isAfter(until),
                "Snapshot outside the observation interval");
        StrictJson.require(snapshots.getLast().plusDays(HORIZON_DAYS).getYear() <= 9999,
                "Label end outside the supported calendar");
        StrictJson.require(new HashSet<>(snapshots).containsAll(validations), "Validation date missing from snapshots");
        return new DevelopmentCalendar(from, until, snapshots, validations);
    }

    private static List<LocalDateTime> dates(JsonNode array) throws IOException {
        StrictJson.require(array.isArray() && !array.isEmpty(), "Expected a nonempty date list");
        List<LocalDateTime> result = new ArrayList<>();
        for (JsonNode value : array) {
            LocalDateTime date = time(value);
            StrictJson.require(result.isEmpty() || result.getLast().isBefore(date),
                    "Calendar dates must be unique and increasing");
            result.add(date);
        }
        return List.copyOf(result);
    }

    private static LocalDateTime time(JsonNode node) throws IOException {
        try { return ObservedOrdersArguments.parseBound(StrictJson.text(node)); }
        catch (DateTimeParseException invalid) { throw new DiagnosticFailure("Invalid local timestamp in calendar"); }
    }

    static String format(LocalDateTime time) { return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(time); }

    Map<String, Object> canonical() {
        return Json.object("schema_version", 1, "observed_from", format(from), "observed_until", format(until),
                "snapshot_times", snapshots.stream().map(DevelopmentCalendar::format).toList(),
                "validation_times", validations.stream().map(DevelopmentCalendar::format).toList());
    }
}
