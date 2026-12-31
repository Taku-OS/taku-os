#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-recorder.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Scope, ordering and filename handling must have no Android/JSON dependencies.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/RecorderLogic.java \
 system/assistant/tests/recorder/org/agentos/assistant/RecorderLogicTest.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/RecorderBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/recorder/org/agentos/lab/RecorderBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes" org.agentos.assistant.RecorderLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar" org.agentos.lab.RecorderBridgeTest
# Compile production provider/store against the SDK; replace only external boundaries at runtime.
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/src/org/agentos/assistant/UiConfirmationVouchers.java \
 system/assistant/src/org/agentos/assistant/MediaPlaybackQuery.java \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/RecorderSessions.java \
 system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
 system/assistant/src/org/agentos/assistant/RecorderStore.java \
 system/assistant/src/org/agentos/assistant/RecorderProvider.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/recorder/org/agentos/assistant/RecorderCaptureTestDoubles.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/content/{ContentValues,ContentUris}.java \
 system/assistant/tests/photos/framework/android/{net/Uri,os/Bundle,util/Log}.java \
 system/assistant/tests/recorder/framework/android/{content,media,os,provider}/*.java \
 system/assistant/tests/recorder/org/agentos/assistant/RecorderStoreTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.RecorderStoreTest "$task_out"
