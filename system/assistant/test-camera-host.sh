#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-camera.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Lens/torch selection and orientation must have no Android/JSON dependencies.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/CameraLogic.java \
 system/assistant/tests/camera/org/agentos/assistant/CameraLogicTest.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/{CameraBridge,NativeProviderCall}.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/camera/org/agentos/lab/CameraBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes" org.agentos.assistant.CameraLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar" org.agentos.lab.CameraBridgeTest
# Compile the actual Android boundary too; use only local resource IDs for the host build.
printf '%s\n' 'package org.agentos.assistant; final class R { static final class drawable { static final int taku_ic_camera=1; } static final class color { static final int taku_brand=2; } }' > "$task_out/R.java"
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 "$task_out/R.java" \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/src/org/agentos/assistant/UiConfirmationVouchers.java \
 system/assistant/src/org/agentos/assistant/{NativeAppAccess,NativeProviderJobs,CameraStore,CameraProvider,CameraPhotoCapture,CameraVideoCapture,CameraCaptureService}.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/content/{ContentValues,ContentUris}.java \
 system/assistant/tests/photos/framework/android/net/Uri.java \
 system/assistant/tests/camera/framework/android/{content,graphics,os,provider,util,media}/*.java \
 system/assistant/tests/camera/org/agentos/assistant/CameraStoreTest.java \
 system/assistant/tests/camera/org/agentos/assistant/CameraVideoStoreTest.java
"$JDK/bin/java" -Djava.awt.headless=true -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.CameraStoreTest

"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.CameraVideoStoreTest "$task_out"
