#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")"
repo=../..
source "$repo/scripts/android-env.sh"
source "$repo/scripts/compile-jvm.sh"

signing=${TAKU_ACTION_RECORDER_SIGNING_DIR:-$repo/out/development-signing}
if [ -z "${TAKU_ACTION_RECORDER_SIGNING_DIR:-}" ]; then
    python3 "$repo/scripts/aosp-test-keys.py" "$signing"
fi

mkdir -p out
work=$(mktemp -d out/.recorder-build.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/dex"

"$TOOLS/aapt2" compile --dir res -o "$work/resources.zip"
"$TOOLS/aapt2" link -o "$work/unsigned.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
    --java "$work/generated" -A assets "$work/resources.zip"
compile_jvm "$work/classes" "$ANDROID_JAR" src/org/taku/actionrecorder/*.kt \
    "$work/generated/org/taku/actionrecorder/R.java"
"$JDK/bin/jar" --create --file "$work/classes.jar" -C "$work/classes" .
JAVA_HOME="$JDK" "$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work/dex" \
    "$work/classes.jar" "$KOTLIN_LIB/kotlin-stdlib.jar"
(cd "$work/dex" && zip -q ../unsigned.apk classes*.dex)
"$TOOLS/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
JAVA_HOME="$JDK" "$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" \
    --out "$work/TakuActionRecorder.apk" "$work/aligned.apk"
JAVA_HOME="$JDK" "$TOOLS/apksigner" verify "$work/TakuActionRecorder.apk"
mv -f "$work/TakuActionRecorder.apk" out/TakuActionRecorder.apk
printf '%s\n' 'Built system/action-recorder/out/TakuActionRecorder.apk.'
