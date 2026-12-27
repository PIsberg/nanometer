---
paths: ["**/NanometerAgent.java"]
---

<!-- VIBETAGS-START -->
# Rules for NanometerAgent

## Core Functionality
- **Sensitivity**: High
- **Note**: Java Agent entrypoint performing bytecode transformation

## Public API Surface Protection
- **Rule**: Exposes public API. Preserve signature, Javadoc, and behavior without breaking backwards or source compatibility.
- **Reason**: Java Agent CLI and dynamic attach entrypoint
<!-- VIBETAGS-END -->
