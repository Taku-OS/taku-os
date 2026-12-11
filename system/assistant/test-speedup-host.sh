#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
output=$(mktemp -d)
trap 'rm -rf "$output"' EXIT
python3 scripts/fetch-host-json.py "$output/json.jar"
"$JDK/bin/javac" --release 17 -cp "$output/json.jar" -d "$output/classes" \
 system/assistant/broker/org/agentos/lab/ScreenScreenshotWindow.java \
 system/assistant/broker/org/agentos/lab/BuiltinMcpConfig.java \
 system/assistant/tests/org/agentos/lab/ScreenScreenshotWindowTest.java \
 system/assistant/tests/org/agentos/lab/BuiltinMcpConfigTest.java
for test in ScreenScreenshotWindowTest BuiltinMcpConfigTest; do
 "$JDK/bin/java" -cp "$output/classes:$output/json.jar" "org.agentos.lab.$test"
done
python3 - <<'PY'
import json, pathlib, subprocess
root=pathlib.Path('system/assistant')
skill=(root/'assets/skills/taku-higgsfield/SKILL.md').read_text()
assert 'notLoggedIn' in skill and 'codex mcp login higgsfield' in skill
assert 'Do not silently switch' in skill and 'Cinema Studio' in skill
harness=json.loads((root/'res/raw/taku_harness.json').read_text())
assert 'observationState=fresh_frame' in json.dumps(harness)
native=(root/'broker/org/agentos/lab/PhoneNativeTools.java').read_text()
assert 'full (default)' in native and 'do not immediately call observe_background again' in native
assert 'Never grant an Android' in native and 'runtime permission, Allow all photos, or special access' in native
assert 'picker/upload/permission' not in native
assert 'call hand_over_screen immediately' in json.dumps(harness)
photo=(root/'assets/skills/taku-higgsfield/photo.sh').read_text()
assert "--proto '=https'" in photo and '--max-redirs 0' in photo
assert 'https://upload.higgsfield.ai/*' in photo and '/data/local/agentos/work/candidate-' not in skill
assert photo.index('rm -- "$staged"') < photo.index('content read ')
assert 'photo.sh preview' in skill and 'photo.sh upload' in skill
helper = root/'assets/skills/taku-higgsfield/photo.sh'
for url in (
    'http://upload.higgsfield.ai/object',
    'https://upload.higgsfield.ai.invalid/object',
    'https://upload.higgsfield.ai@untrusted.invalid/object',
    'https://upload.higgsfield.ai:8443/object',
):
    outcome = subprocess.run(['bash', helper, 'upload', '0', '1', '5', 'image/png'],
                             input=url+'\n', text=True, capture_output=True, timeout=5)
    assert outcome.returncode != 0 and outcome.stderr.strip() == 'HIGGSFIELD_UPLOAD_HOST_UNRECOGNIZED'
print('Speedup instruction and upload destination contracts: passed')
PY
