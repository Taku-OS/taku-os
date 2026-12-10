#!/bin/bash
# Build isolated Android probes; does not install or launch anything.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
output=out/speedup-device
mkdir -p "$output/classes" "$output/dex"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$output/classes" \
 system/assistant/broker/org/agentos/lab/ScreenScreenshotWindow.java \
 system/assistant/broker/org/agentos/lab/BuiltinMcpConfig.java \
 system/assistant/broker/org/agentos/lab/MagpieWorkerRelay.java \
 system/assistant/broker/org/agentos/lab/MagpieGatewayAuth.java \
 system/assistant/tests/org/agentos/lab/ScreenScreenshotWindowTest.java \
 system/assistant/tests/org/agentos/lab/SpeedupDeviceProbe.java
"$JDK/bin/jar" --create --file "$output/classes.jar" -C "$output/classes" .
JAVA_HOME="$JDK" "$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$output/dex" "$output/classes.jar"
"$JDK/bin/jar" --create --file "$output/probe.jar" -C "$output/dex" classes.dex
