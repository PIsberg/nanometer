package nanometer.e2e;

import nanometer.Nanometer;
import nanometer.demo.SampleService;
import nanometer.storage.MetricDatabaseFlusher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration test verifying full agent interception, SQLite persistence, and HTTP visualizer API.
 *
 * <p>Everything asserted here was recorded by the agent. This test used to add two events of its own
 * when the buffer was empty, so it passed with an agent that instrumented nothing.
 */
public class NanometerE2ETest {

    @TempDir
    static Path dir;

    @BeforeAll
    public static void setup() {
        Nanometer.shutdown();
        System.setProperty("nanometer.db.path", dir.resolve("metrics.db").toString());
        Nanometer.install("nanometer.demo");
        Nanometer.startVisualizer(0);
    }

    @AfterAll
    public static void teardown() {
        Nanometer.shutdown();
        System.clearProperty("nanometer.db.path");
    }

    @Test
    public void testFullE2EInterceptionStorageAndRestApi() throws Exception {
        SampleService service = new SampleService();
        assertEquals("PAYMENT_OK_user_123", service.handleRequest("user_123"));
        IllegalStateException failure =
                assertThrows(IllegalStateException.class, () -> service.handleRequest("fail"));
        assertEquals("Payment gateway unavailable", failure.getMessage());

        MetricDatabaseFlusher flusher = Nanometer.getDbFlusher();
        assertNotNull(flusher);
        flusher.flushBatch();

        List<String> payments = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("metrics.db"));
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT parent_method_name, exception_type FROM execution_metrics "
                     + "WHERE method_name = 'processPayment' ORDER BY rowid")) {
            while (rs.next()) {
                payments.add(rs.getString(1) + " " + rs.getString(2));
            }
        }
        assertEquals(List.of("handleRequest NONE", "handleRequest IllegalStateException"), payments);

        String json = get("/api/graph");
        assertTrue(json.contains("nanometer.demo.SampleService.processPayment"), json);
        assertTrue(json.contains("Exception.IllegalStateException"), json);

        String causes = get("/api/rca");
        assertTrue(causes.contains("\"component\":\"nanometer.demo.SampleService.processPayment\""), causes);
        assertFalse(causes.contains("\"component\":\"nanometer.demo.SampleService.handleRequest\""), causes);
    }

    private static String get(String path) throws Exception {
        String dashboard = Nanometer.getVisualizerUrl();
        assertNotNull(dashboard);
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(dashboard.replace("/?", path + "?"))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.body();
    }
}
