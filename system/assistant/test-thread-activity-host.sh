#!/bin/bash
# The conversation list against the production broker sources: its activity record (ThreadActivity), and
# archiving, restoring, deleting, pinning and listing with the backend the phone has (SessionRemovalRuntime).
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
source scripts/task-broker.sh
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$PWD/out"
task_out="$(mktemp -d "$PWD/out/thread-activity-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR:$TASK_BROKER_LIBRARIES" "${TASK_BROKER_SOURCES[@]}" \
  system/assistant/tests/thread-activity/org/agentos/lab/ThreadActivityTest.java \
  system/assistant/tests/session-removals/org/agentos/lab/SessionRemovalRuntimeTest.kt
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" org.agentos.lab.ThreadActivityTest \
  system/agent-app/src/model/localAppReply.cases.json
# What the broker expects of the phone, in place of the broker's or the SDK's own class.
compile_jvm "$task_out/device" "$task_json" \
  system/assistant/tests/session-removals/device/org/agentos/lab/BoundedCommand.java \
  system/assistant/tests/session-removals/device/android/util/Log.java \
  system/assistant/tests/session-removals/device/android/system/Os.java
"$JDK/bin/java" -cp "$task_out/device:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" org.agentos.lab.SessionRemovalRuntimeTest
