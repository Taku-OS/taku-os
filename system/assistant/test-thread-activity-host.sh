#!/bin/bash
# The conversation list's activity record (ThreadActivity) against the production broker sources.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$PWD/out"
task_out="$(mktemp -d "$PWD/out/thread-activity-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
task_sources=()
while IFS= read -r task_source; do
  task_sources+=("$task_source")
done < <(find system/assistant/broker system/ai/client -name '*.java' -o -name '*.kt')
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" "${task_sources[@]}" \
  system/assistant/src/org/agentos/assistant/{ClawJobs,ClawIdentity}.java \
  system/assistant/tests/thread-activity/org/agentos/lab/ThreadActivityTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.ThreadActivityTest
