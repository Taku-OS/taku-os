#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/content-wellbeing-host"
task_json="${TAKU_TEST_JSON_JAR:-$task_out/json-20240303.jar}"
mkdir -p "$task_out/classes" "$(dirname "$task_json")"
python3 - "$task_json" <<'PY'
import hashlib,pathlib,sys,urllib.request
path=pathlib.Path(sys.argv[1])
digest='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest()!=digest:
    data=urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar',timeout=30).read()
    assert hashlib.sha256(data).hexdigest()==digest
    path.write_bytes(data)
PY
"$JDK/bin/javac" --release 17 -cp "$task_json:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/{WorkspaceAccess,SensitiveAppPolicy,AppBudgetStore,ContentWellbeingPolicy,ContentSignals,AppUsageWindow,AppUsageProbe}.java \
 system/assistant/src/org/agentos/assistant/{AppBudgetAccess,ContentBudgetManager,AppBudgetClock,AppBudgetNotification,AppBudgetService}.java \
 system/island/tests/host-shims/android/util/*.java system/island/src/com/android/systemui/taku/island/IslandPayload.java \
 system/assistant/tests/host/{AppBudgetNotificationTest,AppBudgetClockTest,AppBudgetAccessTest}.java \
 system/assistant/tests/org/agentos/lab/{AppUsageRecoveryTest,ContentSignalsTest,ContentWellbeingTest}.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.ContentSignalsTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.ContentWellbeingTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.AppBudgetNotificationTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.AppBudgetClockTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.AppUsageRecoveryTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.AppBudgetAccessTest
