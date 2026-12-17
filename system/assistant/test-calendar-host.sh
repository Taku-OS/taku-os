#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/calendar-host"
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/CalendarLogic.java \
 system/assistant/src/org/agentos/assistant/DiningCalendarSelection.java \
 system/assistant/tests/calendar/org/agentos/assistant/CalendarLogicTest.java
"$JDK/bin/java" -cp "$task_out/classes" org.agentos.assistant.CalendarLogicTest | tee "$task_out/result.txt"

task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_json" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/CalendarGoogleApi.java \
 system/assistant/src/org/agentos/assistant/CalendarJobs.java \
 system/assistant/tests/calendar/org/agentos/assistant/CalendarGoogleApiTest.java \
 system/assistant/tests/calendar/org/agentos/assistant/CalendarJobsTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.assistant.CalendarGoogleApiTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.assistant.CalendarJobsTest | tee -a "$task_out/result.txt"
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_json:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/CalendarOAuthStore.java \
 system/assistant/src/org/agentos/assistant/CalendarStore.java \
 system/assistant/tests/calendar/org/agentos/assistant/CalendarInputTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.CalendarInputTest | tee -a "$task_out/result.txt"
