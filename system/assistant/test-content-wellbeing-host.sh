#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out=$(mktemp -d "${TMPDIR:-/tmp}/taku-content-wellbeing.XXXXXX")
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json-20240303.jar"
python3 -B scripts/fetch-host-json.py "$task_json"
"$JDK/bin/javac" --release 17 -cp "$task_json:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/{WorkspaceAccess,SensitiveAppPolicy,AppBudgetStore,ContentWellbeingPolicy,ContentSignals,AppUsageWindow,AppUsageProbe}.java \
 system/assistant/src/org/agentos/assistant/{AppBudgetAccess,ContentBudgetManager,AppBudgetClock,AppBudgetNotification,AppBudgetService}.java \
 system/assistant/tests/song-mic/org/agentos/assistant/R.java \
 system/island/tests/host-shims/android/util/*.java system/island/src/com/android/systemui/taku/island/IslandPayload.java \
 system/assistant/tests/host/{AppBudgetNotificationTest,AppBudgetClockTest,AppBudgetAccessTest}.java \
 system/assistant/tests/org/agentos/lab/{AppUsageRecoveryTest,ContentSignalsTest,ContentWellbeingTest}.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.ContentSignalsTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.ContentWellbeingTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.AppBudgetNotificationTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.AppBudgetClockTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.AppUsageRecoveryTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.AppBudgetAccessTest
