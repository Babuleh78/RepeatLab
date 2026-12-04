package io.repeatlab.ingestion;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Customer activity computed from orders available at the snapshot time. */
final class ActivityAnalytics {
    static final List<String> FEATURES = List.of("recency_days",
            "order_count_7d", "sales_amount_7d", "order_count_30d", "sales_amount_30d",
            "order_count_90d", "sales_amount_90d", "order_count_180d", "sales_amount_180d");
    private static final int BATCH_SIZE = 1024;
    record Result(long rows, int scale, String engine, Map<String, String> sqlHashes) {}

    private ActivityAnalytics() {}

    static Result run(ActivityHistory history, LocalDateTime cutoff, Path stage) throws IOException, SQLException {
        return run(history.purchases(), history.completeWindows(), cutoff, stage);
    }

    static Result run(List<ActivityHistory.Purchase> purchases, List<Integer> completeWindows,
                      LocalDateTime cutoff, Path stage) throws IOException, SQLException {
        int scale = SqlAnalytics.scale(purchases, p -> p.amount() == null ? null : p.amount().toString());
        Path spill = Files.createDirectory(stage.resolve("duckdb-temp"));
        try (Connection connection = DuckDbReports.connect(spill)) {
            String engine = DuckDbReports.version(connection);
            load(connection, purchases, scale, completeWindows.stream().mapToInt(Integer::intValue).max().orElse(0));
            Map<String, String> hashes = new LinkedHashMap<>();
            long rows = DuckDbReports.writeRows(connection, stage, "activity_features", hashes,
                    row -> encode(row, scale), cutoff);
            return new Result(rows, scale, engine, Map.copyOf(hashes));
        } finally {
            TransactionalOutput.removeTree(spill);
        }
    }

    private static void load(Connection connection, List<ActivityHistory.Purchase> purchases,
                             int scale, int completeDays) throws SQLException {
        connection.setAutoCommit(false);
        String amountType = "DECIMAL(38," + scale + ")";
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE purchases (customer_id VARCHAR NOT NULL, recency_days INTEGER NOT NULL,"
                    + " first_window INTEGER NOT NULL, amount " + amountType + ")");
            statement.execute("CREATE TABLE coverage (complete_days INTEGER NOT NULL)");
        }
        try (var coverage = connection.prepareStatement("INSERT INTO coverage VALUES (?)")) {
            coverage.setInt(1, completeDays);
            coverage.executeUpdate();
        }
        try (var insert = connection.prepareStatement("INSERT INTO purchases VALUES (?, ?, ?, CAST(? AS " + amountType + "))")) {
            int pending = 0;
            for (var purchase : purchases) {
                insert.setString(1, purchase.customer());
                insert.setInt(2, purchase.recencyDays());
                insert.setInt(3, purchase.firstWindowDays());
                if (purchase.amount() == null) insert.setNull(4, Types.VARCHAR);
                else insert.setString(4, purchase.amount().setScale(scale).toPlainString());
                insert.addBatch();
                if (++pending == BATCH_SIZE) {
                    insert.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) insert.executeBatch();
        }
        connection.commit();
        connection.setAutoCommit(true);
    }

    private static Map<String, Object> encode(ResultSet row, int scale) throws SQLException {
        var result = Json.object("customer_id", row.getString("customer_id"), "snapshot_time", row.getString("snapshot_time"));
        for (String field : FEATURES) {
            if (field.startsWith("sales_amount_")) {
                BigDecimal amount = row.getBigDecimal(field);
                if (amount != null) {
                    amount = amount.setScale(scale);
                    if (amount.precision() > 38) throw new SQLException("SQL aggregate exceeds DECIMAL(38)");
                }
                result.put(field, amount == null ? null : amount.toPlainString());
            } else {
                long count = row.getLong(field);
                result.put(field, row.wasNull() ? null : count);
            }
        }
        return result;
    }
}
