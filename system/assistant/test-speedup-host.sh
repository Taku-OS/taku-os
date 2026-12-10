#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
output=$(mktemp -d)
trap 'rm -rf "$output"' EXIT
python3 - "$output/json.jar" <<'PY'
import hashlib, pathlib, sys, urllib.request
with urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar', timeout=30) as r:
    data = r.read()
assert hashlib.sha256(data).hexdigest() == '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
pathlib.Path(sys.argv[1]).write_bytes(data)
PY
"$JDK/bin/javac" --release 17 -cp "$output/json.jar" -d "$output/classes" \
 system/assistant/broker/org/agentos/lab/ScreenScreenshotWindow.java \
 system/assistant/broker/org/agentos/lab/BuiltinMcpConfig.java \
 system/assistant/tests/org/agentos/lab/ScreenScreenshotWindowTest.java \
 system/assistant/tests/org/agentos/lab/BuiltinMcpConfigTest.java
for test in ScreenScreenshotWindowTest BuiltinMcpConfigTest; do
 "$JDK/bin/java" -cp "$output/classes:$output/json.jar" "org.agentos.lab.$test"
done
python3 - <<'PY'
import json, pathlib
root=pathlib.Path('system/assistant')
skill=(root/'assets/skills/taku-higgsfield/SKILL.md').read_text()
assert 'notLoggedIn' in skill and 'codex mcp login higgsfield' in skill
assert 'Do not silently switch' in skill and 'Cinema Studio' in skill
harness=json.loads((root/'res/raw/taku_harness.json').read_text())
assert 'observationState=fresh_frame' in json.dumps(harness)
native=(root/'broker/org/agentos/lab/PhoneNativeTools.java').read_text()
assert 'full (default)' in native and 'do not immediately call observe_background again' in native
print('Speedup instruction contracts: passed')
PY
