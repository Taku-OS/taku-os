#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-media.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Library/session semantics must compile without Android or JSON.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/MediaPlaybackLogic.java \
 system/assistant/tests/media/org/agentos/assistant/MediaPlaybackLogicTest.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/MediaPlaybackQuery.java \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/MediaPlaybackStore.java \
 system/assistant/src/org/agentos/assistant/MediaPlaybackProvider.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/media/org/agentos/assistant/MediaTestDoubles.java \
 system/assistant/broker/org/agentos/lab/MediaBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/media/org/agentos/lab/MediaBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes" org.agentos.assistant.MediaPlaybackLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.MediaBridgeTest
# Substitute only Android resolver/cursor boundaries after compiling the SDK-facing store.
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/photos/framework/android/content/{ContentValues,ContentUris}.java \
 system/assistant/tests/photos/framework/android/{net/Uri,os/Bundle}.java \
 system/assistant/tests/recorder/framework/android/{content,os,provider}/*.java \
 system/assistant/tests/media/org/agentos/assistant/MediaPlaybackStoreTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.MediaPlaybackStoreTest
