#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Host APK for development images only. Production modules are built and signed by Soong.
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
source ../../scripts/compile-jvm.sh
signing=../../out/development-signing
python3 ../../scripts/aosp-test-keys.py "$signing"
mkdir -p out
work=$(mktemp -d "$PWD/out/build.XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work"/{gen,dex}
design=../design-system
"$TOOLS/aapt2" compile --dir "$design/res" -o "$work/design.zip"
"$TOOLS/aapt2" compile --dir "$design/generated/android/res" -o "$work/tokens.zip"
"$TOOLS/aapt2" compile --dir res -o "$work/setup.zip"
"$TOOLS/aapt2" link -o "$work/resources.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
    --java "$work/gen" "$work/design.zip" "$work/tokens.zip" "$work/setup.zip"
sources=()
while IFS= read -r -d '' file; do sources+=("$file"); done < <(
    find src "$work/gen" "$design/android/src" "$design/android/glass" "$design/generated/android/src" \
        \( -name '*.kt' -o -name '*.java' \) -print0)
compile_jvm "$work/classes" "$ANDROID_JAR" "${sources[@]}"
"$JDK/bin/jar" --create --file "$work/classes.jar" -C "$work/classes" .
"$TOOLS/d8" --min-api 35 --lib "$ANDROID_JAR" --output "$work/dex" "$work/classes.jar" "$KOTLIN_LIB/kotlin-stdlib.jar"
(cd "$work/dex" && zip -q ../resources.apk classes*.dex)
"$TOOLS/zipalign" -f 4 "$work/resources.apk" "$work/aligned.apk"
"$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" \
    --out out/TakuSetupWizard.apk "$work/aligned.apk"
"$TOOLS/apksigner" verify out/TakuSetupWizard.apk
