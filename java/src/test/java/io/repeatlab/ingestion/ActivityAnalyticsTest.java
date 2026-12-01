package io.repeatlab.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ActivityAnalyticsTest {
    private static final LocalDateTime CUTOFF = LocalDateTime.parse("2020-04-15T12:00:00.123456");

    @Test void countsEachOrderAcrossBatchesAndRetainsNullAndZero(@TempDir Path stage) throws Exception {
        var purchases = new ArrayList<ActivityHistory.Purchase>();
        String customer = "O'Brien";
        for (int i = 0; i < 1024; i++) {
            purchases.add(new ActivityHistory.Purchase(customer, 10, 30, new BigDecimal("0.335")));
        }
        purchases.add(new ActivityHistory.Purchase(customer, 15, 30, new BigDecimal("1.220")));
        purchases.add(new ActivityHistory.Purchase("Z", 50, 90, null));
        var history = new ActivityHistory(purchases, List.of(7, 30), 0, 0, 0);

        var result = ActivityAnalytics.run(history, CUTOFF, stage);
        assertEquals(2, result.rows());
        assertEquals(3, result.scale());
        var rows = OrdersDataset.rows(stage.resolve("activity_features.jsonl"));
        var first = rows.getFirst();
        assertEquals(customer, first.get("customer_id").textValue());
        assertEquals("2020-04-15T12:00:00.123456", first.get("snapshot_time").textValue());
        assertEquals(10, first.get("recency_days").intValue());
        assertEquals(0, first.get("order_count_7d").intValue());
        assertEquals("0.000", first.get("sales_amount_7d").textValue());
        assertEquals(1025, first.get("order_count_30d").intValue());
        assertEquals("344.260", first.get("sales_amount_30d").textValue());
        assertTrue(first.get("sales_amount_90d").isNull());
        assertTrue(first.get("order_count_180d").isNull());
        assertEquals("Z", rows.getLast().get("customer_id").textValue());
        assertEquals("0.000", rows.getLast().get("sales_amount_30d").textValue());
        assertFalse(Files.exists(stage.resolve("duckdb-temp")));
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4})
    void refusesOverflowOfOneCustomerEvenAcrossMachinePrecision(int orders, @TempDir Path stage) {
        var purchase = new ActivityHistory.Purchase("A", 0, 7, new BigDecimal("8E37"));
        var history = new ActivityHistory(java.util.Collections.nCopies(orders, purchase), List.of(7), 0, 0, 0);
        assertThrows(SQLException.class, () -> ActivityAnalytics.run(history, CUTOFF, stage));
        assertFalse(Files.exists(stage.resolve("duckdb-temp")));
    }

    @Test void differentCustomersDoNotShareAnAggregateLimit(@TempDir Path stage) throws Exception {
        var amount = new BigDecimal("9E37");
        var history = new ActivityHistory(List.of(new ActivityHistory.Purchase("A", 0, 7, amount),
                new ActivityHistory.Purchase("B", 0, 7, amount)), List.of(7), 0, 0, 0);
        assertEquals(2, ActivityAnalytics.run(history, CUTOFF, stage).rows());
        var rows = OrdersDataset.rows(stage.resolve("activity_features.jsonl"));
        for (var row : rows) assertEquals(amount.toPlainString(), row.get("sales_amount_7d").textValue());
    }

    @Test void requiresOneCommonExactScale(@TempDir Path stage) {
        var history = new ActivityHistory(List.of(new ActivityHistory.Purchase("A", 0, 7, new BigDecimal("1E37")),
                new ActivityHistory.Purchase("B", 0, 7, new BigDecimal("0.1"))), List.of(7), 0, 0, 0);
        assertThrows(IOException.class, () -> ActivityAnalytics.run(history, CUTOFF, stage));
    }

    @Test void preservesTheLastRepresentableFractionalDigit(@TempDir Path stage) throws Exception {
        BigDecimal amount = new BigDecimal("1E-38");
        var history = new ActivityHistory(List.of(new ActivityHistory.Purchase("A", 8, 30, amount)),
                List.of(7, 30, 90, 180), 0, 0, 0);
        assertEquals(38, ActivityAnalytics.run(history, CUTOFF, stage).scale());
        var row = StrictJson.read(stage.resolve("activity_features.jsonl"));
        assertEquals("0." + "0".repeat(38), row.get("sales_amount_7d").textValue());
        for (String field : List.of("sales_amount_30d", "sales_amount_90d", "sales_amount_180d"))
            assertEquals(amount.toPlainString(), row.get(field).textValue());
    }
}
