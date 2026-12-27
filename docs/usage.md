# 📖 Nanometer User & Integration Guide

Nanometer is designed for instant drop-in telemetry with zero external configuration or infrastructure.

---

## 📦 Adding Nanometer to Your Project

### Maven
```xml
<dependency>
    <groupId>io.nanometer</groupId>
    <artifactId>nanometer-api</artifactId>
    <version>0.1.0</version>
</dependency>
```

### Gradle (Kotlin DSL)
```kotlin
implementation("io.nanometer:nanometer-api:0.1.0")
```

---

## 🚀 1. Programmatic Attachment

To instrument any Java library or microservice at startup:

```java
import nanometer.Nanometer;

public class Application {
    public static void main(String[] args) {
        // Automatically instrument all methods in your package
        Nanometer.install("com.mycompany.service");

        // Start embedded APM dashboard on port 9090; 0 picks a free port
        Nanometer.startVisualizer(9090);
        System.out.println(Nanometer.getVisualizerUrl());

        // Your normal business application logic
        runApplication();
    }
}
```

`Nanometer.install` throws `IllegalStateException` if it cannot attach or cannot open its store, and
leaves the application as it found it. `Nanometer.shutdown()` writes what is still buffered and
restores the original classes; when the JVM exits normally, the writing happens by itself. The
dashboard runs on daemon threads, so it does not keep a finished program alive.

JDK 21 and later print a warning when an agent attaches to a running JVM. Start with
`-XX:+EnableDynamicAgentLoading` to accept that, or use the agent flag below instead.

---

## ⚡ 2. Zero-Code Java Agent Attachment

To attach Nanometer to any existing compiled Java application without modifying code:

```bash
java -javaagent:nanometer-api-0.1.0-all.jar=com.mycompany -jar my-service.jar
```

The argument is the package to instrument, optionally followed by settings:

```bash
-javaagent:nanometer-api-0.1.0-all.jar=package=com.mycompany,port=9191
-javaagent:nanometer-api-0.1.0-all.jar=com.mycompany,dashboard=false
```

| Argument | Default | Meaning |
|---|---|---|
| `package=` (or just the name) | required | Package to instrument, subpackages included |
| `port=` | `9090` | Dashboard port; `0` picks a free one |
| `dashboard=` | `true` | `false` records without serving a dashboard |

A mistake in the arguments is reported on standard error, and the application starts without
Nanometer.

---

## ⚙️ 3. Configuration

System properties, set with `-D`:

| Property | Default | Meaning |
|---|---|---|
| `nanometer.db.path` | `.nanometer/metrics.db` | Where spans are stored |
| `nanometer.db.maxRows` | `1000000` | Oldest rows beyond this are deleted, as are rows older than 6 hours |
| `nanometer.agent.exclude` | none | Packages or classes to leave alone, comma separated |
| `nanometer.agent.debug` | `false` | Print classes that could not be instrumented |
| `nanometer.trace.maxBufferNanos` | `1000000000` | A trace open longer than this is reported span by span instead of as a whole |
| `nanometer.service.name` | `OTEL_SERVICE_NAME`, else `nanometer-service` | Service name in exported traces |

### Exporting to OpenTelemetry

Spans are sent to a collector as OTLP/JSON when one of the standard variables is set:

* `OTEL_EXPORTER_OTLP_ENDPOINT` is a base URL such as `http://collector:4318`; `/v1/traces` is added.
* `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` is used exactly as given and wins if both are set.

### Joining distributed traces

Hand the incoming header to `W3CTraceContext` where a request enters, and take the outgoing one from
it where a request leaves. The second names the innermost instrumented method running at that moment.

```java
W3CTraceContext.adoptIncoming(request.getHeader(W3CTraceContext.TRACEPARENT_HEADER));
try {
    handle(request);
} finally {
    W3CTraceContext.clear();
}

// In a client called while the request is being handled; null outside a trace
String traceparent = W3CTraceContext.outgoingTraceParent();
```

---

## 📊 4. Embedded APM Dashboard

Open the URL printed at startup, or the one `Nanometer.getVisualizerUrl()` returns:
```
http://127.0.0.1:9090/?token=...
```

The token is new on every start. Without it every request is answered with 401. The server listens
on loopback only.

The URL is printed to standard output with its token, in agent mode too. Where that output is
collected and widely readable, start with `dashboard=false`.

### Dashboard Features:
1. **Topology and Metrics**: Call counts, errors, p95 and average latency, and who calls whom.
2. **Flamegraph**: Where the calls that took 50 ms or longer spent their time.
3. **Anomaly and Root Cause Analysis**: Calls more than three standard deviations slower than their method's
   baseline, failures, and the methods those failures started in.
4. **SQL Console**: Read-only queries, up to 200 rows, stopped after 5 seconds.
5. **Runtime Control**: Sample rate, tail sampling, and which packages to record.

---

## 🔗 5. JSON REST API

Send the token with every request, as the `X-Nanometer-Token` header or the `token` query parameter.

| Request | Answer |
|---|---|
| `GET /api/graph` | Topology with call statistics, and a system snapshot |
| `GET /api/system` | CPU, memory, threads, and the profiler's own buffer depth and dropped spans |
| `GET /api/flamegraph` | Call tree of slow calls |
| `GET /api/anomalies` | Recent outliers and failures |
| `GET /api/rca` | Root causes, as `findings` and as `markdown` |
| `GET /api/otlp` | The last 500 spans as OTLP/JSON |
| `POST /api/sql` | Result of the query in the request body |
| `GET /api/control` | Current sampling settings |
| `POST /api/control` | Changes them: `rate=0.25&tail=true`, `packages=com.a,com.b` (empty for all), `reset=true` |

A setting that makes no sense is answered with 400 and changes nothing.

### `GET /api/graph`

**Sample Response**:
```json
{
  "nodes": [
    {
      "id": "com.example.order.OrderService.placeOrder",
      "label": "placeOrder",
      "calls": 142,
      "errors": 4,
      "p95": 38.45,
      "avg": 24.12,
      "isException": false
    },
    {
      "id": "Exception.SecurityException",
      "label": "SecurityException",
      "calls": 4,
      "errors": 4,
      "p95": 0.00,
      "avg": 0.00,
      "isException": true
    }
  ],
  "edges": [
    {
      "source": "com.example.order.OrderService.placeOrder",
      "target": "com.example.order.PaymentClient.chargeCreditCard",
      "calls": 142,
      "errors": 4
    }
  ]
}
```

---

## 🗄️ 6. Querying the Local SQLite Database

All recorded spans are batched to `.nanometer/metrics.db`. Durations are in nanoseconds. You can inspect raw telemetry using standard SQLite tools:

```bash
sqlite3 .nanometer/metrics.db "SELECT class_name, method_name, AVG(duration_ns) / 1e6 AS avg_ms, count(*) FROM execution_metrics GROUP BY class_name, method_name;"
```
