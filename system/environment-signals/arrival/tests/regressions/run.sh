#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")"
source ../../../../../scripts/android-env.sh
serial=${1:?Specify the isolated emulator serial}
name=${2:?Specify the disposable AVD name}
device() { "$ADB" -s "$serial" "$@"; }
[[ "$serial" =~ ^emulator-[0-9]+$ ]]
test "$(device shell getprop ro.kernel.qemu)" = 1
test "$(device shell getprop ro.boot.qemu.avd_name)" = "$name"
test "$(device shell getprop ro.build.type)" = userdebug
work=$(mktemp -d "${TMPDIR:-/tmp}/arrival-regressions.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
keys=../../../../../out/development-signing
python3 ../../../../../scripts/aosp-test-keys.py "$keys"
# Compile against the target sources, but load the actual installed APK's production classes.
mkdir -p "$work/classes" "$work/dex"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -sourcepath ../../src -d "$work/classes" VisitRegressionTest.java
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath "$work/classes" --output "$work/dex" \
    "$work"/classes/org/agentos/environment/arrival/VisitRegressionTest*.class
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest AndroidManifest.xml -o "$work/test.apk"
(cd "$work/dex" && zip -q ../test.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$work/test.apk" "$work/aligned.apk"
"$TOOLS/apksigner" sign --key "$keys/platform.pk8" --cert "$keys/platform.x509.pem" \
    --out "$work/signed.apk" "$work/aligned.apk"
device install --no-incremental -r -t "$work/signed.apk"
device shell am instrument -w -r org.agentos.arrivalfixture.regressions/org.agentos.environment.arrival.VisitRegressionTest \
    | tee "$work/results"
grep -q 'INSTRUMENTATION_CODE: -1' "$work/results"
grep -q 'PASS visit regressions' "$work/results"
