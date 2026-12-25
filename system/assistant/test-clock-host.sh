#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-clock.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Clock semantics compile without Android or JSON; the store/provider compile against the real SDK.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" system/assistant/src/org/agentos/assistant/ClockLogic.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/ClockStore.java \
 system/assistant/src/org/agentos/assistant/ClockProvider.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/clock/org/agentos/assistant/ClockLogicTest.java \
 system/assistant/tests/clock/org/agentos/assistant/ClockStoreTest.java \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/ClockBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/clock/org/agentos/lab/ClockBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.ClockLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.ClockStoreTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.ClockBridgeTest
