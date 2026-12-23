#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/reddit-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$task_out/classes"
source scripts/compile-jvm.sh
source scripts/task-broker.sh
compile_jvm "$task_out/native" "$task_json:$ANDROID_JAR:$TASK_BROKER_LIBRARIES" \
 "${TASK_BROKER_SOURCES[@]}" \
 system/assistant/tests/org/agentos/lab/RedditSearchProxyTest.java
"$JDK/bin/java" -cp "$task_out/native:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" \
 org.agentos.lab.RedditSearchProxyTest | tee "$task_out/result.txt"
