package io.repeatlab.ingestion;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;

/** Exact positive order amounts, with the same coefficient budget as the orders worker. */
final class ActivityAmount {
    private static final String LIMIT = "REPEATLAB_MAX_ORDER_AMOUNT_DIGITS";
    private ActivityAmount() {}

    static long digitLimit() throws IOException {
        String value = System.getenv().getOrDefault(LIMIT, "100000");
        StrictJson.require(value.matches("[0-9]{1,18}"), LIMIT + " must be a positive decimal precision");
        long digits = Long.parseLong(value);
        StrictJson.require(digits > 0, LIMIT + " must be a positive decimal precision");
        return digits;
    }

    static BigDecimal add(BigDecimal total, BigDecimal price, BigInteger units, long limit) throws IOException {
        BigDecimal quantity = new BigDecimal(units);
        requireDigits((long) price.precision() + quantity.precision() - 1, limit);
        BigDecimal line = price.multiply(quantity);
        requireDigits(line.precision(), limit);
        if (total == null) return line;
        long commonScale = Math.max(total.scale(), line.scale());
        requireDigits(total.precision() + commonScale - total.scale(), limit);
        requireDigits(line.precision() + commonScale - line.scale(), limit);
        BigDecimal sum = total.add(line);
        requireDigits(sum.precision(), limit);
        return sum;
    }

    private static void requireDigits(long count, long limit) throws IOException {
        StrictJson.require(count <= limit, "Exact order total exceeds " + LIMIT);
    }

}
