package io.repeatlab.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class PurchaseReportMetricsTest {
    private static ArrayNode bins() throws IOException {
        var bins = (ArrayNode) StrictJson.parse("[]");
        for (int i = 0; i < 10; i++) {
            bins.addObject().put("lower", i / 10.0).put("upper", (i + 1) / 10.0)
                    .put("rows", 0).put("positives", 0).putNull("event_rate").putNull("mean_prediction");
        }
        return bins;
    }

    @Test void averagesProbabilitiesByCustomerAndIncludesTheRightmostEndpoint() throws IOException {
        var bins = bins();
        bins.set(0, StrictJson.parse("""
                {"lower":0,"upper":0.1,"rows":3,"positives":0,"event_rate":0,"mean_prediction":0}
                """));
        bins.set(9, StrictJson.parse("""
                {"lower":0.9,"upper":1,"rows":1,"positives":1,"event_rate":1,"mean_prediction":1}
                """));
        assertEquals(0.25, PurchaseReportMetrics.prediction(bins, 4, 1));
        assertThrows(IOException.class, () -> PurchaseReportMetrics.prediction(bins, 4, 2));
        assertThrows(IOException.class, () -> PurchaseReportMetrics.prediction(bins, 3, 1));
    }

    @Test void emptyAudienceHasNoMeanAndEmptyBinsCannotInventObservations() throws IOException {
        var bins = bins();
        assertNull(PurchaseReportMetrics.prediction(bins, 0, 0));
        bins.set(3, StrictJson.parse("""
                {"lower":0.3,"upper":0.4,"rows":0,"positives":0,"event_rate":null,"mean_prediction":0.35}
                """));
        assertThrows(IOException.class, () -> PurchaseReportMetrics.prediction(bins, 0, 0));
    }

    @Test void rejectsAMeanFromAnotherBinEvenWhenTheCountsMatch() throws IOException {
        var bins = bins();
        bins.set(4, StrictJson.parse("""
                {"lower":0.4,"upper":0.5,"rows":1,"positives":0,"event_rate":0,"mean_prediction":0.85}
                """));
        assertThrows(IOException.class, () -> PurchaseReportMetrics.prediction(bins, 1, 0));
    }
}
