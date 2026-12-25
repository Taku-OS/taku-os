#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-photos.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Compile production against the public SDK before installing host POSIX adapters.
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/PhotosLogic.java \
 system/assistant/src/org/agentos/assistant/PhotosSource.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/PhotosStore.java \
 system/assistant/src/org/agentos/assistant/PhotoLibraryProvider.java \
 system/assistant/src/org/agentos/assistant/PhotoLibraryQuery.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/PhotosBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/photos/org/agentos/lab/PhotosBridgeTest.java
host_platform="$(uname -s | tr '[:upper:]' '[:lower:]')"
cc -shared -fPIC -I"$JDK/include" -I"$JDK/include/$host_platform" \
 system/assistant/tests/photos/posix.c -o "$task_out/libphotos-posix.so"
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/system/*.java \
 system/assistant/tests/photos/framework/android/os/ParcelFileDescriptor.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/org/agentos/assistant/PhotosLogicTest.java
"$JDK/bin/java" -Dtaku.photos.posix="$task_out/libphotos-posix.so" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.PhotosLogicTest "$task_out"
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.PhotosBridgeTest
# Compile the store against the real SDK above, then replace only the boundary at runtime.
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/{content,net,os,provider,util}/*.java \
 system/assistant/tests/photos/org/agentos/assistant/PhotosStoreTest.java
"$JDK/bin/java" -Dtaku.photos.posix="$task_out/libphotos-posix.so" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.PhotosStoreTest "$task_out"
