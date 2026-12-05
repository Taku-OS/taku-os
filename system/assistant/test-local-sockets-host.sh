#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
task_out="$PWD/out/local-sockets-host"
task_fixture="system/assistant/tests/local-sockets"
task_javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
task_java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
mkdir -p "$task_out/classes" "$task_out/state"
task_json="$task_out/json-20240303.jar"
python3 - "$task_json" <<'PY'
import hashlib, os, pathlib, sys, urllib.request
path = pathlib.Path(sys.argv[1])
expected = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
source = pathlib.Path(os.environ.get('TAKU_TEST_JSON_JAR', str(path)))
if source.is_file() and hashlib.sha256(source.read_bytes()).hexdigest() == expected:
    data = source.read_bytes()
else:
    data = urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar', timeout=30).read()
if hashlib.sha256(data).hexdigest() != expected:
    raise RuntimeError('Test-only org.json checksum mismatch')
path.write_bytes(data)
PY
"$task_javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 "$task_fixture"/android/net/*.java "$task_fixture"/android/system/*.java \
 "$task_fixture"/android/content/*.java \
 "$task_fixture"/android/content/pm/*.java "$task_fixture"/android/app/*.java \
 "$task_fixture"/org/agentos/lab/*.java "$task_fixture"/org/agentos/assistant/*.java \
 system/assistant/broker/org/agentos/lab/AccountBridge.java \
 system/assistant/broker/org/agentos/lab/AudioConfigBridge.java \
 system/assistant/broker/org/agentos/lab/AudioConfigFailure.java \
 system/assistant/src/org/agentos/assistant/TakuAccountTokenServer.java
for test in org.agentos.lab.AccountBridgeSocketTest org.agentos.lab.AudioConfigBridgeSocketTest \
 org.agentos.assistant.AccountTokenSocketTest; do
 "$task_java" -Dsocket.test.root="$task_out/state" -cp "$task_out/classes:$task_json" "$test"
done
