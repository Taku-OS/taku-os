#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/mail-host"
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
sources=(
  system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java
  system/assistant/src/org/agentos/assistant/MailSignalExtractor.java
  system/assistant/src/org/agentos/assistant/MailOperations.java
  system/assistant/tests/mail/org/agentos/assistant/MailTest.java
)
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$task_out/classes" "${sources[@]}"
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.assistant.MailTest
