# ⚡ Nanometer: Zero-Dependency Embedded Observability Toolkit

> **Zero-boilerplate APM and automated dependency topology graph inference for Java libraries and microservices, with an allocation-free ring buffer on the instrumented path.**

[![CI Matrix (JDK 21, 25, 26 | Maven & Gradle)](https://github.com/PIsberg/nanometer/actions/workflows/ci.yml/badge.svg)](https://github.com/PIsberg/nanometer/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

---

## 📸 Embedded APM & Multi-Round Topology Visualizer

![Nanometer Embedded APM Dashboard](docs/assets/nanometer_apm_dashboard.png)

---

## 🚀 Key Features

* **Zero-Boilerplate Bytecode Interception**: Byte Buddy `Advice` is inlined into the methods of the package you name. No generated classes and no changes to business code; `Nanometer.shutdown()` restores the original bytecode.
* **Zero-Allocation Hot Path**: Lock-free pre-allocated `MetricRingBuffer` (Disruptor pattern) with automatic load shedding when it is full. The dashboard shows how many spans were dropped.
* **Automated Causality & Topology Inference**: Tracks nested calls on each thread to build caller-callee graphs, and separates the method an exception came from from the callers it passed through. Work handed to another thread starts a new trace.
* **Embedded Local Storage (WAL)**: Asynchronous micro-batching into local SQLite in WAL mode (`.nanometer/metrics.db`), limited to 6 hours and 1,000,000 rows.
* **Interactive Web Dashboard**: Embedded JDK `HttpServer` (zero external dependencies) serving real-time telemetry, multi-round historical comparison, and high-density topologies. Bound to loopback and gated by a token printed at startup, as `http://127.0.0.1:9090/?token=...`.
* **Distributed Traces**: Reads and writes W3C `traceparent` headers and exports to an OpenTelemetry collector over OTLP/JSON. See the [Usage Guide](docs/usage.md).
* **Hardware & JVM Telemetry**: Built-in `SystemMetricsSampler` tracking Process/System CPU %, Heap & Non-Heap Memory, active threads, and uptime.
* **Dual Build System**: First-class build support for both **Maven** and **Gradle** across **JDK 21, 25, 26**.
* **AI Governance & Guardrails**: Integrated with [VibeTags](https://github.com/PIsberg/vibetags) providing tiered guardrails for both Claude (`CLAUDE.md`, `.claude/rules/*.md`) and Gemini (`GEMINI.md`).
* **Rigorous Architecture & Concurrency Testing**: [ArchUnit](https://www.archunit.org/) rules for the module boundaries, [async-test-lib](https://github.com/PIsberg/async-test-lib) for the buffer and the aggregator, PMD, and integration tests that run the shaded JAR as an agent in a separate JVM.

---

## 🖥️ What the GUI Supports

The embedded Nanometer dashboard, reachable on loopback at the tokenised URL printed at startup, provides an enterprise APM experience with zero configuration:

### 1. Multi-Round Simulation & Historical Snapshotting
* **Round History Management**: Capture snapshots across distinct load testing rounds (e.g. *Round 1: Baseline Warmup*, *Round 2: Peak Stress*, *Round 3: Chaos/Degraded*).
* **Live vs Historical Mode**: Instantly toggle between real-time streaming telemetry and frozen historical rounds to compare performance regression and latency shifts.
* **Telemetry Reset**: One click clears the graph, the anomalies and the flamegraph on the server and starts a fresh round. The SQLite history is kept.

### 2. High-Density Scalability for Massive Systems
* **Interactive Topology Canvas**: Smooth pan-and-drag and mouse-wheel zoom (`0.2x` to `4.0x`) with "Fit to Screen" and zoom controls to explore hundreds of service and method nodes.
* **Package / Component Clustering**: Toggle **"Group by Package"** to collapse methods into their packages (e.g., `com.example.order`, `com.example.payment`) and see the calls between them.
* **Search & Fast Filtering**: Client-side search by method, class or package.
* **Errors Only Toggle**: Show only the methods that failed.

### 3. Real-Time Hardware & JVM Resource Gauges
* **Process & System CPU Load**: Live percentage with color-coded warning/danger thresholds.
* **JVM Heap Utilization**: Live MB used vs maximum committed heap.
* **Non-Heap Memory**: Real-time Metaspace and CodeCache tracking.
* **Active Threads & Processors**: Live thread count alongside available CPU cores.
* **Rolling Time-Series Chart**: CPU and heap over the last 60 samples.
* **Spans Dropped**: How much of the traffic the profiler itself had to shed.

### 4. Method Performance & Latency Analytics
* **Top Slowest Methods Chart**: Side-by-side comparison of P95 vs Average execution times.
* **Method Telemetry Grid**: Full searchable table reporting calls, errors, P95, and average latency.
* **JSON REST Endpoints**:
  - `GET /api/graph`: Returns the full topology DAG, node stats, and system snapshot.
  - `GET /api/system`: Returns live JVM and CPU utilization JSON.
  - The [Usage Guide](docs/usage.md) lists the rest.

### 5. Diagnosis
* **Flamegraph** of the calls that took 50 ms or longer.
* **Root Cause Analysis**: The methods failures started in, how often, and which callers they took down.
* **SQL Console**: Read-only queries against the span history, stopped after 5 seconds.
* **Runtime Control**: Sample rate, tail sampling and the packages to record, without a restart.

The page loads nothing from other hosts, so it also works offline.

---

## 📦 Modules

* `nanometer-bom`: Bill of Materials for dependency management.
* `nanometer-model`: Core immutable telemetry records (`RelationalMetricEvent`).
* `nanometer-core`: Lock-free `MetricRingBuffer`, `GraphMetricAggregator`, `SystemMetricsSampler`, and `GraphAutoDiscoveryEngine`.
* `nanometer-storage`: Embedded SQLite WAL batch flusher (`MetricDatabaseFlusher`).
* `nanometer-agent`: Byte Buddy interceptor and dynamic Java agent attach (`NanometerAgent`).
* `nanometer-visualizer`: Embedded JDK HTTP server serving real-time dashboard and REST API.
* `nanometer-api`: Main bootstrap facade (`Nanometer`), shaded all-in-one JAR, and integration test suite.
* `nanometer-example`: Live e-commerce order simulation generating continuous traffic.

---

## 🛠️ Build & Test

### Maven
```bash
mvn clean verify
```

`verify` also runs PMD and the integration tests against the shaded JAR; `mvn test` runs neither.

### Gradle
```bash
gradle test
```

Gradle takes its dependency versions from `pom.xml`.

---

## 📦 Getting Started

### 1. Programmatic Attachment (Inside a Library or Service)

```java
import nanometer.Nanometer;

public class MyLibrary {
    static {
        // Auto-instrument all classes in your package
        Nanometer.install("com.mylibrary");
        
        // Launch embedded web visualizer on port 9090
        Nanometer.startVisualizer(9090);
    }
}
```

### 2. Java Agent Attachment (Without Code Changes)

```bash
java -javaagent:nanometer-api-0.1.0-all.jar=com.myapp -jar myapp.jar
```

This starts the store and the dashboard too. The URL with its access token is printed at startup.

---

## 🌐 Documentation

* [Architecture Guide](docs/architecture.md): Deep-dive into lock-free buffers, WAL storage, and bytecode interception.
* [Workflow Guide](docs/workflow.md): CI matrix, multi-JDK testing, and release procedures.
* [Usage Guide](docs/usage.md): Configuration, visualizer dashboard customization, and CLI commands.
* [AI Agent Skill](.gemini/skills/nanometer-usage/SKILL.md): Automated prompt instructions for Gemini and Claude agents.
