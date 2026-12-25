#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-weather.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -cp "$task_out/json.jar" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/WeatherBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/weather/org/agentos/lab/WeatherBridgeTest.java
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_out/json.jar" org.agentos.lab.WeatherBridgeTest
"$JDK/bin/javac" --release 17 -cp "$task_out/json.jar" -d "$task_out/classes" \
 system/desktop-widgets/weather/src/org/taku/weather/{WeatherHttp,RefreshQueue,RequestInterval}.java \
 system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
 system/assistant/tests/weather/org/taku/weather/WeatherJobsTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar" org.taku.weather.WeatherJobsTest
