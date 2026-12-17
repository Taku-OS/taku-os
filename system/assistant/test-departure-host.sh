#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh
task_out=$(mktemp -d "${TMPDIR:-/tmp}/taku-departure.XXXXXX")
trap 'rm -rf "$task_out"' EXIT
python3 - "$task_out/json.jar" <<'PY'
import hashlib,pathlib,sys
sys.path.insert(0,str(pathlib.Path('scripts').resolve()))
from download_retry import download
data=download('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar')
assert hashlib.sha256(data).hexdigest()=='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
pathlib.Path(sys.argv[1]).write_bytes(data)
PY
mkdir "$task_out/classes"
"$KOTLINC" -jvm-target 17 -classpath "$task_out/json.jar" -d "$task_out/classes" \
 system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/feed/FeedCard.kt
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/{CalendarChangeTracker,RouteEstimateProvider,DeparturePlanner,DepartureSchedulePolicy,DepartureRouteEstimator,DepartureCard}.java \
 system/assistant/tests/calendar/org/agentos/assistant/DepartureTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.DepartureTest
