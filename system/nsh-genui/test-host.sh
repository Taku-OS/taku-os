#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Host checks of the on-device GenUI module: compiles all of it against the pinned NSH runtime and runs
# its host tests. With NSH_CLI set it also type checks and runs taku-ui and every TSX project.
#   NSH_EMBED_ZIP  nsh-embed-android.zip, if not at the path in image/runtime-assets.lock.json
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
module=system/nsh-genui
python3 -B "$module/tests/test_contract.py"

JSON_JAR="${TAKU_TEST_JSON_JAR:-$PWD/out/connectors-host/json-20240303.jar}"
[ -f "$JSON_JAR" ] || { echo "Missing org.json at $JSON_JAR: run system/assistant/test-connectors-host.sh or set TAKU_TEST_JSON_JAR." >&2; exit 1; }
work="$(mktemp -d "${TMPDIR:-/tmp}/taku-nsh-genui.XXXXXX")"
trap 'rm -rf "$work"' EXIT
python3 - "$work" "${NSH_EMBED_ZIP:-}" <<'PY'
import hashlib, io, json, sys, zipfile
from pathlib import Path
work, given = Path(sys.argv[1]), sys.argv[2]
def pins(value):
    if isinstance(value, dict):
        if str(value.get('path', '')).endswith('/nsh-embed-android.zip'):
            yield value
        value = list(value.values())
    if isinstance(value, list):
        for item in value:
            yield from pins(item)
pin, = pins(json.loads(Path('image/runtime-assets.lock.json').read_text()))
archive = Path(given or pin['path'])
if not archive.is_file():
    sys.exit('Missing %s: download %s or set NSH_EMBED_ZIP.' % (archive, pin['url']))
digest = hashlib.sha256()
with archive.open('rb') as stream:
    for block in iter(lambda: stream.read(1 << 20), b''):
        digest.update(block)
if digest.hexdigest() != pin['sha256']:
    sys.exit('%s is not the pinned archive (%s)' % (archive, digest.hexdigest()))
with zipfile.ZipFile(archive) as outer:
    name, = [n for n in outer.namelist() if n.endswith('nsh.aar')]
    with zipfile.ZipFile(io.BytesIO(outer.read(name))) as aar:
        (work / 'nsh.jar').write_bytes(aar.read('classes.jar'))
print('nsh.aar matches image/runtime-assets.lock.json')
PY
compile_jvm "$work/classes" "$ANDROID_JAR:$work/nsh.jar" \
  "$module"/src/org/agentos/nshgenui/*.kt "$module"/src/org/agentos/nshgenui/activation/*.kt \
  system/agent-app/contract/genui/org/agentos/genui/*.kt
"$JDK/bin/javac" --release 17 -cp "$JSON_JAR:$work/classes:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$work/tests" $(find "$module/tests/host" -name '*.java')
for test in CompiledArtifactsTest CompilerQuotasTest ProjectAssetsTest FirstFrameTest ContentHeightTest ContentWidthTest JsxSourceNormalizerTest TakuUiPropValidatorTest CardStatesTest MountedProjectsTest DisplacedTest; do
  "$JDK/bin/java" -cp "$work/tests:$work/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" "org.agentos.nshgenui.$test"
done
# The first frame and the height are told by classes of the runtime that are not public API.
"$JDK/bin/jar" tf "$work/nsh.jar" > "$work/runtime-classes"
painted=$(sed -n 's/.*PAINTED = setOf(\(.*\))$/\1/p' "$module/src/org/agentos/nshgenui/FirstFrameEvidence.kt" | tr -d '" ' | tr ',.' '\n/')
measured=$(sed -n 's/.*const val [A-Z]* = "\(.*\)"$/\1/p' "$module/src/org/agentos/nshgenui/ContentHeight.kt" | tr '.' '/')
[ -n "$painted" ] && [ "$(wc -w <<< "$measured")" -eq 2 ]
for name in $painted $measured; do grep -qx "$name.class" "$work/runtime-classes" || { echo "The pinned NSH runtime has no $name" >&2; exit 1; }; done
# So is what tells that a view goes with the finger.
touch_event=$(sed -n 's/.*TOUCH_EVENT = \([0-9]*\)$/\1/p' "$module/src/org/agentos/nshgenui/FingerFollowers.kt")
"$JDK/bin/javap" -p -c -cp "$work/nsh.jar" com.longbridge.nsh.Box com.longbridge.nsh.TouchTracker > "$work/touches"
grep -qx '  long events;' "$work/touches" && grep -A1 "bipush  *$touch_event\$" "$work/touches" | grep -q 'Mounter.wants:(II)Z' \
  || { echo "The pinned NSH runtime does not tell of touches by event ${touch_event:-?} of its Box" >&2; exit 1; }
if [ -n "${NSH_CLI:-}" ]; then python3 -B "$module/tests/check-tsx.py"; fi
