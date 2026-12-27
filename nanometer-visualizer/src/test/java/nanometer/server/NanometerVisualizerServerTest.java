package nanometer.server;

import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.sql.DriverManager;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import nanometer.storage.MetricQueryService;
import nanometer.storage.MetricDatabaseFlusher;
import nanometer.buffer.MetricRingBuffer;
import nanometer.anomaly.AnomalyDetector;
import nanometer.graph.GraphMetricAggregator;
import nanometer.model.RelationalMetricEvent;
import nanometer.profiling.JfrProfileSampler;
import nanometer.sampling.AdaptiveSampler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

public class NanometerVisualizerServerTest {

    private static final int PORT = 9393;
    private GraphMetricAggregator aggregator;
    private NanometerVisualizerServer server;
    private HttpClient client;

    @BeforeEach
    public void setup() {
        aggregator = new GraphMetricAggregator();
        server = new NanometerVisualizerServer(
                PORT,
                aggregator,
                null,
                null,
                new AnomalyDetector(),
                new JfrProfileSampler(),
                new AdaptiveSampler()
        );
        server.start();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    public void teardown() {
        server.stop();
    }

    @Test
    public void testHtmlDashboardEndpoint() throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + PORT + "/?token=" + server.getAuthToken()))
                .GET()
                .build();

        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("Nanometer Embedded APM"));
        assertTrue(res.body().contains("<!DOCTYPE html>"));
        assertTrue(res.body().contains("topology-canvas"));
        assertTrue(res.body().contains("system-chart"));
    }

    @Test
    public void testApiGraphEndpoint() throws Exception {
        aggregator.processEvent(new RelationalMetricEvent(
                10, 0, 1, "VisualizerTestService", "render", 15_000_000L, "NONE", System.currentTimeMillis()
        ));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + PORT + "/api/graph?token=" + server.getAuthToken()))
                .GET()
                .build();

        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("VisualizerTestService.render"));
        assertTrue(res.body().contains("\"nodes\":"));
        assertTrue(res.body().contains("\"system\":"));
    }

    @Test
    public void testApiSystemEndpoint() throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + PORT + "/api/system?token=" + server.getAuthToken()))
                .GET()
                .build();

        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("heapUsedMb"));
        assertTrue(res.body().contains("processCpu"));
    }

    @Test
    public void testNewFeatureEndpoints() throws Exception {
        // 1. Flamegraph
        HttpResponse<String> flameRes = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + PORT + "/api/flamegraph?token=" + server.getAuthToken())).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, flameRes.statusCode());
        assertTrue(flameRes.body().contains("root"));

        // 2. Anomalies
        HttpResponse<String> anomRes = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + PORT + "/api/anomalies?token=" + server.getAuthToken())).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, anomRes.statusCode());

        // 3. RCA
        HttpResponse<String> rcaRes = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + PORT + "/api/rca?token=" + server.getAuthToken())).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, rcaRes.statusCode());
        assertTrue(rcaRes.body().contains("findings"));

        // 4. Control (GET & POST)
        HttpResponse<String> ctrlGet = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + PORT + "/api/control?token=" + server.getAuthToken())).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, ctrlGet.statusCode());
        assertTrue(ctrlGet.body().contains("sampleRate"));

        HttpResponse<String> ctrlPost = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + PORT + "/api/control?token=" + server.getAuthToken()))
                        .POST(HttpRequest.BodyPublishers.ofString("rate=0.5&tail=true")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, ctrlPost.statusCode());

        // 5. OTLP
        HttpResponse<String> otlpRes = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + PORT + "/api/otlp?token=" + server.getAuthToken())).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, otlpRes.statusCode());
        assertTrue(otlpRes.body().contains("resourceSpans"));

        // 6. SQL (503 when queryService is null)
        HttpResponse<String> sqlRes = client.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + PORT + "/api/sql?token=" + server.getAuthToken()))
                        .POST(HttpRequest.BodyPublishers.ofString("SELECT 1;")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(503, sqlRes.statusCode());
    }

    @Test
    public void testNotFoundAndMethodNotAllowed() throws Exception {
        // 404 Not Found
        HttpRequest req404 = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + PORT + "/non-existent-page?token=" + server.getAuthToken()))
                .GET()
                .build();

        HttpResponse<String> res404 = client.send(req404, HttpResponse.BodyHandlers.ofString());
        assertEquals(404, res404.statusCode());

        // 405 Method Not Allowed on /api/graph
        HttpRequest req405 = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + PORT + "/api/graph?token=" + server.getAuthToken()))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> res405 = client.send(req405, HttpResponse.BodyHandlers.ofString());
        assertEquals(405, res405.statusCode());

        // 405 Method Not Allowed on /api/system
        HttpRequest req405Sys = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + PORT + "/api/system?token=" + server.getAuthToken()))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> res405Sys = client.send(req405Sys, HttpResponse.BodyHandlers.ofString());
        assertEquals(405, res405Sys.statusCode());
    }

    @Test
    public void testDoubleStartAndStop() {
        server.start();
        server.stop();
        server.stop();
    }

    @Test
    public void apiRequestsWithoutTheTokenAreRejected() throws Exception {
        for (String path : new String[]{"/", "/api/graph", "/api/system", "/api/flamegraph",
                "/api/anomalies", "/api/rca", "/api/otlp", "/api/control"}) {
            HttpResponse<String> res = client.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + PORT + path))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, res.statusCode(), path + " served without a token");
        }
    }

    @Test
    public void aWrongTokenIsRejected() throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + PORT + "/api/graph?token=nope"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(401, res.statusCode());
    }

    @Test
    public void theSqlEndpointCannotBeReachedWithoutTheToken() throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + PORT + "/api/sql"))
                        .POST(HttpRequest.BodyPublishers.ofString("SELECT 1"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(401, res.statusCode(), "an unauthenticated arbitrary-SQL endpoint");
    }

    @Test
    public void responsesDoNotAllowCrossOriginReads() throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + PORT + "/api/system?token="
                                + server.getAuthToken()))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, res.statusCode());
        assertTrue(res.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
                "a wildcard CORS header lets any page the developer is browsing read this");
    }

    @Test
    public void theDashboardTeachesItsPageToForwardTheToken() throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + PORT + "/?token="
                                + server.getAuthToken()))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("X-Nanometer-Token"),
                "the page must send the token, or every panel on it reads 401");
    }

    @Test
    public void theServerBindsLoopbackOnlyByDefault() throws Exception {
        // A dashboard exposing class names, stacks, SQL and sampler controls must not land on a
        // network interface unless someone asked for that.
        for (InetAddress address : InetAddress.getAllByName(InetAddress.getLocalHost().getHostName())) {
            if (address.isLoopbackAddress()) {
                continue;
            }
            try (Socket probe = new Socket()) {
                probe.connect(new InetSocketAddress(address, PORT), 400);
                fail("reachable on non-loopback address " + address.getHostAddress());
            } catch (IOException expected) {
                // Refused or unreachable is the point.
            }
        }
    }

    @Test
    public void theSystemEndpointReportsWhatTheToolItselfIsDropping() throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + PORT + "/api/system?token="
                                + server.getAuthToken()))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, res.statusCode());
        // getDroppedCount() was counted from the start and shown nowhere, so a tool shedding
        // telemetry still presented a confident dashboard.
        assertTrue(res.body().contains("droppedEvents"), "body: " + res.body());
        assertTrue(res.body().contains("bufferDepth"), "body: " + res.body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + PORT + path))
                .header("X-Nanometer-Token", server.getAuthToken())
                .GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + PORT + path))
                .header("X-Nanometer-Token", server.getAuthToken())
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    public void everyQueryTheDashboardShipsRunsAgainstTheRealSchema(@TempDir Path dir) throws Exception {
        String db = dir.resolve("metrics.db").toString();
        MetricDatabaseFlusher flusher = new MetricDatabaseFlusher(
                DriverManager.getConnection("jdbc:sqlite:" + db), new MetricRingBuffer(16), aggregator);
        MetricQueryService queries = new MetricQueryService(MetricQueryService.openReadOnly(db));
        server.stop();
        server = new NanometerVisualizerServer(PORT, aggregator, flusher, queries, null, null, null);
        server.start();
        try {
            // Any SELECT that reads a table, wherever on the page it is written down.
            Matcher shipped = Pattern.compile("SELECT [^\"<]*? FROM [^\"<]*?;").matcher(get("/").body());
            int found = 0;
            while (shipped.find()) {
                found++;
                String answer = post("/api/sql", shipped.group()).body();
                assertFalse(answer.contains("\"error\""), shipped.group() + " gave " + answer);
            }
            assertTrue(found >= 3, "found only " + found + " queries on the page");
        } finally {
            server.stop();
            queries.close();
            flusher.shutdown();
        }
    }

    @Test
    public void theDashboardLoadsNothingFromAnotherHost() throws Exception {
        // An unpinned CDN script ran in a page that holds the token and an SQL endpoint, and
        // without internet access the page died at the first chart with nothing below it working.
        String page = get("/").body();
        assertFalse(Pattern.compile("(src|href)\\s*=\\s*[\"']?(https?:)?//").matcher(page).find());
    }

    @Test
    public void aControlValueThatMakesNoSenseIsRefusedAndChangesNothing() throws Exception {
        String before = get("/api/control").body();

        for (String body : new String[]{"rate=NaN", "rate=fast", "tail=maybe", "rate=0.5&tail=maybe", "rat=0.5"}) {
            HttpResponse<String> res = post("/api/control", body);
            assertEquals(400, res.statusCode(), body + " was answered with " + res.body());
        }

        assertEquals(before, get("/api/control").body());
    }

    @Test
    public void anOversizedBodyIsRefused() throws Exception {
        assertEquals(413, post("/api/control", "rate=" + "1".repeat(1_000_000)).statusCode());
    }

    @Test
    public void onlyTheExactPathIsAnEndpoint() throws Exception {
        // HttpServer contexts match by prefix.
        assertEquals(404, get("/api/graphite").statusCode());
    }

    @Test
    public void theTokenInThePageUrlIsNotLeakedOnward() throws Exception {
        HttpResponse<String> page = get("/");
        assertEquals("no-referrer", page.headers().firstValue("Referrer-Policy").orElse(""));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'none'"));
    }

    @Test
    public void resetStartsANewRound() throws Exception {
        aggregator.processEvent(new RelationalMetricEvent(
                10, 0, 1, "OldRound", "call", 15_000_000L, "NONE", System.currentTimeMillis()));
        assertTrue(get("/api/graph").body().contains("OldRound"));

        assertEquals(200, post("/api/control", "reset=true").statusCode());

        assertFalse(get("/api/graph").body().contains("OldRound"),
                "the page alone was cleared, and the next poll a second later brought it all back");
    }

    @Test
    public void thePackageFilterIsReplacedAsAWhole() throws Exception {
        post("/api/control", "packages=com.a%2C%20com.b");
        assertEquals(200, post("/api/control", "packages=com.b,com.c").statusCode());

        String state = get("/api/control").body();
        assertTrue(state.contains("com.b") && state.contains("com.c") && !state.contains("com.a"), state);

        post("/api/control", "packages=");
        assertTrue(get("/api/control").body().contains("\"packages\":[]"));
    }

    @Test
    public void aPortThatIsTakenIsReportedAsNotRunning() {
        NanometerVisualizerServer second = new NanometerVisualizerServer(PORT, aggregator, null);
        second.start();
        assertFalse(second.isRunning());

        NanometerVisualizerServer anyPort = new NanometerVisualizerServer(0, aggregator, null);
        anyPort.start();
        try {
            assertTrue(anyPort.isRunning());
            assertNotEquals(0, anyPort.getPort());
        } finally {
            anyPort.stop();
        }
    }

    @Test
    public void theDashboardDoesNotKeepTheHostRunning() {
        List<Thread> ours = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("HTTP-Dispatcher") || t.getName().startsWith("nanometer-"))
                .toList();
        assertFalse(ours.isEmpty());
        assertEquals(List.of(), ours.stream().filter(t -> !t.isDaemon()).toList(),
                "a program whose main returns must still exit");
    }

    @Test
    public void theUrlNamesTheAddressThatIsBound() throws Exception {
        URI url = URI.create(server.getUrl());
        assertEquals(InetAddress.getLoopbackAddress().getHostAddress(), url.getHost(),
                "localhost may resolve to an address where somebody else is listening");
        assertEquals(200, client.send(HttpRequest.newBuilder(url).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
    }
}
