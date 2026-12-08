#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh

task_out="$PWD/out/shortcut-engine-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then
  bash system/assistant/test-confirmation-host.sh
fi

rm -rf "$task_out"
mkdir -p "$task_out/classes"

compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
  system/assistant/broker/org/agentos/lab/SessionRemovals.java \
  system/assistant/broker/org/agentos/lab/CleanupWork.java \
  system/assistant/broker/org/agentos/lab/BoundedCommand.java \
  system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
  system/assistant/broker/org/agentos/lab/WorkspacePolicy.java \
  system/assistant/broker/org/agentos/lab/PhoneTasks.java \
  system/assistant/broker/org/agentos/lab/PhoneSubAgents.java \
  system/assistant/broker/org/agentos/lab/PhoneExecutionScreens.java \
  system/assistant/broker/org/agentos/lab/DedicatedScreens.java \
  system/assistant/broker/org/agentos/lab/PhoneTextInput.java \
  system/assistant/broker/org/agentos/lab/ShortcutJson.kt \
  system/assistant/broker/org/agentos/lab/ShortcutDefinition.kt \
  system/assistant/broker/org/agentos/lab/ShortcutFlow.kt \
  system/assistant/broker/org/agentos/lab/ShortcutRegex.kt \
  system/assistant/broker/org/agentos/lab/ShortcutMatcher.kt \
  system/assistant/broker/org/agentos/lab/AndroidUiAccess.kt \
  system/assistant/broker/org/agentos/lab/ShortcutStore.kt \
  system/assistant/broker/org/agentos/lab/ShortcutEngine.kt \
  system/assistant/tests/shortcut-engine/org/agentos/lab/TaskBroker.java \
  system/assistant/tests/shortcut-engine/org/agentos/lab/ShortcutEngineTest.kt

"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" \
  org.agentos.lab.ShortcutEngineTest | tee "$task_out/result.txt"
