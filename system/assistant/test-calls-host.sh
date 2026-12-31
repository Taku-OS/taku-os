#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-calls.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Compile the pure call semantics with no Android or JSON classpath at all.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" system/assistant/src/org/agentos/assistant/CallsLogic.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/src/org/agentos/assistant/UiConfirmationVouchers.java \
 system/assistant/src/org/agentos/assistant/CallsStore.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/calls/org/agentos/assistant/CallsLogicTest.java \
 system/assistant/broker/org/agentos/lab/CallsBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/calls/org/agentos/lab/CallsBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.CallsLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.CallsBridgeTest

"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/calls/framework/android/{content,net,telephony,telecom}/*.java \
 system/assistant/tests/photos/framework/android/os/Bundle.java \
 system/assistant/tests/calls/org/agentos/assistant/CallsStoreTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.CallsStoreTest
