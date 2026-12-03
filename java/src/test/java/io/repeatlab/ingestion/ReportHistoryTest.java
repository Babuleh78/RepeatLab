package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.WorkbookFixture.header;
import static io.repeatlab.ingestion.WorkbookFixture.number;
import static io.repeatlab.ingestion.WorkbookFixture.text;
import static io.repeatlab.ingestion.WorkbookFixture.write;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportHistoryTest {
    private static String row(int n, String id, String stock, String customer, String time, String units, String price) {
        return "<row r=\"" + n + "\">" + text("A" + n, id) + text("B" + n, stock) + text("C" + n, "Item")
                + number("D" + n, units) + text("E" + n, time) + number("F" + n, price) + text("G" + n, customer)
                + text("H" + n, "Testland") + "</row>";
    }

    @Test void slicesBeforeInvoiceValidationAndBalancesEveryRow(@TempDir Path temp) throws Exception {
        String from = "2010-01-01T00:00:00", until = "2010-02-01T00:00:00";
        String last = "2010-01-31T23:59:59.9999998";
        Path book = write(temp.resolve("book.xlsx"), false, header()
                + row(2, "S", "P", "0007", from, "2", "0.1000")
                + row(3, "S", "P", "0007", from, "2", "0.10")
                + row(4, "S", "FEE", "0007", from, "1", "99")
                + row(5, "S", "P", "EARLY", "2009-12-31T23:59:59.9999999", "2", "0.1")
                + row(6, "S", "P", "LATE", until, "1E+100001", "0.1")
                + row(7, "C1", "P", "", last, "-3", "0.3350")
                + row(8, "S2", "FEE", "B", from, "0", "1")
                + row(9, "S2", "P", "B", from, "1", "5")
                + row(10, "S3", "FEE", "B", from, "1", "12")
                + row(11, "S", "P", "UNKNOWN", "undated", "1", "12")
                + row(12, "", "P", "B", from, "1", "2"));
        Path rawPath = temp.resolve("raw");
        try (var quiet = new PrintStream(new ByteArrayOutputStream())) {
            assertEquals(2, Main.run(new String[]{"ingest", "--input", book.toString(), "--output", rawPath.toString()},
                    quiet, quiet));
        }
        Path config = Files.writeString(temp.resolve("config.json"), "{\"policy_version\":\"clean-v1\",\"service_codes\":[\"FEE\"]}");
        CleaningPolicy policy = CleaningPolicy.read(config);
        RawDataset raw = new RawDataset(rawPath, Files.createDirectory(temp.resolve("stage")));
        var result = ReportHistory.read(raw, policy, LocalDateTime.parse(from), LocalDateTime.parse(until));
        assertEquals(List.of(
                new OrdersDataset.Order("C1", null, LocalDateTime.parse("2010-01-31T23:59:59.999999"), "cancellation",
                        1, BigInteger.valueOf(-3), 1, "-1.0050"),
                new OrdersDataset.Order("S", "0007", LocalDateTime.parse(from), "sale", 2, BigInteger.valueOf(4), 1, "0.4000")),
                result.orders());
        var counts = result.audit();
        assertEquals(11L, counts.get("source_data_rows"));
        assertEquals(8L, counts.get("in_period_rows"));
        for (String key : List.of("before_period_rows", "after_period_rows", "undated_rows", "missing_customer_rows",
                "sale_orders", "cancellation_orders")) assertEquals(1L, counts.get(key), key);
        assertEquals(3L, counts.get("product_rows"));
        assertEquals(1L, counts.get("possible_duplicate_excess_product_rows"));
        assertEquals(2L, counts.get("service_rows"));
        assertEquals(3L, counts.get("quarantined_rows"));
        assertEquals("2010-01-01", counts.get("min_date"));
        assertEquals("2010-01-31", counts.get("max_date"));
        var empty = ReportHistory.read(raw, policy, LocalDateTime.parse("2008-01-01T00:00:00"),
                LocalDateTime.parse("2009-01-01T00:00:00"));
        assertTrue(empty.orders().isEmpty());
        assertEquals(0L, empty.audit().get("in_period_rows"));
        assertNull(empty.audit().get("max_date"));
        raw.releaseSnapshot();
    }
}
