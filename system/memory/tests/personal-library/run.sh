#!/bin/bash
# Install the unified Memory app and build Assistant before this offline test.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
serial=${1:?specify an isolated emulator}
[[ "$serial" = emulator-* && "$("$ADB" -s "$serial" shell getprop ro.hardware | tr -d '\r')" = ranchu ]]
out=$(mktemp -d)
remote=/data/local/tmp/taku-library-${out##*/}
cleanup_library_test() {
  "$ADB" -s "$serial" shell rm -rf "$remote"
  rm -rf "$out"
}
trap cleanup_library_test EXIT
mkdir -p "$out/classes"
broker=system/assistant/out
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:$broker/broker-classes.jar" -d "$out/classes" system/memory/tests/personal-library/LibraryProbe.java
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath "$broker/broker-classes.jar" --output "$out/library-probe.jar" "$out/classes/org/agentos/lab/LibraryProbe.class"
"$ADB" -s "$serial" shell mkdir "$remote"
"$ADB" -s "$serial" push "$out/library-probe.jar" "$broker/task-broker.jar" "$remote/"
"$ADB" -s "$serial" shell "chmod 444 $remote/*.jar && CLASSPATH=$remote/library-probe.jar:$remote/task-broker.jar app_process /system/bin org.agentos.lab.LibraryProbe"
