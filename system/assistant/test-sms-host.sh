#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-sms.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# The OTP boundary, body validation and thread/filter/page semantics compile without Android/JSON.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/src/org/agentos/assistant/SmsLogic.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/UiConfirmationVouchers.java \
 system/assistant/src/org/agentos/assistant/SmsMmsPdu.java \
 system/assistant/src/org/agentos/assistant/SmsMmsAttachment.java \
 system/assistant/src/org/agentos/assistant/MmsPduProvider.java \
 system/assistant/src/org/agentos/assistant/SmsStore.java \
 system/assistant/src/org/agentos/assistant/SmsProvider.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/sms/org/agentos/assistant/SmsLogicTest.java \
 system/assistant/tests/sms/org/agentos/assistant/SmsStoreTest.java \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/tests/sms/org/agentos/assistant/SmsMmsPduTest.java \
 system/assistant/broker/org/agentos/lab/SmsBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/sms/org/agentos/lab/SmsBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.SmsLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.SmsStoreTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.SmsBridgeTest

"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.SmsMmsPduTest

# Real attachment reader with a host MediaStore and header decoder boundary.
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/content/{ContentValues,ContentUris}.java \
 system/assistant/tests/photos/framework/android/net/Uri.java \
 system/assistant/tests/camera/framework/android/{content,graphics,provider}/*.java \
 system/assistant/tests/sms/org/agentos/assistant/SmsMmsAttachmentTest.java
"$JDK/bin/java" -Djava.awt.headless=true -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.SmsMmsAttachmentTest
