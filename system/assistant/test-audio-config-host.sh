#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
task_json=$(python3 scripts/pinned_json_jar.py)
mkdir -p "$out/classes"
"$JDK/bin/javac" --release 17 -cp "$task_json:$ANDROID_JAR" -d "$out/classes" \
 system/assistant/broker/org/agentos/lab/AudioConfigBridge.java \
 system/assistant/broker/org/agentos/lab/AudioConfigFailure.java \
 system/assistant/tests/audio-config/android/{os,content/pm}/*.java \
 system/assistant/tests/audio-config/org/agentos/lab/*.java
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.AudioConfigSubscriptionTest
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.LiveTalkSettingsTest
