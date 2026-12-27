---
paths: ["**/Nanometer.java"]
---

<!-- VIBETAGS-START -->
# Rules for Nanometer

## Core Functionality
- **Sensitivity**: High
- **Note**: Main entrypoint and lifecycle manager for Nanometer embedded APM

## Thread-Safety Guarantee
- **Strategy**: SYNCHRONIZED
- **Note**: Thread-safe singleton lifecycle methods

## Public API Surface Protection
- **Rule**: Exposes public API. Preserve signature, Javadoc, and behavior without breaking backwards or source compatibility.
- **Reason**: Public entrypoint for embedding Nanometer in host applications and libraries
<!-- VIBETAGS-END -->
