#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-activity-history.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Compile production against the Android JSON API, then run with the pinned host implementation.
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/{ContentSignals,WorkspaceAccess,SensitiveAppPolicy}.java \
 system/assistant/src/org/agentos/assistant/{NativeAppAccess,MediaImageRows,AppBudgetAccess,AppUsageSessions,AppUsageSessionsLogic,RecordingAdditions,ActivityHistoryStore}.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/activity-history/org/agentos/assistant/ActivityHistoryStoreTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.ActivityHistoryStoreTest
