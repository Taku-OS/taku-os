#!/usr/bin/env bash
# Host-only test for LiveCallRepository (Spec B 2.8). Runs in an isolated temp dir.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
source "$ROOT/scripts/android-env.sh"
source "$ROOT/scripts/compile-jvm.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/taku-live-calls-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
JSON_JAR="${TAKU_TEST_JSON_JAR:-}"
if [ -z "$JSON_JAR" ] || [ ! -f "$JSON_JAR" ]; then
  for candidate in \
    "$ROOT/out/island-host-tests/json-20240303.jar" \
    "$ROOT/out/live-talk-tests/json-20240303.jar" \
    "$ROOT/out/ime-replies-host/json-20240303.jar"; do
    if [ -f "$candidate" ]; then JSON_JAR="$candidate"; break; fi
  done
fi
if [ -z "$JSON_JAR" ] || [ ! -f "$JSON_JAR" ]; then
  JSON_JAR="$TMP/json-20240303.jar"
  python3 - "$JSON_JAR" <<'PY'
import hashlib, pathlib, sys, urllib.request
p = pathlib.Path(sys.argv[1])
b = urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar', timeout=30).read()
assert hashlib.sha256(b).hexdigest() == '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
p.write_bytes(b)
PY
fi
mkdir -p "$TMP/classes"
compile_jvm "$TMP/classes" "$JSON_JAR" \
  "$ROOT/system/assistant/src/org/agentos/assistant/LiveCallRepository.kt" \
  "$ROOT/system/assistant/tests/live-calls/LiveCallRepositoryTest.kt"
"$JDK/bin/java" -cp "$TMP/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
  org.agentos.assistant.LiveCallRepositoryTestKt
