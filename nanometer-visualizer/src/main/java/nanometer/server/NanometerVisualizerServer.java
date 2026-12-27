package nanometer.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import nanometer.anomaly.AnomalyDetector;
import nanometer.anomaly.RootCauseAnalyzer;
import nanometer.discovery.GraphAutoDiscoveryEngine;
import nanometer.export.OtlpJsonExporter;
import nanometer.graph.GraphMetricAggregator;
import nanometer.json.Json;
import nanometer.model.RelationalMetricEvent;
import nanometer.profiling.JfrProfileSampler;
import nanometer.sampling.AdaptiveSampler;
import nanometer.storage.MetricDatabaseFlusher;
import nanometer.storage.MetricQueryService;
import nanometer.system.SystemMetricsSampler;
import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AIPublicAPI;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * Lightweight embedded visualizer server providing real-time APM telemetry, flamegraphs, SQL analytics, and root cause analysis.
 */
@AIPublicAPI(reason = "Embedded APM server dashboard lifecycle and REST analytics APIs")
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED, note = "Thread-safe server lifecycle management")
public class NanometerVisualizerServer {

    private final int port;
    private final GraphMetricAggregator aggregator;
    private final @Nullable MetricDatabaseFlusher flusher;
    private final @Nullable MetricQueryService queryService;
    private final AnomalyDetector anomalyDetector;
    private final JfrProfileSampler profileSampler;
    private final AdaptiveSampler adaptiveSampler;
    private @Nullable HttpServer server;
    private @Nullable ExecutorService executor;

    /**
     * Address the server binds to. Loopback by default: this dashboard exposes class and method
     * names, call stacks, exception cascades, a SQL endpoint and runtime sampler controls, none of
     * which belongs on a network interface unless someone asks for it explicitly.
     */
    private final InetAddress bindAddress;

    /**
     * Shared secret required by every request, the dashboard page included. The page reads it from
     * its own URL and sends it on, so a browser on another origin never sees it.
     */
    private final String authToken;

    public NanometerVisualizerServer(int port, GraphMetricAggregator aggregator, @Nullable MetricDatabaseFlusher flusher) {
        this(port, aggregator, flusher, null, null, null, null);
    }

    public NanometerVisualizerServer(
            int port,
            GraphMetricAggregator aggregator,
            @Nullable MetricDatabaseFlusher flusher,
            @Nullable MetricQueryService queryService,
            @Nullable AnomalyDetector anomalyDetector,
            @Nullable JfrProfileSampler profileSampler,
            @Nullable AdaptiveSampler adaptiveSampler
    ) {
        this(port, aggregator, flusher, queryService, anomalyDetector, profileSampler, adaptiveSampler,
                InetAddress.getLoopbackAddress(), generateToken());
    }

    /**
     * @param bindAddress pass a non-loopback address only deliberately; see {@link #bindAddress}
     * @param authToken   secret required on every {@code /api/*} request
     */
    public NanometerVisualizerServer(
            int port,
            GraphMetricAggregator aggregator,
            @Nullable MetricDatabaseFlusher flusher,
            @Nullable MetricQueryService queryService,
            @Nullable AnomalyDetector anomalyDetector,
            @Nullable JfrProfileSampler profileSampler,
            @Nullable AdaptiveSampler adaptiveSampler,
            InetAddress bindAddress,
            String authToken
    ) {
        this.port = port;
        this.aggregator = aggregator;
        this.flusher = flusher;
        this.queryService = queryService;
        this.anomalyDetector = anomalyDetector != null ? anomalyDetector : new AnomalyDetector();
        this.profileSampler = profileSampler != null ? profileSampler : new JfrProfileSampler();
        this.adaptiveSampler = adaptiveSampler != null ? adaptiveSampler : new AdaptiveSampler();
        this.bindAddress = bindAddress;
        this.authToken = authToken;
    }

    private static String generateToken() {
        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        return HexFormat.of().formatHex(raw);
    }

    /** The token a caller must present, so an embedder can build its own dashboard URL. */
    public String getAuthToken() {
        return authToken;
    }

