#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-photos.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Both the media semantics and source file boundary compile without Android or JSON.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/PhotosLogic.java \
 system/assistant/src/org/agentos/assistant/PhotosSource.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/PhotosStore.java \
 system/assistant/src/org/agentos/assistant/PhotoLibraryProvider.java \
 system/assistant/src/org/agentos/assistant/PhotoLibraryQuery.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/photos/org/agentos/assistant/PhotosLogicTest.java \
 system/assistant/broker/org/agentos/lab/PhotosBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/photos/org/agentos/lab/PhotosBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.PhotosLogicTest "$task_out"
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.PhotosBridgeTest
# Compile the store against the real SDK above, then replace only the boundary at runtime.
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/{content,net,os,provider,util}/*.java \
 system/assistant/tests/photos/org/agentos/assistant/PhotosStoreTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.PhotosStoreTest "$task_out"
