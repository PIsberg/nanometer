package nanometer.anomaly;

import nanometer.json.Json;
import nanometer.model.RelationalMetricEvent;
import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AIObservability;
import se.deversity.vibetags.annotations.AIPublicAPI;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Statistical anomaly detector tracking rolling online mean and variance (Welford's algorithm).
 */
@AIObservability(metrics = {"observedMs", "meanMs", "stdDevMs", "sigma"})
@AIPublicAPI(reason = "Statistical anomaly detection interface for real-time telemetry")
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED, note = "Thread-safe Welford statistic accumulation")
public class AnomalyDetector {

    public record AnomalyEvent(
            String methodKey,
            double observedDurationMs,
            double meanMs,
            double standardDeviationMs,
            double sigmaScore,
            String exceptionType,
            long timestamp
    ) {
        public String toJson() {
            return String.format(
                    java.util.Locale.US,
                    "{\"methodKey\":\"%s\",\"observedMs\":%.2f,\"meanMs\":%.2f,\"stdDevMs\":%.2f,\"sigma\":%.2f,\"exception\":\"%s\",\"timestamp\":%d}",
                    Json.escape(methodKey),
                    observedDurationMs,
                    meanMs,
                    standardDeviationMs,
                    sigmaScore,
                    Json.escape(exceptionType),
                    timestamp
            );
        }
    }

    /** Calls a method needs before anything about it is called unusual. */
    private static final int MIN_SAMPLES = 10;

    /** Smallest spread a baseline is credited with; below this the timer is measuring itself. */
    private static final double MIN_STD_DEV_MS = 0.1;

    /** On a baseline that tight, a deviation smaller than this is many sigmas and still noise. */
    private static final double MIN_DEVIATION_MS = 1.0;

    /** Calls the baseline effectively remembers, so it follows a method whose normal has moved. */
    private static final int WINDOW = 1_000;

    private static class MethodStats {
        long count = 0;
        double mean = 0.0;
        double m2 = 0.0;

        synchronized void update(double value) {
            if (count == WINDOW) {
                m2 -= m2 / count;
                count--;
            }
            count++;
            double delta = value - mean;
            mean += delta / count;
            double delta2 = value - mean;
            m2 += delta * delta2;
        }

        synchronized double stdDev() {
            if (count < 2) return 0.0;
            return Math.sqrt(m2 / (count - 1));
        }
    }

    private final ConcurrentHashMap<String, MethodStats> statsMap = new ConcurrentHashMap<>();
    private final List<AnomalyEvent> recentAnomalies = new ArrayList<>();
    private static final int MAX_ANOMALIES = 100;
    private final double sigmaThreshold;

    public AnomalyDetector() {
        this(3.0);
    }

    public AnomalyDetector(double sigmaThreshold) {
        this.sigmaThreshold = sigmaThreshold;
    }

    public synchronized @Nullable AnomalyEvent evaluate(RelationalMetricEvent event) {
        String key = event.className() + "." + event.methodName();
        MethodStats stats = statsMap.computeIfAbsent(key, k -> new MethodStats());

        double durationMs = event.durationNs() / 1_000_000.0;
        double mean = stats.mean;
        double stdDev = stats.stdDev();

        // A steady method is judged against a floor rather than skipped: the steadier it is, the more
        // a spike means, and skipping it hid exactly the clearest cases.
        boolean steady = stdDev <= MIN_STD_DEV_MS;
        double spread = Math.max(stdDev, MIN_STD_DEV_MS);
        double deviation = durationMs - mean;
        double sigma = deviation / spread;

        boolean judged = stats.count >= MIN_SAMPLES;
        boolean outlier = judged && sigma >= sigmaThreshold && (!steady || deviation >= MIN_DEVIATION_MS);
        boolean failed = judged && !steady && event.hasException();

        AnomalyEvent anomaly = null;
        if (outlier || failed) {
            anomaly = new AnomalyEvent(key, durationMs, mean, spread, sigma, event.exceptionType(), event.startTimestamp());
            if (recentAnomalies.size() >= MAX_ANOMALIES) {
                recentAnomalies.remove(0);
            }
            recentAnomalies.add(anomaly);
        }

        // An outlier counts as the slowest value still considered normal. Learning it at face value
        // widened the baseline so far that the fourth of a run of identical outliers passed as usual.
        stats.update(outlier ? mean + sigmaThreshold * spread : durationMs);
        return anomaly;
    }

    public synchronized List<AnomalyEvent> getRecentAnomalies() {
        return new ArrayList<>(recentAnomalies);
    }

    /** Forgets every baseline and reported anomaly, so the next profiling round starts from zero. */
    public synchronized void clear() {
        statsMap.clear();
        recentAnomalies.clear();
    }

    public synchronized String getAnomaliesJson() {
        List<String> list = new ArrayList<>();
        for (AnomalyEvent a : recentAnomalies) {
            list.add(a.toJson());
        }
        return "[" + String.join(",", list) + "]";
    }
}
