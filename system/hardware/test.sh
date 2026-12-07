#!/bin/bash
# Host checks for the hardware broker spike: plain JDK 17, no Android SDK or device.
set -euo pipefail
cd "$(dirname "$0")/../.."
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}"
out=system/hardware/out/tests
rm -rf "$out" && mkdir -p "$out"
"${JAVA_BIN}javac" -Xlint:all -Werror --release 17 -d "$out" system/hardware/src/org/agentos/hardware/*.java system/hardware/tests/HardwareSpikeTest.java
"${JAVA_BIN}java" -cp "$out" org.agentos.hardware.HardwareSpikeTest
python3 tests/hardware-sepolicy-draft.test.py
