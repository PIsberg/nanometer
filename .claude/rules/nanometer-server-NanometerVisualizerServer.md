---
paths: ["**/NanometerVisualizerServer.java"]
---

<!-- VIBETAGS-START -->
# Rules for NanometerVisualizerServer

## Thread-Safety Guarantee
- **Strategy**: SYNCHRONIZED
- **Note**: Thread-safe server lifecycle management

## Public API Surface Protection
- **Rule**: Exposes public API. Preserve signature, Javadoc, and behavior without breaking backwards or source compatibility.
- **Reason**: Embedded APM server dashboard lifecycle and REST analytics APIs
<!-- VIBETAGS-END -->
