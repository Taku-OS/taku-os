#!/bin/bash
# Pure notification state/lifecycle contract; isolated and safe to run alongside other checks.
set -euo pipefail
cd "$(dirname "$0")/../.."
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}"
task_out=$(mktemp -d)
trap 'rm -rf "$task_out"' EXIT
PYTHONDONTWRITEBYTECODE=1 python3 scripts/fetch-host-json.py "$task_out/json.jar"
"${java_bin}javac" --release 17 -cp "$task_out/json.jar" -d "$task_out" \
  system/assistant/src/org/agentos/assistant/TaskNotificationPolicy.java \
  system/assistant/src/org/agentos/assistant/TaskNotificationDispatch.java \
  system/assistant/tests/org/agentos/assistant/TaskNotificationPolicyTest.java \
  system/assistant/tests/org/agentos/assistant/TaskNotificationDispatchTest.java
"${java_bin}java" -cp "$task_out:$task_out/json.jar" org.agentos.assistant.TaskNotificationPolicyTest
"${java_bin}java" -cp "$task_out:$task_out/json.jar" org.agentos.assistant.TaskNotificationDispatchTest
