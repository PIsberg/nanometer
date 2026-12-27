package nanometer;

import nanometer.agent.AutoMetricInterceptor;
import nanometer.buffer.MetricRingBuffer;
import nanometer.demo.SampleService;
import nanometer.model.RelationalMetricEvent;
import nanometer.storage.MetricDatabaseFlusher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** What starting, failing to start and stopping leave behind in the host application. */
public class NanometerLifecycleTest {

    private static final String DB_PATH = "nanometer.db.path";

    /** Every method SampleService runs for one successful request. */
    private static final List<String> ONE_REQUEST = List.of(
            "handleRequest", "processPayment", "simulateWork", "simulateWork", "validateUser");

    @TempDir
    Path dir;

    @BeforeEach
    void useAStoreOfOurOwn() {
        Nanometer.shutdown();
        System.setProperty(DB_PATH, dir.resolve("store/metrics.db").toString());
    }

    @AfterEach
    void stop() {
        Nanometer.shutdown();
        System.clearProperty(DB_PATH);
    }

    private static List<String> recordedMethods() {
        MetricDatabaseFlusher flusher = Nanometer.getDbFlusher();
        assertNotNull(flusher);
        flusher.flushBatch();
        return flusher.recentEvents().stream().map(RelationalMetricEvent::methodName).sorted().toList();
    }

    @Test
    public void theStoreIsCreatedWhereThePropertySays() {
        Nanometer.install("nanometer.demo");
        assertTrue(Files.isRegularFile(dir.resolve("store/metrics.db")));
    }

    @Test
    public void installingAgainAfterShutdownRecordsEachCallOnce() throws Exception {
        Nanometer.install("nanometer.demo");
        Nanometer.shutdown();
        Nanometer.install("nanometer.demo");

        new SampleService().handleRequest("again");

        assertEquals(ONE_REQUEST, recordedMethods());
    }

    @Test
    public void shutdownStopsRecording() throws Exception {
        Nanometer.install("nanometer.demo");
        Nanometer.shutdown();

        new SampleService().handleRequest("after");

        MetricRingBuffer buffer = AutoMetricInterceptor.getBuffer();
        assertEquals(0, buffer.size(), "calls are still intercepted, and nobody drains what they record");
        assertEquals(0, buffer.getDroppedCount());
    }

    @Test
    public void aBusyPortDoesNotUseUpTheOneChanceToStartTheDashboard() throws Exception {
        Nanometer.install("nanometer.demo");
        try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Nanometer.startVisualizer(busy.getLocalPort());
            assertNull(Nanometer.getVisualizerToken(), "a token suggests a dashboard that is not there");
        }

        Nanometer.startVisualizer(0);
        assertNotNull(Nanometer.getVisualizerToken());
    }

    @Test
    public void aFailedInstallLeavesNothingBehind() throws Exception {
        Path notADirectory = Files.writeString(dir.resolve("file"), "");
        System.setProperty(DB_PATH, notADirectory.resolve("metrics.db").toString());

        assertThrows(IllegalStateException.class, () -> Nanometer.install("nanometer.demo"));

        assertNull(Nanometer.getBuffer());
        assertNull(Nanometer.getGraphAggregator());
        new SampleService().handleRequest("failed");
        assertEquals(0, AutoMetricInterceptor.getBuffer().size(), "a failed install must not go on recording");

        System.setProperty(DB_PATH, dir.resolve("store/metrics.db").toString());
        Nanometer.install("nanometer.demo");
        new SampleService().handleRequest("fixed");
        assertEquals(ONE_REQUEST, recordedMethods());
    }

    @Test
    public void aStoreThatIsNotADatabaseFailsTheInstall() throws Exception {
        // SQLite opens lazily, so this only shows when the schema is created. That error was
        // printed and the install reported success, with every later flush failing.
        Files.createDirectories(dir.resolve("store"));
        Files.writeString(dir.resolve("store/metrics.db"), "not a database, ".repeat(100));

        assertThrows(IllegalStateException.class, () -> Nanometer.install("nanometer.demo"));
        assertNull(Nanometer.getDbFlusher());
    }
}
