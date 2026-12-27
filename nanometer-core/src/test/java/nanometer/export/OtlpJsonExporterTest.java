package nanometer.export;

import nanometer.model.RelationalMetricEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class OtlpJsonExporterTest {

    @Test
    public void testExportToJson() {
        RelationalMetricEvent e1 = new RelationalMetricEvent(
                12345L, 0L, 67890L, "OrderService", "placeOrder", 25_000_000L, "NONE", System.currentTimeMillis()
        );
        RelationalMetricEvent e2 = new RelationalMetricEvent(
                12345L, 67890L, 99999L, "PaymentClient", "charge", 15_000_000L, "IllegalStateException", System.currentTimeMillis()
        );

        String json = OtlpJsonExporter.exportToJson("order-service", List.of(e1, e2));
        assertNotNull(json);
        assertTrue(json.contains("resourceSpans"));
        assertTrue(json.contains("order-service"));
        assertTrue(json.contains("OrderService.placeOrder"));
        assertTrue(json.contains("PaymentClient.charge"));
        assertTrue(json.contains("IllegalStateException"));

        // Empty events
        String emptyJson = OtlpJsonExporter.exportToJson("test-svc", List.of());
        assertNotNull(emptyJson);
        assertTrue(emptyJson.contains("\"spans\":[]"));

        // HTTP export with invalid URL returns false safely
        assertFalse(OtlpJsonExporter.sendToOtlpEndpoint("http://localhost:1", "test-svc", List.of(e1)));
        assertTrue(OtlpJsonExporter.sendToOtlpEndpoint("http://localhost:1", "test-svc", List.of()));

        OtlpJsonExporter exporter = new OtlpJsonExporter();
        assertNotNull(exporter);
    }

    @Test
    public void aParentIdWithTheHighBitSetIsStillAParent() {
        // Span ids are 64 random bits. Half of all remote parents are negative as a Java long, and
        // testing for > 0 exported each of those spans as a parentless root.
        long remoteParent = 0xf067aa0ba902b700L;
        RelationalMetricEvent event = new RelationalMetricEvent(
                1L, remoteParent, 2L, "Svc", "call", 1_000L, "NONE", 1_700_000_000_000L);

        String json = OtlpJsonExporter.exportToJson("svc", List.of(event));

        assertTrue(json.contains("\"parentSpanId\":\"f067aa0ba902b700\""), json);
    }

    @Test
    public void nanosecondTimestampsAreStrings() {
        RelationalMetricEvent event = new RelationalMetricEvent(
                1L, 0L, 2L, "Svc", "call", 5L, "NONE", 1_700_000_000_000L);

        String json = OtlpJsonExporter.exportToJson("svc", List.of(event));

        // The proto3 JSON mapping writes fixed64 as a string; as a number it exceeds 2^53, so any
        // reader that uses doubles rounds the end time away.
        assertTrue(json.contains("\"startTimeUnixNano\":\"1700000000000000000\""), json);
        assertTrue(json.contains("\"endTimeUnixNano\":\"1700000000000000005\""), json);
    }

    @Test
    public void theBaseEndpointIsExtendedAndTheTracesEndpointIsNot() {
        assertEquals("http://c:4318/v1/traces", OtlpJsonExporter.resolveTracesEndpoint(null, "http://c:4318"));
        assertEquals("http://c:4318/v1/traces", OtlpJsonExporter.resolveTracesEndpoint("", "http://c:4318/"));
        assertEquals("http://c:4318/v1/traces", OtlpJsonExporter.resolveTracesEndpoint(null, "http://c:4318/v1/traces"));
        assertEquals("http://t/custom", OtlpJsonExporter.resolveTracesEndpoint("http://t/custom", "http://c:4318"));
        assertNull(OtlpJsonExporter.resolveTracesEndpoint(null, " "));
    }
}
