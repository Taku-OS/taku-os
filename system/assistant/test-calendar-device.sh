#!/bin/bash
# Requires an already deployed CalendarProvider APK. Does not replace the system broker.
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "$#" -ne 2 ] || [ "$2" != --allow-synthetic-calendar-writes ]; then
  echo 'Usage: test-calendar-device.sh SERIAL --allow-synthetic-calendar-writes' >&2; exit 2
fi
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_out="$PWD/out/calendar-device"
task_remote="/data/local/tmp/taku-calendar-acceptance-$$"
mkdir -p "$task_out/classes" "$task_out/dex"
"$JDK/bin/javac" --release 17 -cp "system/assistant/out/broker-classes:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/calendar/org/agentos/lab/CalendarToolTest.java \
 system/assistant/tests/calendar/org/agentos/lab/CalendarDeviceTest.java \
 system/assistant/tests/calendar/org/agentos/lab/CalendarBusDeviceTest.java
"$JDK/bin/jar" --create --file "$task_out/runner-classes.jar" -C "$task_out/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath system/assistant/out/broker-classes.jar \
 --output "$task_out/dex" "$task_out/runner-classes.jar"
"$JDK/bin/jar" --create --file "$task_out/runner.jar" -C "$task_out/dex" classes.dex
"$ADB" -s "$1" shell mkdir "$task_remote"
trap '"$ADB" -s "$1" shell rm -rf "$task_remote"' EXIT
"$ADB" -s "$1" push system/assistant/out/task-broker.jar "$task_out/runner.jar" "$task_remote/" >/dev/null
for test in CalendarBusDeviceTest; do
  "$ADB" -s "$1" shell "CLASSPATH=$task_remote/task-broker.jar:$task_remote/runner.jar app_process -Xmx128m -Djava.io.tmpdir=$task_remote /system/bin org.agentos.lab.$test"
done
"$ADB" -s "$1" shell "CLASSPATH=$task_remote/task-broker.jar:$task_remote/runner.jar app_process -Xmx128m /system/bin --nice-name=taku-calendar-acceptance org.agentos.lab.CalendarDeviceTest --allow-synthetic-calendar-writes"
