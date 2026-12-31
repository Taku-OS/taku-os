#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-apps.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/AppsLogic.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/{SensitiveActionConfirmation,SmsConfirmation,WorkspaceAccess,SensitiveAppPolicy}.java \
 system/assistant/src/org/agentos/assistant/{AppsStore,AppsPermissions,AppsProvider,NativeAppAccess,AppPermissionCatalog,AppPermissionProvider,UiConfirmationVouchers}.java \
 system/assistant/tests/apps/org/agentos/assistant/NativeClient.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/apps/org/agentos/assistant/AppsLogicTest.java \
 system/assistant/broker/org/agentos/lab/{AppsBridge,OffDevicePolicy}.java \
 system/assistant/tests/apps/org/agentos/lab/AppsBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.AppsLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.AppsBridgeTest
