#!/bin/bash
# Builds out/TakuHardware.apk with the development platform key, the same sources Soong builds.
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
signing="${TAKU_HARDWARE_SIGNING_DIR:-../../out/development-signing}"
[ -n "${TAKU_HARDWARE_SIGNING_DIR:-}" ] || python3 ../../scripts/aosp-test-keys.py "$signing"
mkdir -p out
work=$(mktemp -d out/.build.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex"
"$TOOLS/aapt2" compile --dir res -o "$work/resources.zip"
"$TOOLS/aapt2" link -o "$work/unsigned.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml --java "$work/generated" "$work/resources.zip"
"$JDK/bin/javac" -Xlint:all,-serial -Werror --release 17 -cp "$ANDROID_JAR" -d "$work/classes" \
    src/org/agentos/hardware/*.java android/org/agentos/hardware/*.java "$work/generated/org/agentos/hardware/R.java"
"$JDK/bin/javac" -Xlint:all -Werror --release 17 -cp "$ANDROID_JAR" -d "$work/client" client/org/agentos/hardware/client/*.java
"$JDK/bin/jar" --create --file "$work/classes.jar" -C "$work/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work/dex" "$work/classes.jar"
(cd "$work/dex" && zip -q ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" --out out/TakuHardware.apk "$work/aligned.apk"
"$TOOLS/apksigner" verify out/TakuHardware.apk
echo "Built system/hardware/out/TakuHardware.apk. No device changed."
