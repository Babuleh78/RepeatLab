package io.repeatlab.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

class ActivityAmountTest {
    @Test void exactOrderBudgetCountsThePreferredScaleAndTheFinalCarry() throws IOException {
        BigDecimal a = ActivityAmount.add(null, new BigDecimal("0.3350"), BigInteger.TWO, 4);
        assertEquals(new BigDecimal("0.6700"), a);
        assertEquals(new BigDecimal("1.0000"), ActivityAmount.add(a, new BigDecimal("0.3300"), BigInteger.ONE, 5));
        assertThrows(IOException.class, () -> ActivityAmount.add(a, new BigDecimal("0.3300"), BigInteger.ONE, 4));
        assertThrows(IOException.class, () -> ActivityAmount.add(null, new BigDecimal("50"), BigInteger.TWO, 2));
    }

    @Test void compactExponentsAreCheckedBeforeAligningTermsInEitherOrder() throws IOException {
        BigDecimal compact = new BigDecimal("1E+1000000");
        assertEquals(compact, ActivityAmount.add(null, compact, BigInteger.ONE, 1));
        assertThrows(IOException.class, () -> ActivityAmount.add(compact, BigDecimal.ONE, BigInteger.ONE, 5));
        assertThrows(IOException.class, () -> ActivityAmount.add(BigDecimal.ONE, compact, BigInteger.ONE, 5));
    }
}
