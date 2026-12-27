package nanometer.anomaly;

import nanometer.model.RelationalMetricEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class AnomalyDetectorTest {

    @Test
    public void testDetectAnomalies() {
        AnomalyDetector detector = new AnomalyDetector(2.0);

        // Train baseline with 20 executions of 10ms
        for (int i = 0; i < 20; i++) {
            detector.evaluate(new RelationalMetricEvent(
                    1, 0, 1, "PaymentService", "charge", 10_000_000L + (i % 3) * 1_000_000L, "NONE", System.currentTimeMillis()
            ));
        }

        // Send a massive 500ms outlier
        AnomalyDetector.AnomalyEvent anomaly = detector.evaluate(new RelationalMetricEvent(
                1, 0, 1, "PaymentService", "charge", 500_000_000L, "NONE", System.currentTimeMillis()
        ));

        assertNotNull(anomaly);
        assertEquals("PaymentService.charge", anomaly.methodKey());
        assertTrue(anomaly.sigmaScore() >= 2.0);

        List<AnomalyDetector.AnomalyEvent> recent = detector.getRecentAnomalies();
        assertFalse(recent.isEmpty());

        String json = detector.getAnomaliesJson();
        assertTrue(json.contains("PaymentService.charge"));
        assertTrue(json.contains("sigma"));
    }

    private static RelationalMetricEvent call(long durationNs) {
        return new RelationalMetricEvent(1, 0, 1, "Svc", "call", durationNs, "NONE", 0L);
    }

    @Test
    public void aSpikeOnAVerySteadyMethodIsReported() {
        AnomalyDetector detector = new AnomalyDetector();
        for (int i = 0; i < 50; i++) {
            detector.evaluate(call(5_000_000L));
        }

        // The steadier the method, the more a thousandfold spike means. Requiring a spread above
        // 0.1 ms before judging anything made exactly these invisible.
        assertNotNull(detector.evaluate(call(5_000_000_000L)));
    }

    @Test
    public void microsecondJitterIsNotReported() {
        AnomalyDetector detector = new AnomalyDetector();
        for (int i = 0; i < 50; i++) {
            detector.evaluate(call(10_000L));
        }

        assertNull(detector.evaluate(call(400_000L)),
                "0.4 ms on a 0.01 ms method is many sigmas and still noise");
    }

    @Test
    public void aRunOfOutliersDoesNotTeachTheBaselineThatSlowIsNormal() {
        AnomalyDetector detector = new AnomalyDetector();
        for (int i = 0; i < 20; i++) {
            detector.evaluate(call(10_000_000L + (i % 3) * 1_000_000L));
        }

        for (int i = 1; i <= 8; i++) {
            assertNotNull(detector.evaluate(call(500_000_000L)),
                    "outlier " + i + " went unreported because the ones before it widened the baseline");
        }
    }

    @Test
    public void theBaselineFollowsAMethodWhoseNormalHasMoved() {
        AnomalyDetector detector = new AnomalyDetector();
        for (int i = 0; i < 20_000; i++) {
            detector.evaluate(call(10_000_000L + (i % 2) * 1_000_000L));
        }
        assertNotNull(detector.evaluate(call(15_000_000L)), "unusual at first");

        for (int i = 0; i < 3_000; i++) {
            detector.evaluate(call(14_000_000L + (i % 2) * 1_000_000L));
        }

        assertNull(detector.evaluate(call(15_000_000L)),
                "after 3,000 calls this is what the method takes, whatever it did in the 20,000 before");
    }
}
