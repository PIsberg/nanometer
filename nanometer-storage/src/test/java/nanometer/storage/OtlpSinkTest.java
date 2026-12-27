package nanometer.storage;

import com.sun.net.httpserver.HttpServer;
import nanometer.model.RelationalMetricEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

public class OtlpSinkTest {

    private final List<String> received = new CopyOnWriteArrayList<>();
    private HttpServer collector;

    @BeforeEach
    public void startCollector() throws Exception {
        collector = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        collector.createContext("/v1/traces", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            pause(200);
            received.add(body);
            exchange.sendResponseHeaders(200, -1);
        });
        collector.start();
    }

    @AfterEach
    public void stopCollector() {
        collector.stop(0);
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String url(String path) {
        return "http://127.0.0.1:" + collector.getAddress().getPort() + path;
    }

    private static List<RelationalMetricEvent> batch(String method) {
        return List.of(new RelationalMetricEvent(1L, 0L, 2L, "Svc", method, 1_000L, "NONE", 1L));
    }

    @Test
    public void closingDeliversWhatWasAlreadyAccepted() {
        // A generous grace: this is about the queue being drained, not about how fast this machine is.
        OtlpSink sink = new OtlpSink(url("/v1/traces"), "svc", 32, Duration.ofSeconds(30));
        sink.accept(batch("first"));
        pause(50); // the worker is now inside the first request
        sink.accept(batch("second"));

        // Nanometer.shutdown flushes the last spans into the sink and closes it straight after, so
        // interrupting the worker here threw away the end of every run.
        sink.close();

        String all = String.join(" ", received);
        assertTrue(all.contains("Svc.first") && all.contains("Svc.second"), "collector got: " + all);
        assertEquals(0, sink.getFailedBatchCount());
    }

    @Test
    public void closingGivesUpOnACollectorThatNeverAnswers() {
        collector.removeContext("/v1/traces");
        CountDownLatch released = new CountDownLatch(1);
        collector.createContext("/v1/traces", exchange -> {
            try {
                released.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        try {
            OtlpSink sink = new OtlpSink(url("/v1/traces"), "svc", 32, Duration.ofMillis(200));
            sink.accept(batch("stuck"));

            // The exporter's own request timeout is five seconds; closing must not wait for it.
            assertTimeout(Duration.ofSeconds(4), sink::close, "a host must be able to exit");
        } finally {
            released.countDown();
        }
    }
}
