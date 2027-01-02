#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-notifications.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Redaction/filtering/action semantics must compile with neither Android nor JSON.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/src/org/agentos/assistant/NotificationsLogic.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/UiConfirmationVouchers.java \
 system/assistant/src/org/agentos/assistant/NotificationAccessService.java \
 system/assistant/src/org/agentos/assistant/NotificationsStore.java \
 system/assistant/src/org/agentos/assistant/NotificationsProvider.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/notifications/org/agentos/assistant/NotificationsLogicTest.java \
 system/assistant/broker/org/agentos/lab/NotificationsBridge.java \
 system/assistant/broker/org/agentos/lab/NotificationListenerSetup.java \
 system/assistant/tests/notifications/org/agentos/lab/NotificationListenerSetupTest.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/notifications/org/agentos/lab/NotificationsBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.NotificationsLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.NotificationsBridgeTest
"$JDK/bin/java" -cp "$task_out/classes:$ANDROID_JAR" org.agentos.lab.NotificationListenerSetupTest "$task_out"
