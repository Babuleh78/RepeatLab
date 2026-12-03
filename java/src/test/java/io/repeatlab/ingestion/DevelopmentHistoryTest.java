package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.WorkbookFixture.header;
import static io.repeatlab.ingestion.WorkbookFixture.number;
import static io.repeatlab.ingestion.WorkbookFixture.text;
import static io.repeatlab.ingestion.WorkbookFixture.write;
import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DevelopmentHistoryTest {
    private static String row(int n, String invoice, String customer, String when, String units, String price) {
        return "<row r=\"" + n + "\">" + text("A" + n, invoice) + text("B" + n, "P") + text("C" + n, "Item")
                + number("D" + n, units) + text("E" + n, when) + number("F" + n, price) + text("G" + n, customer)
                + text("H" + n, "Testland") + "</row>";
    }

    @Test void tracksUnsortedCollisionsAtEveryBoundaryAndOnlySumsEligibleLines(@TempDir Path temp) throws Exception {
        var dates = List.of(day("2010-02-01"), day("2010-02-20"), day("2010-03-10"));
        Path book = write(temp.resolve("book.xlsx"), false, header()
                + row(2, "S", "later", "2010-03-10", "1", "1E90")
                + row(3, "S", "later", "2010-02-04", "1", "10")
                + row(4, "S", "first", "2010-01-31T23:59:59.9999999", "2", "0.335")
                + row(5, "S", "later", "2010-03-12", "1", "8")
                + row(6, "S", "later", "2010-02-25", "1", "8")
                + row(7, "S", "first", "2010-01-31T23:59:59.9999999", "1", "0.335")
                + row(8, "S", "later", "2010-03-10", "1", "1E90")
                + row(9, "P2", "first", "2010-02-01", "1", "3")
                + row(10, "", "absent", "2010-03-05", "1", "1")
                + row(11, "bad-date", "outside", "unavailable", "1", "1")
                + row(12, "outside", "outside", "2010-03-20", "1E100001", "1"));
        Path config = Files.writeString(temp.resolve("config.json"), "{\"policy_version\":\"clean-v1\",\"service_codes\":[]}");
        Path input = temp.resolve("raw");
        try (var quiet = new PrintStream(OutputStream.nullOutputStream())) {
            assertEquals(2, Main.run(new String[]{"ingest", "--input", book.toString(), "--output", input.toString()},
                    quiet, quiet));
        }
        Path stage = Files.createDirectory(temp.resolve("stage"));
        var raw = new RawDataset(input, stage);
        var history = DevelopmentHistory.read(raw, CleaningPolicy.read(config), day("2010-01-01"), day("2010-03-20"), dates);
        raw.releaseSnapshot();
        for (int i = 0; i < dates.size(); i++) {
            var features = new StringWriter();
            var labels = new StringWriter();
            var snapshot = history.writeSnapshot(dates.get(i), stage, features, labels);
            assertEquals(List.of("first"), snapshot.customers());
            assertEquals(1, snapshot.undatedRows());
            assertEquals(i > 0 ? 1 : 0, snapshot.missingInvoiceRows());
            assertEquals(i > 0 ? 1 : 0, snapshot.quarantinedHistoryInvoices());
            assertEquals(1, snapshot.quarantinedTargetInvoices());
            var feature = StrictJson.parse(features.toString());
            var label = StrictJson.parse(labels.toString());
            assertEquals(List.of("1.005", "3", "0").get(i), feature.get("sales_amount_30d").asText());
            assertEquals(List.of(0L, 19L, 37L).get(i).longValue(), feature.get("recency_days").longValue());
            assertEquals(i == 0 ? 1L : 0L, snapshot.positives());
            assertEquals(i == 0 ? "complete" : "censored", label.get("status").asText());
            if (i == 0) assertEquals(1, label.get("label").intValue());
            else assertTrue(label.get("label").isNull());
        }
        try (var files = Files.list(stage)) { assertEquals(0, files.count()); }
    }

    private static LocalDateTime day(String day) { return LocalDate.parse(day).atStartOfDay(); }
}
