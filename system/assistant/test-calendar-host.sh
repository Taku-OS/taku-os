#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out=$(mktemp -d "${TMPDIR:-/tmp}/taku-calendar.XXXXXX")
trap 'rm -rf "$task_out"' EXIT
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/CalendarLogic.java \
 system/assistant/src/org/agentos/assistant/DiningCalendarSelection.java \
 system/assistant/tests/calendar/org/agentos/assistant/CalendarLogicTest.java
"$JDK/bin/java" -cp "$task_out/classes" org.agentos.assistant.CalendarLogicTest | tee "$task_out/result.txt"

task_json="$task_out/json.jar"
python3 - "$task_json" <<'JSON'
import hashlib,pathlib,sys
sys.path.insert(0, str(pathlib.Path('scripts').resolve()))
from download_retry import download
data=download('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar')
assert hashlib.sha256(data).hexdigest()=='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
pathlib.Path(sys.argv[1]).write_bytes(data)
JSON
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
 system/assistant/tests/calendar/org/agentos/assistant/CalendarInputTest.java \
 system/assistant/tests/calendar/org/agentos/lab/CalendarExternalWrite.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.CalendarInputTest | tee -a "$task_out/result.txt"

"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/{CalendarChangeTracker,CalendarChangeEvents,CalendarEventWindow}.java \
 system/assistant/tests/calendar/org/agentos/assistant/CalendarChangeEventsTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.assistant.CalendarChangeEventsTest