    public synchronized void start() {
        if (server != null) {
            return;
        }
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
            route(s, "/", Map.of("GET", this::dashboard));
            route(s, "/api/graph", Map.of("GET", exchange -> graph()));
            route(s, "/api/system", Map.of("GET", exchange -> system()));
            route(s, "/api/flamegraph", Map.of("GET", exchange -> flamegraph()));
            route(s, "/api/anomalies", Map.of("GET", exchange -> anomalies()));
            route(s, "/api/rca", Map.of("GET", exchange -> rootCauses()));
            route(s, "/api/sql", Map.of("POST", this::sql));
            route(s, "/api/control", Map.of("GET", exchange -> readControl(), "POST", this::writeControl));
            route(s, "/api/otlp", Map.of("GET", exchange -> otlp()));
            // The default executor runs every handler on the dispatcher thread, so one expensive
            // /api/sql aggregation blocked every other endpoint, the dashboard included.
            ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "nanometer-visualizer");
                t.setDaemon(true);
                return t;
            });
            s.setExecutor(pool);
            startAsDaemon(s);
            this.executor = pool;
            this.server = s;
            System.out.println("[Nanometer] Embedded APM Dashboard live at " + getUrl());
            if (!bindAddress.isLoopbackAddress()) {
                System.out.println("[Nanometer] WARNING: bound to " + bindAddress.getHostAddress()
                        + ", so the dashboard and its SQL endpoint are reachable from the network");
            }
        } catch (IOException e) {
            System.err.println("[Nanometer] Failed to start visualizer on port " + port + ": " + e.getMessage());
        }
    }

    /**
     * Starts the server from a daemon thread, because its dispatcher thread inherits that from
     * whoever starts it. Started from {@code main}, it kept a finished program running for good.
     */
    private static void startAsDaemon(HttpServer s) throws IOException {
        Thread starter = new Thread(s::start, "nanometer-visualizer-start");
        starter.setDaemon(true);
        starter.start();
        try {
            starter.join();
        } catch (InterruptedException e) {
            s.stop(0);
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while starting", e);
        }
    }

    /** False after a {@link #start} that could not bind its port. */
    public synchronized boolean isRunning() {
        return server != null;
    }

    /** The port being served, which differs from the requested one when that was 0. */
    public synchronized int getPort() {
        return server != null ? server.getAddress().getPort() : port;
    }

    /**
     * Address of the dashboard, token included. It names the address that is bound and not
     * {@code localhost}, which may resolve to {@code ::1}: whatever listens there on the same port
     * would be handed the token.
     */
    public String getUrl() {
        InetAddress host = bindAddress.isAnyLocalAddress() ? InetAddress.getLoopbackAddress() : bindAddress;
        String literal = host instanceof Inet6Address ? "[" + host.getHostAddress() + "]" : host.getHostAddress();
        return "http://" + literal + ":" + getPort() + "/?token=" + authToken;
    }

    public synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    /** Largest request body read. The longest legitimate one is an SQL query typed by hand. */
    private static final int MAX_BODY_BYTES = 64 * 1024;

    /** How much of a refused body is read and thrown away so that the refusal can be delivered. */
    private static final long MAX_DISCARDED_BYTES = 8L * 1024 * 1024;

    private static final class Response {
        private final int status;
        private final String contentType;
        private final String body;

        Response(int status, String contentType, String body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
        }

        static Response json(String body) {
            return new Response(200, "application/json; charset=UTF-8", body);
        }

        static Response error(int status, String message) {
            return new Response(status, "application/json; charset=UTF-8",
                    "{\"error\":\"" + Json.escape(message) + "\"}");
        }
    }

    private interface Endpoint {
        Response handle(HttpExchange exchange) throws IOException;
    }

    /** A request that is refused, with the status and message the client gets. */
    private static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** Serves {@code path} with what every endpoint shares: authentication, routing and errors. */
    private void route(HttpServer s, String path, Map<String, Endpoint> byMethod) {
        s.createContext(path, exchange -> {
            Response response;
            try {
                response = respond(exchange, path, byMethod);
            } catch (Refused e) {
                response = Response.error(e.status, String.valueOf(e.getMessage()));
            } catch (RuntimeException e) {
                // Left to HttpServer, this closed the connection without an answer or a trace.
                System.err.println("[Nanometer] " + path + " failed: " + e);
                response = Response.error(500, "internal error, see the application's standard error");
            }
            send(exchange, response);
        });
    }

    private Response respond(HttpExchange exchange, String path, Map<String, Endpoint> byMethod) throws IOException {
        // The page is gated too. Serving it unauthenticated would hand the token to anyone who
        // could reach the port, which is exactly the case a token is meant to cover.
        if (!isAuthorized(exchange)) {
            return Response.error(401, "missing or invalid token; the dashboard URL printed at startup carries it");
        }
        // HttpServer matches contexts by prefix, so /api/graphite would reach /api/graph.
        if (!path.equals(exchange.getRequestURI().getPath())) {
            return Response.error(404, "no such endpoint");
        }
        Endpoint endpoint = byMethod.get(exchange.getRequestMethod());
        if (endpoint == null) {
            exchange.getResponseHeaders().set("Allow", String.join(", ", byMethod.keySet()));
            return Response.error(405, "method not allowed");
        }
        return endpoint.handle(exchange);
    }

    private Response dashboard(HttpExchange exchange) {
        // The token is in this page's URL and the page can run SQL. The policy leaves injected
        // markup nowhere to send either: no host but this one can be contacted.
        exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'none'; "
                + "script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; "
                + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        return new Response(200, "text/html; charset=UTF-8", DASHBOARD_PAGE);
    }

    private static final String DASHBOARD_PAGE = loadDashboard();

    private static String loadDashboard() {
        try (InputStream in = NanometerVisualizerServer.class.getResourceAsStream("dashboard.html")) {
            if (in == null) {
                throw new IllegalStateException("dashboard.html is missing from the nanometer-visualizer jar");
            }
            // The queries live beside the schema in the storage module. A copy in the page went on
            // naming a table that no longer existed, and every one of them failed.
            String queries = "{\"slowest\":\"" + Json.escape(MetricQueryService.getTopSlowestQuery())
                    + "\",\"exceptions\":\"" + Json.escape(MetricQueryService.getExceptionBreakdownQuery())
                    + "\",\"timeline\":\"" + Json.escape(MetricQueryService.getThroughputTimelineQuery()) + "\"}";
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("{{QUERIES}}", queries);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Response graph() {
        if (flusher != null) {
            flusher.flushBatch();
        }
        return Response.json(GraphAutoDiscoveryEngine.generateGraphJson(aggregator));
    }

    private Response system() {
        // The tool's own health travels with the host's. A profiler that silently sheds spans
        // while presenting a confident dashboard is the worst failure mode available to it, and
        // getDroppedCount() was counted and never shown anywhere.
        String host = SystemMetricsSampler.captureSnapshot().toJson();
        return Response.json(host.substring(0, host.length() - 1)
                + ",\"nanometer\":{"
                + "\"bufferDepth\":" + (flusher != null ? flusher.getBufferDepth() : 0) + ","
                + "\"droppedEvents\":" + (flusher != null ? flusher.getDroppedEventCount() : 0L)
                + "}}");
    }

    private Response flamegraph() {
        return Response.json(profileSampler.generateFlamegraphJson());
    }

    private Response anomalies() {
        return Response.json(anomalyDetector.getAnomaliesJson());
    }

    private Response rootCauses() {
        String findings = RootCauseAnalyzer.analyze(aggregator).stream()
                .map(RootCauseAnalyzer.RootCauseFinding::toJson)
                .collect(Collectors.joining(","));
        return Response.json("{\"findings\":[" + findings + "],\"markdown\":\""
                + Json.escape(RootCauseAnalyzer.generateMarkdownDiagnosis(aggregator)) + "\"}");
    }

    private Response sql(HttpExchange exchange) throws IOException {
        String query = readBody(exchange);
        if (queryService == null) {
            return Response.error(503, "SQLite query service not initialized or database offline");
        }
        return Response.json(queryService.executeQuery(query).toJson());
    }

    private Response otlp() {
        // This used to pass List.of(), so the endpoint always answered with an envelope
        // containing no spans however much telemetry had been collected.
        List<RelationalMetricEvent> spans = flusher != null ? flusher.recentEvents() : List.of();
        return Response.json(OtlpJsonExporter.exportToJson(OtlpJsonExporter.serviceName(), spans));
    }

    private Response readControl() {
        return Response.json(adaptiveSampler.toJson());
    }

    /**
     * Applies {@code key=value} pairs separated by {@code &} or whitespace: {@code rate}, {@code
     * tail}, {@code packages} (comma separated, empty for all) and {@code reset=true}. All of them
     * are checked before the first is applied, so a refused request changes nothing.
     */
    private Response writeControl(HttpExchange exchange) throws IOException {
        List<Runnable> changes = new ArrayList<>();
        for (String pair : readBody(exchange).trim().split("[&\\s]+")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                throw new Refused(400, "expected key=value, got \"" + pair + "\"");
            }
            changes.add(controlChange(pair.substring(0, eq), decode(pair.substring(eq + 1))));
        }
        changes.forEach(Runnable::run);
        return Response.json(adaptiveSampler.toJson());
    }

    private Runnable controlChange(String key, String value) {
        switch (key) {
            case "rate" -> {
                double rate = parseRate(value);
                return () -> adaptiveSampler.setSampleRate(rate);
            }
            case "tail" -> {
                boolean enabled = parseBoolean(key, value);
                return () -> adaptiveSampler.setTailSamplingEnabled(enabled);
            }
            case "packages" -> {
                List<String> packages = Arrays.stream(value.split(","))
                        .map(String::trim).filter(p -> !p.isEmpty()).toList();
                return () -> replacePackages(packages);
            }
            case "reset" -> {
                return parseBoolean(key, value) ? this::resetTelemetry : () -> { };
            }
            default -> throw new Refused(400, "unknown setting \"" + key + "\"; known: rate, tail, packages, reset");
        }
    }

    private static double parseRate(String value) {
        try {
            double rate = Double.parseDouble(value);
            if (rate >= 0.0 && rate <= 1.0) { // false for NaN as well
                return rate;
            }
        } catch (NumberFormatException ignored) {
            // Refused below, like a number out of range.
        }
        throw new Refused(400, "rate must be a number from 0 to 1, got \"" + value + "\"");
    }

    private static boolean parseBoolean(String key, String value) {
        if (!"true".equals(value) && !"false".equals(value)) {
            throw new Refused(400, key + " must be true or false, got \"" + value + "\"");
        }
        return Boolean.parseBoolean(value);
    }

    private void replacePackages(List<String> packages) {
        // Added before the others go: an empty set means "everything", even for a moment.
        packages.forEach(adaptiveSampler::addPackage);
        for (String active : List.copyOf(adaptiveSampler.getActivePackages())) {
            if (!packages.contains(active)) {
                adaptiveSampler.removePackage(active);
            }
        }
    }

    /** Starts a new profiling round. The SQLite history is kept. */
    private void resetTelemetry() {
        if (flusher != null) {
            flusher.flushBatch(); // or spans of the old round would arrive in the new one
        }
        aggregator.clear();
        anomalyDetector.clear();
        profileSampler.clear();
    }

    /** Compared in constant time so the token cannot be recovered a byte at a time. */
    private boolean isAuthorized(HttpExchange exchange) {
        String presented = exchange.getRequestHeaders().getFirst("X-Nanometer-Token");
        if (presented == null) {
            presented = queryParameter(exchange, "token");
        }
        return presented != null && MessageDigest.isEqual(
                presented.getBytes(StandardCharsets.UTF_8), authToken.getBytes(StandardCharsets.UTF_8));
    }

    private static @Nullable String queryParameter(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return decode(pair.substring(eq + 1));
            }
        }
        return null;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new Refused(400, "malformed percent-encoding");
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        InputStream in = exchange.getRequestBody();
        byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            // Closing with unread input resets the connection, and the client sees that instead of
            // the 413. Bounded, so that an endless body still ends here.
            discard(in);
            throw new Refused(413, "request body exceeds " + MAX_BODY_BYTES + " bytes");
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    /** Reads rather than skips: the JDK's body stream does not count skipped bytes as consumed. */
    private static void discard(InputStream in) throws IOException {
        byte[] sink = new byte[8192];
        long left = MAX_DISCARDED_BYTES;
        int read = 0;
        while (left > 0 && read >= 0) {
            read = in.read(sink);
            left -= read;
        }
    }

    private static void send(HttpExchange exchange, Response response) throws IOException {
        byte[] bytes = response.body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", response.contentType);
        // No Access-Control-Allow-Origin: the wildcard let any page the developer happened to be
        // browsing read every endpoint, including the SQL one, even on a loopback bind.
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(response.status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
