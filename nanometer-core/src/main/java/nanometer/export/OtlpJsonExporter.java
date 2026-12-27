package nanometer.export;

import nanometer.json.Json;
import nanometer.model.RelationalMetricEvent;
import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AIPublicAPI;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * OpenTelemetry Protocol (OTLP) JSON exporter serializing RelationalMetricEvents into standard OTLP spans.
 */
@AIPublicAPI(reason = "OTLP span serialization and distributed tracing telemetry export")
public class OtlpJsonExporter {

    /**
     * One client for the life of the process. Building an HttpClient per export allocated a
     * selector thread and an executor each time, which for a periodic exporter is a thread leak
     * that only the garbage collector cleans up.
     */
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    /**
     * Where traces go, given the two standard OpenTelemetry variables. The signal-specific one is a
     * complete URL and wins; the general one is a base URL that every exporter extends with its own
     * path. Posting to the base itself is answered with 404 by a standard collector, which looked
     * like a collector problem rather than a wrong address.
     *
     * @param tracesEndpoint value of {@code OTEL_EXPORTER_OTLP_TRACES_ENDPOINT}
     * @param baseEndpoint   value of {@code OTEL_EXPORTER_OTLP_ENDPOINT}
     * @return the URL to post to, or {@code null} when neither is set
     */
    public static @Nullable String resolveTracesEndpoint(@Nullable String tracesEndpoint, @Nullable String baseEndpoint) {
        if (tracesEndpoint != null && !tracesEndpoint.isBlank()) {
            return tracesEndpoint.trim();
        }
        if (baseEndpoint == null || baseEndpoint.isBlank()) {
            return null;
        }
        String base = baseEndpoint.trim();
        // Earlier releases used this variable as the full URL, so accept one that already is.
        if (base.endsWith("/v1/traces")) {
            return base;
        }
        return base + (base.endsWith("/") ? "v1/traces" : "/v1/traces");
    }

    /**
     * Name this process reports itself under: the {@code nanometer.service.name} property, else the
     * standard {@code OTEL_SERVICE_NAME} variable, else {@code nanometer-service}.
     */
    public static String serviceName() {
        String configured = System.getProperty("nanometer.service.name", System.getenv("OTEL_SERVICE_NAME"));
        return configured != null && !configured.isBlank() ? configured : "nanometer-service";
    }

    public static String exportToJson(String serviceName, List<RelationalMetricEvent> events) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"resourceSpans\":[{\"resource\":{\"attributes\":[");
        sb.append("{\"key\":\"service.name\",\"value\":{\"stringValue\":\"").append(Json.escape(serviceName)).append("\"}},");
        sb.append("{\"key\":\"telemetry.sdk.name\",\"value\":{\"stringValue\":\"nanometer\"}}");
        sb.append("]},\"scopeSpans\":[{\"scope\":{\"name\":\"io.nanometer\"},\"spans\":[");

        List<String> spans = new ArrayList<>();
        for (RelationalMetricEvent e : events) {
            long startNanos = e.startTimestamp() * 1_000_000L;
            long endNanos = startNanos + e.durationNs();
            String traceIdHex = e.traceIdHex();
            String spanIdHex = String.format("%016x", e.currentSpanId());
            String parentSpanIdHex = e.parentSpanId() != 0 ? String.format("%016x", e.parentSpanId()) : "";
            boolean isErr = !"NONE".equalsIgnoreCase(e.exceptionType());

            StringBuilder span = new StringBuilder();
            span.append("{");
            span.append("\"traceId\":\"").append(traceIdHex).append("\",");
            span.append("\"spanId\":\"").append(spanIdHex).append("\",");
            if (!parentSpanIdHex.isEmpty()) {
                span.append("\"parentSpanId\":\"").append(parentSpanIdHex).append("\",");
            }
            span.append("\"name\":\"").append(Json.escape(e.className() + "." + e.methodName())).append("\",");
            span.append("\"kind\":1,"); // SPAN_KIND_INTERNAL
            span.append("\"startTimeUnixNano\":\"").append(startNanos).append("\",");
            span.append("\"endTimeUnixNano\":\"").append(endNanos).append("\",");
            span.append("\"attributes\":[");
            span.append("{\"key\":\"code.namespace\",\"value\":{\"stringValue\":\"").append(Json.escape(e.className())).append("\"}},");
            span.append("{\"key\":\"code.function\",\"value\":{\"stringValue\":\"").append(Json.escape(e.methodName())).append("\"}}");
            if (isErr) {
                span.append(",{\"key\":\"exception.type\",\"value\":{\"stringValue\":\"").append(Json.escape(e.exceptionType())).append("\"}}");
            }
            span.append("],");
            span.append("\"status\":{\"code\":").append(isErr ? 2 : 1).append("}"); // 2 = STATUS_CODE_ERROR, 1 = STATUS_CODE_OK
            span.append("}");

            spans.add(span.toString());
        }

        sb.append(String.join(",", spans));
        sb.append("]}]}]}");
        return sb.toString();
    }

    public static boolean sendToOtlpEndpoint(String endpointUrl, String serviceName, List<RelationalMetricEvent> events) {
        if (events.isEmpty()) {
            return true;
        }
        try {
            String payload = exportToJson(serviceName, events);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpointUrl))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<Void> response = CLIENT.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
