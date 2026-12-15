#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."

java_bin=""
if [ -n "${JAVA_HOME:-}" ]; then
  java_bin="$JAVA_HOME/bin/"
fi
task_out=$(mktemp -d)
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json.jar"
PYTHONDONTWRITEBYTECODE=1 python3 scripts/fetch-host-json.py "$task_json"

broker=system/assistant/broker/org/agentos/lab
"${java_bin}javac" --release 17 -cp "$task_json" -d "$task_out" \
  "$broker/BoundedUtf8.java" \
  "$broker/PhoneNetwork.java" \
  "$broker/VideoUnderstandClient.java" \
  system/assistant/tests/org/agentos/lab/VideoUnderstandClientTest.java
"${java_bin}java" -cp "$task_out:$task_json" org.agentos.lab.VideoUnderstandClientTest
