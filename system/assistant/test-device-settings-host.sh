#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-device-settings.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Sound/ringer tests use fake sources only: no device audio, vibration or settings mutations.
# Settings validation compiles without Android or JSON; the provider compiles against the real SDK.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" system/assistant/src/org/agentos/assistant/DeviceSettingsLogic.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/DeviceSettingsStore.java \
 system/assistant/src/org/agentos/assistant/DeviceSettingsProvider.java \
 system/assistant/broker/org/agentos/lab/PhoneLocationProbe.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/device-settings/org/agentos/assistant/DeviceSettingsLogicTest.java \
 system/assistant/tests/device-settings/org/agentos/assistant/DeviceSettingsStoreTest.java \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/DeviceSettingsBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/device-settings/org/agentos/lab/DeviceSettingsBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.DeviceSettingsLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.DeviceSettingsStoreTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.DeviceSettingsBridgeTest
