package nanometer;

import nanometer.agent.AutoMetricInterceptor;
import nanometer.agent.NanometerAgent;
import nanometer.anomaly.AnomalyDetector;
import nanometer.buffer.MetricRingBuffer;
import nanometer.export.OtlpJsonExporter;
import nanometer.graph.GraphMetricAggregator;
import nanometer.sampling.AdaptiveSampler;
import nanometer.server.NanometerVisualizerServer;
import nanometer.storage.MetricDatabaseFlusher;
import nanometer.storage.OtlpSink;
import nanometer.storage.MetricQueryService;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AICore;
import se.deversity.vibetags.annotations.AIPublicAPI;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * Public bootstrap API for embedding Nanometer into Java applications and libraries.
 */
@AICore(sensitivity = "High", note = "Main entrypoint and lifecycle manager for Nanometer embedded APM")
@AIPublicAPI(reason = "Public entrypoint for embedding Nanometer in host applications and libraries")
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED, note = "Thread-safe singleton lifecycle methods")
public class Nanometer {

    /** Where the metrics are stored; relative to the working directory of the host by default. */
    private static final String DB_PATH_PROPERTY = "nanometer.db.path";
    private static final String DEFAULT_DB_PATH = ".nanometer/metrics.db";

    private static volatile boolean initialized = false;
    private static volatile @Nullable MetricRingBuffer ringBuffer;
    private static volatile @Nullable GraphMetricAggregator graphAggregator;
    private static volatile @Nullable MetricDatabaseFlusher dbFlusher;
    private static volatile @Nullable MetricQueryService queryService;
    private static volatile @Nullable NanometerVisualizerServer visualizerServer;
    private static volatile @Nullable AnomalyDetector anomalyDetector;
    private static volatile @Nullable OtlpSink otlpSink;

    /** The prefix {@link #shutdown} has to uninstall, or {@code null} if this class installed none. */
    private static @Nullable String instrumentedPrefix;
    private static @Nullable Thread exitHook;

    /**
     * Installs the agent for a package prefix and opens the local metrics store.
     *
     * @param packagePrefix the package to instrument, for example {@code com.example.order}. Must
     *                      not be blank: instrumenting every loaded class records a span for every
     *                      call in the process, including its dependencies, which the ring buffer
     *                      cannot absorb, so the dominant behaviour becomes silent shedding.
     * @throws IllegalArgumentException if {@code packagePrefix} is blank
     * @throws IllegalStateException    if the agent cannot attach or the store cannot be opened.
     *                                  This used to be caught, printed and followed by marking the
     *                                  install successful, so a failed attach was indistinguishable
     *                                  from a working one.
     */
    public static synchronized void install(String packagePrefix) {
        install(packagePrefix, null);
    }

    /**
     * As {@link #install(String)}, using instrumentation the caller already has.
     *
     * @param instrumentation what the JVM hands to {@code premain}, or {@code null} to attach to the
     *                        running JVM, which some of them do not permit
     */
    public static synchronized void install(String packagePrefix, @Nullable Instrumentation instrumentation) {
        if (initialized) {
            return;
        }
        if (packagePrefix == null || packagePrefix.isBlank()) {
            throw new IllegalArgumentException(
                    "packagePrefix must name the package to instrument, for example \"com.example\". "
                            + "Instrumenting everything is never what an embedded profiler should do by default.");
        }

        try {
            MetricRingBuffer buffer = MetricRingBuffer.createDefault();
            openStore(buffer);

            // Instrumented last. The other way round, a store that failed to open left every call in
            // the application recording into a buffer that nobody drained.
            AutoMetricInterceptor.getProfileSampler().clear();
            AutoMetricInterceptor.setBuffer(buffer);
            Instrumentation inst = instrumentation != null ? instrumentation : ByteBuddyAgent.install();
            if (!NanometerAgent.isInstalled(packagePrefix)) {
                NanometerAgent.install(packagePrefix, inst);
                instrumentedPrefix = packagePrefix;
            }

            Thread hook = new Thread(Nanometer::closeStore, "nanometer-exit");
            Runtime.getRuntime().addShutdownHook(hook);
            exitHook = hook;
            initialized = true;
        } catch (Exception e) {
            shutdown();
            throw new IllegalStateException("Nanometer failed to install: " + e.getMessage(), e);
        }
    }

