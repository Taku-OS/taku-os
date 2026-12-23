#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/harness-environment-host"
task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-ime-replies-host.sh; fi
rm -rf "$task_out"
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/HarnessEnvironment.java \
 system/assistant/broker/org/agentos/lab/HarnessTime.java \
 system/assistant/tests/harness-environment/android/os/Process.java \
 system/assistant/tests/harness-environment/android/util/Log.java \
 system/assistant/tests/harness-environment/org/agentos/lab/HarnessEnvironmentDoubles.java \
 system/assistant/tests/harness-environment/org/agentos/lab/HarnessEnvironmentTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.lab.HarnessEnvironmentTest
