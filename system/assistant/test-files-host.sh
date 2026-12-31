#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-files.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Pure semantics compile independently; the provider and store use the real SDK.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" system/assistant/src/org/agentos/assistant/FilesLogic.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
 system/assistant/src/org/agentos/assistant/FilesStore.java \
 system/assistant/src/org/agentos/assistant/FilesSnapshotBudget.java \
 system/assistant/src/org/agentos/assistant/FilesProvider.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/files/org/agentos/assistant/FilesSnapshotBudgetTest.java \
 system/assistant/tests/files/org/agentos/assistant/FilesLogicTest.java \
 system/assistant/tests/files/org/agentos/assistant/FilesStoreTest.java \
 system/assistant/tests/files/org/agentos/assistant/FilesOperationsTest.java \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/FilesBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/files/org/agentos/lab/FilesBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.FilesLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.FilesSnapshotBudgetTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.FilesStoreTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.FilesOperationsTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.FilesBridgeTest
# Replace only Android resolver value types at runtime, after the real-SDK compilation above.
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/content/{ContentUris,ContentValues}.java \
 system/assistant/tests/photos/framework/android/{net/Uri,os/Bundle}.java \
 system/assistant/tests/files/framework/android/{content/ContentResolver,provider/MediaStore,webkit/MimeTypeMap}.java \
 system/assistant/tests/files/org/agentos/assistant/FilesDeviceTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.FilesDeviceTest
