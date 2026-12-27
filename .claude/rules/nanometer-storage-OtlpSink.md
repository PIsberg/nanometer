---
paths: ["**/OtlpSink.java"]
---

<!-- VIBETAGS-START -->
# Rules for OtlpSink

## Observability Instrumentation
- **Rule**: Do not remove or rename instrumentation without flagging the affected dashboard.
- **Details**: Metrics: exportedBatchCount, droppedBatchCount, failedBatchCount.

## Public API Surface Protection
- **Rule**: Exposes public API. Preserve signature, Javadoc, and behavior without breaking backwards or source compatibility.
- **Reason**: Continuous OTLP export of collected spans
<!-- VIBETAGS-END -->
