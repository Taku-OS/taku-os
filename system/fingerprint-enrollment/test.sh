#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Host checks only. Does not build Settings or a ROM or contact a device.
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
work=$(mktemp -d "${TMPDIR:-/tmp}/taku-fingerprint.XXXXXX")
trap 'rm -rf "$work"' EXIT
src=settings/src/com/android/settings/biometrics/fingerprint
mkdir -p "$work/res" "$work/gen" "$work/classes"
python3 -B - "$work/res" <<'PY'
import json, runpy, shutil, sys
from pathlib import Path
from xml.etree import ElementTree
root = Path('../..')
res = Path(sys.argv[1])
shutil.copytree('settings/res', res, dirs_exist_ok=True)
# The face layer reuses this layer's fonts, sky, colors and gate.
shutil.copytree(root / 'system/face-enrollment/settings/res', res, dirs_exist_ok=True)
assets = runpy.run_path(str(root / 'image/apply-fingerprint-enrollment.py'))['ASSETS']
for dst, src in assets.items():
    path = res.parent / dst
    path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(root / src, path)
dots = json.loads((res / 'raw/taku_fp_dots.json').read_text())
assert len(dots['points']) == len(dots['delay']) == 87
assert (min(dots['delay']), max(dots['delay'])) == (0, 240)
rows = sorted(set(y for x, y in dots['points']))
assert len(rows) == 19 and dots['delay'] == [round(240 * rows.index(y) / 18) for x, y in dots['points']]
def keys(path):
    return {x.attrib['name'] for x in ElementTree.parse(path).getroot()}
base = keys(res / 'values/taku_fp.xml')
for folder in ['values', 'values-zh-rCN', 'values-fr-rFR', 'values-es-rUS',
               'values-de-rDE', 'values-it-rIT', 'values-pt-rBR']:
    assert keys(res / folder / 'taku_fp.xml') == base
PY
cat >"$work/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.android.settings">
    <uses-sdk android:minSdkVersion="35" />
    <application/>
</manifest>
XML
"$TOOLS/aapt2" compile --dir "$work/res" -o "$work/resources.zip"
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest "$work/AndroidManifest.xml" \
    --java "$work/gen" -o "$work/resources.apk" "$work/resources.zip"
# The caller gate imports private framework APIs. Only type-check the renderer on public SDKs.
cat >"$work/TakuFingerprintGate.java" <<'JAVA'
package com.android.settings.biometrics.fingerprint;
public final class TakuFingerprintGate {
    public static boolean enabled(android.app.Activity host) { throw new AssertionError(); }
}
JAVA
"$JDK/bin/javac" --release 17 -proc:none -classpath "$ANDROID_JAR" -d "$work/classes" \
    "$work/gen/com/android/settings/R.java" "$work/TakuFingerprintGate.java" \
    "$src"/TakuFingerprint{Progress,Art,Prompt,Ui}.java "$src"/TakuLayerColors.java \
    ../face-enrollment/settings/src/com/android/settings/biometrics/face/TakuFaceUi.java \
    tests/TakuFingerprintProgressTest.java
"$JDK/bin/java" -ea -cp "$work/classes" com.android.settings.biometrics.fingerprint.TakuFingerprintProgressTest
