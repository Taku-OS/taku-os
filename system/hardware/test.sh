#!/bin/bash
# Host checks for the hardware broker: plain JDK 17 plus the pinned org.json jar; no Android SDK or device.
set -euo pipefail
cd "$(dirname "$0")/../.."
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}"
out=system/hardware/out/tests
rm -rf "$out" && mkdir -p "$out/core" "$out/broker"
json=out/ime-replies-host/json-20240303.jar
mkdir -p "$(dirname "$json")"
python3 - "$json" <<'PY'
import hashlib, pathlib, sys, urllib.request
p = pathlib.Path(sys.argv[1])
digest = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest() != digest:
    b = urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar', timeout=30).read()
    assert hashlib.sha256(b).hexdigest() == digest
    p.write_bytes(b)
PY
"${JAVA_BIN}javac" -Xlint:all -Werror --release 17 -d "$out/core" system/hardware/src/org/agentos/hardware/*.java system/hardware/tests/HardwareSpikeTest.java
"${JAVA_BIN}java" -cp "$out/core" org.agentos.hardware.HardwareSpikeTest
# The production broker against scripted Android stand-ins (tests/host/stubs).
"${JAVA_BIN}javac" -Xlint:all,-serial -Werror --release 17 -cp "$json" -d "$out/broker" \
    $(find system/hardware/tests/host -name '*.java') system/hardware/src/org/agentos/hardware/*.java \
    system/hardware/android/org/agentos/hardware/HardwareBroker.java
"${JAVA_BIN}java" -cp "$out/broker:$json" org.agentos.hardware.BrokerLifecycleTest
python3 tests/hardware-sepolicy-draft.test.py
