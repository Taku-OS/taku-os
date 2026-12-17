#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/reddit-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$task_out/classes"
source scripts/compile-jvm.sh
compile_jvm "$task_out/native" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/*.java system/assistant/broker/org/agentos/lab/*.kt \
 system/assistant/src/org/agentos/assistant/{ClawJobs,ClawIdentity}.java \
 system/ai/client/org/agentos/ai/NotebookSocialSource.java \
 tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java \
 system/assistant/tests/org/agentos/lab/RedditSearchProxyTest.java
"$JDK/bin/java" -cp "$task_out/native:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
 org.agentos.lab.RedditSearchProxyTest | tee "$task_out/result.txt"
