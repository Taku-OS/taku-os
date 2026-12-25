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
# The face and credential layers reuse this layer's fonts, sky, colors and gate.
shutil.copytree(root / 'system/face-enrollment/settings/res', res, dirs_exist_ok=True)
shutil.copytree(root / 'system/credential-setup/settings/res', res, dirs_exist_ok=True)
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
# The caller gates import private framework APIs, and the credential renderer uses Settings and
# framework classes. Type-check every renderer against the public SDK with signature stubs.
mkdir -p "$work/stubs"
cat >"$work/stubs/TakuFingerprintGate.java" <<'JAVA'
package com.android.settings.biometrics.fingerprint;
public final class TakuFingerprintGate {
    public static boolean enabled(android.app.Activity host) { throw new AssertionError(); }
    public static boolean setupCaller(android.app.Activity host) { throw new AssertionError(); }
}
JAVA
cat >"$work/stubs/TakuCredentialGate.java" <<'JAVA'
package com.android.settings.password;
final class TakuCredentialGate {
    static boolean enabled(android.app.Activity host) { throw new AssertionError(); }
    static boolean confirming(android.app.Activity host) { throw new AssertionError(); }
    static boolean trampoline(android.app.Activity host) { throw new AssertionError(); }
}
JAVA
cat >"$work/stubs/ChooseLockPattern.java" <<'JAVA'
package com.android.settings.password;
public class ChooseLockPattern {
    public static class ChooseLockPatternFragment {
        public enum Stage { Introduction, HelpScreen, ChoiceTooShort, FirstChoiceValid,
                NeedToConfirm, ConfirmWrong, ChoiceConfirmed }
    }
}
JAVA
cat >"$work/stubs/LockPatternView.java" <<'JAVA'
package com.android.internal.widget;
public class LockPatternView extends android.view.View {
    public LockPatternView(android.content.Context context) { super(context); }
    public static final class Cell {
        public int getRow() { throw new AssertionError(); }
        public int getColumn() { throw new AssertionError(); }
    }
    public boolean isVisibleDots() { throw new AssertionError(); }
    public boolean isShowErrorPath() { throw new AssertionError(); }
    public boolean isEmpty() { throw new AssertionError(); }
    public boolean isInStealthMode() { throw new AssertionError(); }
    public void setColors(int regular, int success, int error) {}
    public void setDotColors(int dot, int activated) {}
    public void setDotSizes(int dot, int activated) {}
    public void setPathWidth(int width) {}
}
JAVA
cat >"$work/stubs/Preference.java" <<'JAVA'
package androidx.preference;
public class Preference {
    public boolean isVisible() { throw new AssertionError(); }
    public boolean isSelectable() { throw new AssertionError(); }
    public boolean isEnabled() { throw new AssertionError(); }
    public void performClick() {}
}
JAVA
"$JDK/bin/javac" --release 17 -proc:none -Xlint:-deprecation -classpath "$ANDROID_JAR" \
    -d "$work/classes" "$work/gen/com/android/settings/R.java" "$work"/stubs/*.java \
    "$src"/TakuFingerprint{Progress,Art,Prompt,Ui,Layout}.java "$src"/TakuLayerColors.java \
    ../face-enrollment/settings/src/com/android/settings/biometrics/face/TakuFaceUi.java \
    ../credential-setup/settings/src/com/android/settings/password/Taku{CredentialLayout,CredentialUi,ConfirmUi,PasswordUi,PatternSizes,PatternUi,PinDialog,PinPad}.java \
    tests/TakuFingerprintProgressTest.java tests/TakuFingerprintLayoutTest.java
"$JDK/bin/java" -ea -cp "$work/classes" com.android.settings.biometrics.fingerprint.TakuFingerprintProgressTest
"$JDK/bin/java" -ea -cp "$work/classes" com.android.settings.biometrics.fingerprint.TakuFingerprintLayoutTest
