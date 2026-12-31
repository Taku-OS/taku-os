#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh

task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-shortcut-engine.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json.jar"
python3 scripts/fetch-host-json.py "$task_json"

compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
  system/assistant/broker/org/agentos/lab/SessionRemovals.java \
  system/assistant/broker/org/agentos/lab/CleanupWork.java \
  system/assistant/broker/org/agentos/lab/BoundedCommand.java \
  system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
  system/assistant/broker/org/agentos/lab/WorkspaceAccess.java \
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
  system/ai/client/org/agentos/ai/NotebookSocialSource.java \
  system/assistant/broker/org/agentos/lab/SidekickActions.kt \
  system/assistant/broker/org/agentos/lab/ShortcutSidekick.kt \
  system/assistant/broker/org/agentos/lab/ShortcutEngine.kt \
  system/assistant/broker/org/agentos/lab/ShortcutNetGuard.kt \
  system/assistant/broker/org/agentos/lab/PhoneVault.kt \
  system/assistant/broker/org/agentos/lab/VaultSecretScrubber.kt \
  system/assistant/tests/vault/org/agentos/lab/VaultTransportHostAdapters.java \
  system/assistant/tests/shortcut-engine/org/agentos/lab/VaultPhoneHostAdapters.java \
  system/assistant/tests/shortcut-engine/org/agentos/lab/TaskBroker.java \
  system/action-recorder/src/org/taku/actionrecorder/SidekickFeedback.kt \
  system/action-recorder/src/org/taku/actionrecorder/OverlayWindows.kt \
  system/action-recorder/tests/android/view/SidekickCaptureTest.kt \
  system/assistant/src/org/agentos/assistant/SidekickDelivery.kt \
  system/assistant/tests/shortcut-engine/org/agentos/lab/SidekickTest.kt \
  system/assistant/tests/shortcut-engine/org/agentos/lab/ShortcutEngineTest.kt

"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$PWD/system/assistant/assets:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" \
  org.agentos.lab.ShortcutEngineTest | tee "$task_out/result.txt"
