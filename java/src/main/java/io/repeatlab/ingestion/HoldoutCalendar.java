package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

record HoldoutCalendar(LocalDateTime from, List<LocalDateTime> times) {
    static HoldoutCalendar read(JsonNode calendar, LocalDateTime freeze) throws IOException {
        StrictJson.keys(calendar, "schema_version", "observed_from", "snapshot_times");
        StrictJson.version(calendar);
        return parse(calendar, freeze);
    }

    static HoldoutCalendar parse(JsonNode node, LocalDateTime freeze) throws IOException {
        LocalDateTime from = time(node.get("observed_from"));
        JsonNode dates = node.get("snapshot_times");
        require(dates.isArray() && dates.size() == 3, "Expected three holdout dates");
        var times = new ArrayList<LocalDateTime>();
        for (var value : dates) {
            var t = time(value);
            require(!t.isBefore(freeze) && !t.isBefore(from)
                    && (times.isEmpty() || t.isAfter(times.getLast())), "Invalid holdout chronology");
            require(t.plusDays(DevelopmentCalendar.HORIZON_DAYS).getYear() <= 9999, "Invalid horizon boundary");
            times.add(t);
        }
        return new HoldoutCalendar(from, List.copyOf(times));
    }

    static LocalDateTime time(JsonNode node) throws IOException {
        String text = StrictJson.text(node);
        var time = ObservedOrdersArguments.parseBound(text);
        require(text.equals(DevelopmentCalendar.format(time)), "Expected a canonical timestamp");
        return time;
    }

    List<String> stamps() { return times.stream().map(DevelopmentCalendar::format).toList(); }

    void requireComplete(LocalDateTime until) throws IOException {
        require(!until.isBefore(times.getLast().plusDays(DevelopmentCalendar.HORIZON_DAYS)),
                "Incomplete holdout coverage. All three 30-day outcomes are required.");
    }
}
