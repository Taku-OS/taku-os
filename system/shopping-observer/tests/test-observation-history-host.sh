#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/.."
task_out="$(mktemp -d)"
trap 'rm -rf "$task_out"' EXIT
history_json="$task_out/json-20240303.jar"
python3 -B ../../scripts/fetch-host-json.py "$history_json"
history_javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
history_java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$history_javac" --release 17 -cp "$history_json" -d "$task_out" \
  tests/history-host-stubs/android/content/*.java \
  tests/history-host-stubs/android/provider/Settings.java \
  tests/history-host-stubs/android/os/*.java \
  core/org/agentos/shopping/LivePage.java src/org/agentos/shopping/ObservationHistory.java \
  src/org/agentos/shopping/Preferences.java \
  tests/history-host/org/agentos/shopping/ObservationHistoryTest.java \
  tests/history-host/org/agentos/shopping/PreferencesTest.java
"$history_java" -cp "$task_out:$history_json" org.agentos.shopping.ObservationHistoryTest

"$history_java" -cp "$task_out:$history_json" org.agentos.shopping.PreferencesTest
