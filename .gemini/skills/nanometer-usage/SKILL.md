---
name: nanometer-usage
description: Comprehensive operational guide for integrating, configuring, debugging, and operating the Nanometer zero-dependency embedded APM observability toolkit in Java applications.
---

# Nanometer Usage Skill for Gemini

Use this skill when you need to embed, configure, debug, or write tests for the Nanometer observability library.

---

## 🚀 Quick Setup

### 1. Dependencies

**Maven** (`pom.xml`):
```xml
<dependency>
    <groupId>io.nanometer</groupId>
    <artifactId>nanometer-api</artifactId>
    <version>0.1.0</version>
</dependency>
```

**Gradle** (`build.gradle.kts`):
```kotlin
implementation("io.nanometer:nanometer-api:0.1.0")
```

---

## ⚡ Core Integration Patterns

### Pattern A: In-Process Bootstrap (Standard Application)

Call `Nanometer.install()` at application entrypoint before worker threads start:

```java
import nanometer.Nanometer;

public class Main {
    public static void main(String[] args) {
        // Automatically instruments all classes under the target package prefix
        Nanometer.install("com.example.service");

        // Optional: Launch embedded web visualizer
        Nanometer.startVisualizer(9090);

        // Run application
        new App().start();
    }
}
```

### Pattern B: External Java Agent Attach

Run with `-javaagent` on JVM launch without altering codebase:

```bash
java -javaagent:nanometer-api-0.1.0-all.jar=com.example.service,port=9090 -jar app.jar
```

Store and dashboard are started too. `dashboard=false` records without serving one.

---

## 📊 Endpoints & Verification

* **HTML Dashboard**: `Nanometer.getVisualizerUrl()`, also printed at startup. It carries an access token; without it every request is answered with 401.
* **JSON REST API**: `http://127.0.0.1:<port>/api/graph`, with the token in the `X-Nanometer-Token` header
* **Local SQLite Store**: `.nanometer/metrics.db`, or the path in the `nanometer.db.path` property. Durations are in `duration_ns`.
* The other endpoints and properties are listed in `docs/usage.md`.

---

## 🧪 Testing Guidelines

When writing integration or unit tests involving Nanometer:

1. Give the test a store of its own, before installing:
   ```java
   System.setProperty("nanometer.db.path", tempDir.resolve("metrics.db").toString());
   ```
   If the test class is inside the instrumented package, name it in `nanometer.agent.exclude`. Otherwise the test method is the root of one trace, and its spans are held back until it returns.
2. Flush buffered events before assertions:
   ```java
   if (Nanometer.getDbFlusher() != null) {
       Nanometer.getDbFlusher().flushBatch();
   }
   ```
3. Assert on what was recorded. Do not add events by hand when there are none: that hides an agent that instruments nothing.
4. Shutdown gracefully in `@AfterAll`:
   ```java
   Nanometer.shutdown();
   ```

---

## 🛡️ Guardrail Rules

* **Hot-Path Zero Allocation**: Do not modify `MetricRingBuffer.offer()` to allocate objects or block threads.
* **Lock-Free Progression**: `MetricRingBuffer` uses atomic cursor manipulation. Never introduce synchronized blocks on buffer write path.
* **Shaded Relocation**: Always use the shaded artifact for distribution to prevent ByteBuddy / SQLite version collisions on host classpaths.
