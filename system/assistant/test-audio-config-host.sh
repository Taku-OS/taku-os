#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
out="$PWD/out/audio-config-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
mkdir -p "$(dirname "$task_json")"
# Same pinned jar and bounded, mirror-aware fetch as test-proactive-events-host.sh (CI caches it).
python3 - "$task_json" <<'PY'
import hashlib,pathlib,sys
sys.path.insert(0, str(pathlib.Path('scripts').resolve()))
from download_retry import download
path=pathlib.Path(sys.argv[1])
digest='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest()!=digest:
    data=download('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar')
    assert hashlib.sha256(data).hexdigest()==digest
    path.write_bytes(data)
PY
rm -rf "$out/classes" "$out/android-classes"
mkdir -p "$out/classes" "$out/android-classes"
# Android's org.json throws checked exceptions; the pinned host jar does not. Compile the bridge
# against android.jar alone first, as system/assistant/build.sh does, so a missing throws clause fails here.
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$out/android-classes" \
 system/assistant/broker/org/agentos/lab/AudioConfigBridge.java \
 system/assistant/broker/org/agentos/lab/AudioConfigFailure.java \
 system/assistant/tests/audio-config/org/agentos/lab/AudioConfigHostAdapters.java
"$JDK/bin/javac" --release 17 -cp "$task_json:$ANDROID_JAR" -d "$out/classes" \
 system/assistant/broker/org/agentos/lab/AudioConfigBridge.java \
 system/assistant/broker/org/agentos/lab/AudioConfigFailure.java \
 system/assistant/tests/audio-config/org/agentos/lab/*.java
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.AudioConfigSubscriptionTest
"$JDK/bin/java" -cp "$out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.AudioConfigFieldWriteTest
