#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out=$(mktemp -d "${TMPDIR:-/tmp}/taku-activity-bridge.XXXXXX")
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
"$JDK/bin/javac" --release 17 -cp "$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/{ActivityHistoryBridge,NativeProviderCall,OffDevicePolicy}.java \
 system/assistant/tests/activity/org/agentos/lab/ActivityHistoryBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.ActivityHistoryBridgeTest
