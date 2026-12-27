# 🏛️ Nanometer Architecture Specification

Nanometer is a zero-dependency, modular embedded observability toolkit designed to provide runtime APM telemetry, span correlation, and dynamic call topology graph inference without requiring manual metric instrumentation.

---

## 🧩 High-Level System Architecture

```mermaid
graph TD
    App[Application Code / Business Service] -->|Execution / Exception| Agent[ByteBuddy Dynamic Interceptor]
    Agent -->|Span Context Tracking| RingBuffer[Lock-Free MetricRingBuffer]
    RingBuffer -->|Load Shedding Drop| DroppedCounter[Dropped Count Metric]
    RingBuffer -->|Async Batch Drain| Flusher[MetricDatabaseFlusher]
    Flusher -->|WAL Mode Inserts| SQLite[(Embedded SQLite DB: .nanometer/metrics.db)]
    Flusher -->|In-Memory Processing| DAG[GraphMetricAggregator DAG]
    DAG -->|Topology Inference| Discovery[GraphAutoDiscoveryEngine]
    Discovery -->|REST API /api/graph| Server[NanometerVisualizerServer]
    Server -->|HTML5 Canvas & UI| WebClient[Live Browser Dashboard, token required]
```

---

## 📦 Multi-Module Decoupling & Structure

The repository is divided into 8 decoupled submodules following strict architectural boundaries:

```mermaid
graph LR
    BOM[nanometer-bom] -.-> Model[nanometer-model]
    Model --> Core[nanometer-core]
    Core --> Storage[nanometer-storage]
    Core --> Agent[nanometer-agent]
    Core & Storage --> Visualizer[nanometer-visualizer]
    Model & Core & Storage & Agent & Visualizer --> API[nanometer-api]
    API --> Example[nanometer-example]
```

### Module Responsibilities
1. **`nanometer-bom`**: Bill of Materials managing dependency versions across all modules.
2. **`nanometer-model`**: Pure immutable domain model (`RelationalMetricEvent`). Zero external dependencies.
3. **`nanometer-core`**: Lock-free circular buffer (`MetricRingBuffer`), graph causality aggregator (`GraphMetricAggregator`), root cause and anomaly analysis, trace context, OTLP export, and chart inference engine (`GraphAutoDiscoveryEngine`).
4. **`nanometer-storage`**: Background batch persistence worker (`MetricDatabaseFlusher`) with WAL SQLite management.
5. **`nanometer-agent`**: Bytecode interception engine (`AutoMetricInterceptor`) and Java Agent dynamic attach bootstrap (`NanometerAgent`).
6. **`nanometer-visualizer`**: Embedded JDK `HttpServer` web dashboard and REST API (`NanometerVisualizerServer`).
7. **`nanometer-api`**: Main facade API (`Nanometer`), entry point of the `-javaagent` flag (`AgentLauncher`), runtime lifecycle management, shaded all-in-one distribution JAR, and ArchUnit architecture tests.
8. **`nanometer-example`**: End-to-end e-commerce order processing system demonstrating auto-instrumentation.

---

## ⚡ Key Architectural Subsystems

### 1. Zero-Allocation Hot Path (`MetricRingBuffer`)
* Pre-allocated bounded ring buffer using `AtomicReferenceArray<RelationalMetricEvent>`.
* Atomic CAS write and read sequence cursor progression.
* If buffer capacity is reached (e.g. under extreme peak loads), calls to `.offer()` drop the span and count it instead of waiting, so the application is never slowed down by a full buffer.

### 2. Causality & Dependency Topology Inference (`GraphMetricAggregator`)
* `ThreadLocal` span propagation automatically tracks `traceId`, `parentSpanId`, and `currentSpanId`.
* When a child method executes inside a parent method, an edge `Parent -> Child` is recorded.
* When an exception leaves a method, an error edge `Method -> ExceptionNode` is created. Every caller it passes through gets one too, so `RootCauseAnalyzer` subtracts the failures a method's callees account for before it names a root cause.
* Causality is per thread. Work handed to an executor starts a trace of its own.

### 3. Embedded Local Storage (`MetricDatabaseFlusher`)
* Background single-thread scheduled executor empties the buffer every 500ms, in transactions of up to 2,000 events, and once more on shutdown.
* Local SQLite initialized with `PRAGMA journal_mode=WAL;` and `PRAGMA synchronous=NORMAL;` for high-throughput concurrent writes without locking readers.
* Rows older than 6 hours, and the oldest beyond 1,000,000, are deleted every minute.

### 4. Instrumentation Boundaries (`NanometerAgent`)
* Nanometer's own classes, Byte Buddy, the SQLite driver and the JDK are never instrumented, whatever prefix is given.
* A prefix matches whole package names: `com.example.order` does not include `com.example.orders`.
* When installed prefixes overlap, the outermost one instruments a class, so a call is recorded once.

---

## 🗺️ Code-Karta Generated Architecture Diagrams

The following architecture diagrams were generated directly from source code analysis using [code-karta](https://github.com/PIsberg/codekarta):

### Class & Domain Topology
![Class Diagram](diagrams/class-diagram.svg)

### Stitched Multi-Tier Call Sequence & Exception Flow
![Sequence Diagram](diagrams/orderservice-sequence-diagram.svg)
