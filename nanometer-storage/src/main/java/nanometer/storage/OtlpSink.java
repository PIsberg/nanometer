package nanometer.storage;

import nanometer.export.OtlpJsonExporter;
import nanometer.model.RelationalMetricEvent;
import se.deversity.vibetags.annotations.AIObservability;
import se.deversity.vibetags.annotations.AIPublicAPI;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Ships drained events to an OTLP collector.
 *
 * <p>Export runs on its own single thread behind a bounded queue rather than on the flusher's
 * thread. A collector that is slow or unreachable would otherwise delay database writes and back the
 * ring buffer up, so an observability tool would start shedding the application's telemetry because
 * something downstream was unhealthy. When the queue is full, batches are dropped and counted;
 * losing telemetry is the correct trade against stalling the host.
 */
@AIPublicAPI(reason = "Continuous OTLP export of collected spans")
@AIObservability(metrics = {"exportedBatchCount", "droppedBatchCount", "failedBatchCount"})
public final class OtlpSink implements AutoCloseable {

    /** How long {@link #close} waits for accepted batches. A host has to be able to exit. */
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(2);

    /** Wakes the worker without being exported. */
    private static final List<RelationalMetricEvent> WAKE_UP = List.of();

    private final String endpointUrl;
    private final String serviceName;
    private final ArrayBlockingQueue<List<RelationalMetricEvent>> queue;
    private final ExecutorService worker;
    private final Duration closeGrace;
    private final LongAdder exported = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private final LongAdder failed = new LongAdder();

    private volatile boolean running = true;

    public OtlpSink(String endpointUrl, String serviceName) {
        this(endpointUrl, serviceName, 32);
    }

    public OtlpSink(String endpointUrl, String serviceName, int queueCapacity) {
        this(endpointUrl, serviceName, queueCapacity, CLOSE_GRACE);
    }

    OtlpSink(String endpointUrl, String serviceName, int queueCapacity, Duration closeGrace) {
        this.closeGrace = closeGrace;
        this.endpointUrl = endpointUrl;
        this.serviceName = serviceName;
        this.queue = new ArrayBlockingQueue<>(queueCapacity);
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "nanometer-otlp-export");
            t.setDaemon(true);
            return t;
        });
        this.worker.submit(this::drainForever);
    }

    /** Hands a batch to the export thread, dropping it rather than blocking the caller. */
    public void accept(List<RelationalMetricEvent> batch) {
        if (batch.isEmpty()) {
            return;
        }
        if (!running || !queue.offer(List.copyOf(batch))) {
            dropped.increment();
        }
    }

    private void drainForever() {
        while (running || !queue.isEmpty()) {
            try {
                // One request per accepted batch. Merging the whole queue could build a body of tens
                // of megabytes, past the limit a collector accepts, and lose all of it at once.
                List<RelationalMetricEvent> batch = queue.poll(500, TimeUnit.MILLISECONDS);
                if (batch == null || batch.isEmpty()) {
                    continue;
                }
                if (OtlpJsonExporter.sendToOtlpEndpoint(endpointUrl, serviceName, batch)) {
                    exported.increment();
                } else {
                    failed.increment();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // An export must never kill the thread; the next batch should still get a chance.
                failed.increment();
            }
        }
    }

    public long getExportedBatchCount() {
        return exported.sum();
    }

    /** Batches discarded because the collector could not keep up. */
    public long getDroppedBatchCount() {
        return dropped.sum();
    }

    public long getFailedBatchCount() {
        return failed.sum();
    }

    /**
     * Stops accepting batches and gives those already accepted a bounded time to go out. The last
     * flush before shutdown lands here moments before this call, so dropping the queue would lose
     * the end of every run.
     */
    @Override
    public void close() {
        running = false;
        queue.offer(WAKE_UP);
        worker.shutdown();
        try {
            if (!worker.awaitTermination(closeGrace.toMillis(), TimeUnit.MILLISECONDS)) {
                worker.shutdownNow();
            }
        } catch (InterruptedException e) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
