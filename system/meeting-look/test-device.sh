#!/bin/bash
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
# Actual native Activity/API validation, emulator only, no camera/model/meeting join.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
source scripts/android-env.sh
SERIAL="${TAKU_TEST_EMULATOR:-emulator-5580}"
[[ "$SERIAL" == emulator-* ]] || { echo 'An isolated emulator is required.' >&2; exit 2; }
test -f "${TAKU_TRYON_KEYSTORE:?Use the same development keystore as the installed candidate.}"
OUT="$ROOT/out/meeting-look-emulator/probe"
mkdir -p "$OUT/classes" "$OUT/dex"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$OUT/classes" system/meeting-look/tests/device/MeetingLookInstrumentation.java
"$JDK/bin/jar" --create --file "$OUT/classes.jar" -C "$OUT/classes" .
"$TOOLS/d8" --min-api 33 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/classes.jar"
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest system/meeting-look/tests/device/AndroidManifest.xml -o "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
"$TOOLS/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$TOOLS/apksigner" sign --ks "$TAKU_TRYON_KEYSTORE" --ks-key-alias "${TAKU_TRYON_KEY_ALIAS:-tryon-development}" --ks-pass "${TAKU_TRYON_KEYSTORE_PASS_SPEC:-pass:android}" --out "$OUT/meeting-look-tests.apk" "$OUT/aligned.apk"
"$ADB" -s "$SERIAL" install --no-incremental -r "$OUT/meeting-look-tests.apk"
"$ADB" -s "$SERIAL" shell am instrument -w org.taku.tryon.meetinglooktest/org.taku.tryon.meetinglooktest.MeetingLookInstrumentation > "$OUT/instrumentation.txt"
cat "$OUT/instrumentation.txt"
python3 - "$OUT/instrumentation.txt" <<'PY'
import json,pathlib,sys
s=pathlib.Path(sys.argv[1]).read_text()
line=next(x for x in s.splitlines() if x.startswith('INSTRUMENTATION_RESULT: report='))
assert json.loads(line.split('=',1)[1])['passed'] is True
PY