    private static void openStore(MetricRingBuffer buffer) throws IOException, SQLException {
        // Embedded SQLite storage engine. The writer and the reader get separate connections:
        // a JDBC connection is not safe for concurrent use, the flusher toggles auto-commit on
        // its own, and WAL only buys concurrent readers when the connections are distinct.
        Path dbFile = Path.of(System.getProperty(DB_PATH_PROPERTY, DEFAULT_DB_PATH)).toAbsolutePath();
        Path parent = dbFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        GraphMetricAggregator aggregator = new GraphMetricAggregator();
        ringBuffer = buffer;
        graphAggregator = aggregator;

        // The detector and the exporter are fed from the drain loop. Both were previously
        // constructed somewhere and then never handed an event, so /api/anomalies always
        // reported nothing and no span was ever exported.
        anomalyDetector = new AnomalyDetector();
        String otlpEndpoint = OtlpJsonExporter.resolveTracesEndpoint(
                System.getenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT"), System.getenv("OTEL_EXPORTER_OTLP_ENDPOINT"));
        otlpSink = otlpEndpoint != null ? new OtlpSink(otlpEndpoint, OtlpJsonExporter.serviceName()) : null;

        Connection writer = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
        try {
            dbFlusher = new MetricDatabaseFlusher(writer, buffer, aggregator,
                    MetricDatabaseFlusher.DEFAULT_RETENTION, anomalyDetector, otlpSink);
        } catch (RuntimeException e) {
            writer.close();
            throw e;
        }
        queryService = new MetricQueryService(MetricQueryService.openReadOnly(dbFile.toString()));
    }

    /**
     * Serves the dashboard on {@code port}, or on any free port if that is 0. A port that is taken
     * is reported on standard error and leaves this free to be called again with another one.
     */
    public static synchronized void startVisualizer(int port) {
        if (visualizerServer != null) {
            return;
        }
        if (graphAggregator == null) {
            System.err.println("[Nanometer] No dashboard started: call Nanometer.install first");
            return;
        }
        NanometerVisualizerServer server = new NanometerVisualizerServer(
                port,
                graphAggregator,
                dbFlusher,
                queryService,
                anomalyDetector != null ? anomalyDetector : new AnomalyDetector(),
                AutoMetricInterceptor.getProfileSampler(),
                AutoMetricInterceptor.getSampler()
        );
        server.start();
        if (server.isRunning()) {
            visualizerServer = server;
        }
    }

    /**
     * Address of the running dashboard, token included, or {@code null} if there is none. Every
     * request without the token is refused, so a bare host and port is not a usable link.
     */
    public static @Nullable String getVisualizerUrl() {
        NanometerVisualizerServer server = visualizerServer;
        return server != null ? server.getUrl() : null;
    }

    /**
     * Token the visualizer requires on its requests, or {@code null} if it is not running. An
     * embedder needs this to build the dashboard URL itself rather than reading it off the console.
     */
    public static @Nullable String getVisualizerToken() {
        NanometerVisualizerServer server = visualizerServer;
        return server != null ? server.getAuthToken() : null;
    }

    public static @Nullable MetricRingBuffer getBuffer() {
        return ringBuffer;
    }

    public static @Nullable GraphMetricAggregator getGraphAggregator() {
        return graphAggregator;
    }

    public static @Nullable MetricDatabaseFlusher getDbFlusher() {
        return dbFlusher;
    }

    public static @Nullable MetricQueryService getQueryService() {
        return queryService;
    }

    public static AdaptiveSampler getSampler() {
        return AutoMetricInterceptor.getSampler();
    }

    /**
     * Restores the instrumented classes, writes out what is still buffered and closes everything
     * {@link #install} opened. It may be installed again afterwards. The JVM does the writing part
     * on its own when it exits normally.
     */
    public static synchronized void shutdown() {
        if (visualizerServer != null) {
            visualizerServer.stop();
            visualizerServer = null;
        }
        if (instrumentedPrefix != null) {
            NanometerAgent.uninstall(instrumentedPrefix);
            instrumentedPrefix = null;
        }
        closeStore();
        // Calls already in progress still report here. The smallest buffer sheds them, where the
        // drained one would keep its 16,384 slots for nobody.
        AutoMetricInterceptor.setBuffer(new MetricRingBuffer(2));
        if (exitHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(exitHook);
            } catch (IllegalStateException ignored) {
                // The JVM is exiting and the hook is running or has run; closing twice is harmless.
            }
            exitHook = null;
        }
        anomalyDetector = null;
        ringBuffer = null;
        graphAggregator = null;
        initialized = false;
    }

    /** Flushes and closes the store and the exporter, in the order the last spans travel. */
    private static synchronized void closeStore() {
        if (dbFlusher != null) {
            dbFlusher.shutdown();
            dbFlusher = null;
        }
        if (queryService != null) {
            // The reader owns its own connection now, so shutting down the flusher no longer closes
            // it as a side effect.
            queryService.close();
            queryService = null;
        }
        if (otlpSink != null) {
            otlpSink.close();
            otlpSink = null;
        }
    }
}
