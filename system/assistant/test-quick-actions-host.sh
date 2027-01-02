#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-quick-actions.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/design/WallpaperDecode.java \
 system/assistant/tests/quick-actions/org/agentos/agent/home/design/WallpaperDecodeTest.java \
 system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
 system/assistant/src/org/agentos/assistant/QuickActionsLogic.java
"$JDK/bin/java" -cp "$task_out/classes" org.agentos.agent.home.design.WallpaperDecodeTest
printf '%s\n' 'package org.agentos.assistant; final class R { static final class drawable { static final int taku_ic_camera=1; } static final class color { static final int taku_brand=2; } }' > "$task_out/R.java"
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$ANDROID_JAR" -d "$task_out/classes" \
 "$task_out/R.java" \
 system/assistant/broker/org/agentos/lab/{SensitiveActionConfirmation,SmsConfirmation}.java \
 system/assistant/src/org/agentos/assistant/{NativeProviderJobs,QuickActionsStore,QuickActionsProvider,QuickActionsMedia,ScreenRecordIndicatorService,NativeAppAccess,UiConfirmationVouchers}.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/quick-actions/org/agentos/assistant/NativeClient.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/quick-actions/org/agentos/assistant/QuickActionsLogicTest.java \
 system/assistant/broker/org/agentos/lab/{NativeProviderCall,QuickActionsBridge,QuickActionsCapture,OffDevicePolicy}.java \
 system/assistant/tests/quick-actions/org/agentos/lab/{QuickActionsBridgeTest,QuickActionsCaptureTest}.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.QuickActionsLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.QuickActionsBridgeTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.QuickActionsCaptureTest "$task_out"
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/content/{ContentValues,ContentUris}.java \
 system/assistant/tests/photos/framework/android/net/Uri.java \
 system/assistant/tests/camera/framework/android/{graphics/BitmapFactory,util/Log}.java \
 system/assistant/tests/quick-actions/framework/android/{content,app,os,provider,media}/*.java \
 system/assistant/tests/quick-actions/org/agentos/assistant/QuickActionsStoreTest.java
"$JDK/bin/java" -Djava.awt.headless=true -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.QuickActionsStoreTest "$task_out"
