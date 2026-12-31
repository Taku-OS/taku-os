#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
out="$PWD/out/audio-config-host"
task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-ime-replies-host.sh; fi
rm -rf "$out/classes"
mkdir -p "$out/classes"
"$JDK/bin/javac" --release 17 -cp "$task_json:$ANDROID_JAR" -d "$out/classes" \
 system/assistant/broker/org/agentos/lab/AudioConfigBridge.java \
 system/assistant/broker/org/agentos/lab/{AudioConfigFailure,LocalLiveEndpoint,PhoneNetwork,SkydiveHandshake,SkydivePrompt}.java \
 system/assistant/tests/audio-config/org/agentos/lab/*.java
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.AudioConfigSubscriptionTest
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.LiveTalkSettingsTest
