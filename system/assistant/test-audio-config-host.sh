#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
out="$PWD/out/audio-config-host"
task_json="$(python3 scripts/pinned_json_jar.py)"
rm -rf "$out/classes" "$out/android-classes"
mkdir -p "$out/classes" "$out/android-classes"
# Android's org.json throws checked exceptions; the pinned host jar does not. Compile the bridge
# against android.jar alone first, as system/assistant/build.sh does, so a missing throws clause fails here.
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$out/android-classes" \
 system/assistant/broker/org/agentos/lab/AudioConfigBridge.java \
 system/assistant/broker/org/agentos/lab/AudioConfigFailure.java \
 system/assistant/tests/audio-config/org/agentos/lab/AudioConfigHostAdapters.java
"$JDK/bin/javac" --release 17 -cp "$task_json:$ANDROID_JAR" -d "$out/classes" \
 system/assistant/broker/org/agentos/lab/AudioConfigBridge.java \
 system/assistant/broker/org/agentos/lab/AudioConfigFailure.java \
 system/assistant/tests/audio-config/org/agentos/lab/*.java
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.AudioConfigSubscriptionTest
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.AudioConfigFieldWriteTest
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.LiveTalkSettingsTest
