#!/bin/bash
# The conversation list's activity record (ThreadActivity) against the production broker sources.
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
  system/assistant/tests/thread-activity/org/agentos/lab/ThreadActivityTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" org.agentos.lab.ThreadActivityTest \
  system/agent-app/src/model/localAppReply.cases.json
