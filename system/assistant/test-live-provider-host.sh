#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Host checks for Live Talk provider defaults and the MOSS-Live key view; no device or network key.
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
source ../../scripts/compile-jvm.sh
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT

rm -rf "$out/classes"; mkdir -p "$out/classes"
JSON_JAR=$(python3 "../../scripts/pinned_json_jar.py")
compile_jvm "$out/classes" "$ANDROID_JAR" broker/org/agentos/lab/*.java broker/org/agentos/lab/*.kt \
 src/org/agentos/assistant/{ClawJobs,ClawIdentity}.java \
 ../ai/client/org/agentos/ai/NotebookSocialSource.java ../../tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java \
 tests/live-provider/org/agentos/lab/LiveProviderDefaultsTest.java
# The pinned org.json jar precedes android.jar so JSON runs for real; Android classes stay unused stubs.
"$JDK/bin/java" -cp "$out/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" org.agentos.lab.LiveProviderDefaultsTest

# The real settings path (configureLiveTalk, provider choice, configureWake) against the audio-config host doubles.
rm -rf "$out/settings-classes"; mkdir -p "$out/settings-classes"
"$JDK/bin/javac" --release 17 -cp "$JSON_JAR:$ANDROID_JAR" -d "$out/settings-classes" \
 broker/org/agentos/lab/AudioConfigBridge.java broker/org/agentos/lab/AudioConfigFailure.java \
 tests/audio-config/org/agentos/lab/AudioConfigHostAdapters.java tests/audio-config/org/agentos/lab/LiveTalkSettingsTest.java \
 tests/audio-config/org/agentos/lab/WakeSettingsTest.java
"$JDK/bin/java" -cp "$out/settings-classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.LiveTalkSettingsTest
# Hey Taku's configureWake (each test JVM gets its own settings root).
"$JDK/bin/java" -cp "$out/settings-classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.WakeSettingsTest
