#!/bin/bash
# Host JVM regression test for RuntimeRegistry, TakuMcpBridge, and AcpAgentRuntime
# using a live loopback mock ACP JSON-RPC 2.0 server (zero external network calls).
set -euo pipefail
cd "$(dirname "$0")"
repo=../..
source "$repo/scripts/android-env.sh"
source "$repo/scripts/compile-jvm.sh"

JSON_JAR="$repo/out/jev-magpie-host/json-20240303.jar"
if [ ! -f "$JSON_JAR" ] && [ -f "$repo/out/ime-replies-host/json-20240303.jar" ]; then
    JSON_JAR="$repo/out/ime-replies-host/json-20240303.jar"
fi
if [ ! -f "$JSON_JAR" ]; then
    mkdir -p "$repo/out/jev-magpie-host"
    python3 - "$repo/out/jev-magpie-host/json-20240303.jar" <<'PY'
from pathlib import Path
import hashlib, sys, urllib.request
p = Path(sys.argv[1])
expected = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
with urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar', timeout=30) as r:
    data = r.read()
assert hashlib.sha256(data).hexdigest() == expected, 'Test-only org.json checksum mismatch'
p.write_bytes(data)
PY
    JSON_JAR="$repo/out/jev-magpie-host/json-20240303.jar"
fi

mkdir -p out
work=$(mktemp -d out/.multi-runtime-test.XXXXXXXX)
trap 'rm -rf "$work"' EXIT

[ -f out/broker-classes.jar ] || bash ./build.sh
compile_jvm "$work/classes" "$JSON_JAR:$ANDROID_JAR:out/broker-classes.jar" \
  broker/org/agentos/lab/AcpPrompt.kt \
  broker/org/agentos/lab/AgentRuntime.kt \
  broker/org/agentos/lab/RuntimeRegistry.kt \
  broker/org/agentos/lab/TakuMcpBridge.kt \
  broker/org/agentos/lab/AcpAgentRuntime.kt \
  tests/multi-runtime/MultiRuntimeHostTest.kt

"$JDK/bin/java" -cp "$work/classes:$JSON_JAR:out/broker-classes.jar:$KOTLIN_LIB/kotlin-stdlib.jar" \
  org.agentos.lab.MultiRuntimeHostTest "$@"
