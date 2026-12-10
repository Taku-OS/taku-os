#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
task_out="$(mktemp -d)"
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json-20240303.jar"
python3 -B ../../scripts/fetch-host-json.py "$task_json"
task_javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
task_java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$task_javac" --release 17 -cp "$task_json" -d "$task_out" \
  ../proactivity/contract/org/agentos/proactivity/api/*.java \
  tests/reminder-host-stubs/android/content/Context.java tests/reminder-host-stubs/org/agentos/proactivity/api/ProactivityClient.java \
  src/org/agentos/shopping/ReminderConnection.java tests/reminder-host/org/agentos/shopping/ReminderAcceptanceTest.java
"$task_java" -cp "$task_out:$task_json" org.agentos.shopping.ReminderAcceptanceTest
