#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Host checks for Live Talk provider defaults and the MOSS-Live key view; no device or network key.
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT

# The real ByokProviders key view and AudioConfigBridge default, with the audio-config host doubles
# for the rest of the broker (SystemAi, NativeBridge, MagpieSettings, ...).
rm -rf "$out/classes"; mkdir -p "$out/classes"
JSON_JAR=$(python3 "../../scripts/pinned_json_jar.py")
"$JDK/bin/javac" --release 17 -cp "$JSON_JAR:$ANDROID_JAR" -d "$out/classes" \
 broker/org/agentos/lab/ByokProviders.java broker/org/agentos/lab/AudioConfigBridge.java broker/org/agentos/lab/{AudioConfigFailure,LocalLiveEndpoint,PhoneNetwork,SkydiveHandshake,SkydivePrompt}.java \
 tests/audio-config/org/agentos/lab/AudioConfigHostAdapters.java tests/live-provider/org/agentos/lab/LiveProviderDefaultsTest.java
# The pinned org.json jar precedes android.jar so JSON runs for real; Android classes stay unused stubs.
"$JDK/bin/java" -cp "$out/classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.LiveProviderDefaultsTest

# The real settings path (configureLiveTalk, provider choice, configureWake) against the audio-config host doubles.
rm -rf "$out/settings-classes"; mkdir -p "$out/settings-classes"
"$JDK/bin/javac" --release 17 -cp "$JSON_JAR:$ANDROID_JAR" -d "$out/settings-classes" \
 broker/org/agentos/lab/AudioConfigBridge.java broker/org/agentos/lab/{AudioConfigFailure,LocalLiveEndpoint,PhoneNetwork,SkydiveHandshake,SkydivePrompt}.java \
 tests/audio-config/org/agentos/lab/AudioConfigHostAdapters.java tests/audio-config/org/agentos/lab/AudioConfigByokDouble.java \
 tests/audio-config/org/agentos/lab/LiveTalkSettingsTest.java \
 tests/audio-config/org/agentos/lab/WakeSettingsTest.java tests/audio-config/org/agentos/lab/LiveModelSettingsTest.java \
 tests/audio-config/org/agentos/lab/SkydiveHandshakeTest.java
"$JDK/bin/java" -cp "$out/settings-classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.LiveTalkSettingsTest
# Hey Taku's configureWake (each test JVM gets its own settings root).
"$JDK/bin/java" -cp "$out/settings-classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.WakeSettingsTest
# Skydive, Qwen Omni and the user's own model server: selection, addresses and what a snapshot shows.
"$JDK/bin/java" -cp "$out/settings-classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.LiveModelSettingsTest
# The Skydive handshake with the system's ChatGPT account, against a scripted service and Codex double.
"$JDK/bin/java" -cp "$out/settings-classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.SkydiveHandshakeTest
