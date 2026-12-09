#!/bin/bash
# Builds the acceptance probe twice: trusted (development platform key) and third-party (throwaway key).
set -euo pipefail
cd "$(dirname "$0")"
source ../../../../scripts/android-env.sh
signing=../../../../out/development-signing
python3 ../../../../scripts/aosp-test-keys.py "$signing"
out=../../out/probe
mkdir -p "$out"
work=$(mktemp -d "$out/.build.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex"
"$JDK/bin/javac" -Xlint:all -Werror --release 17 -cp "$ANDROID_JAR" -d "$work/classes" org/agentos/hardware/probe/*.java
"$JDK/bin/jar" --create --file "$work/classes.jar" -C "$work/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work/dex" "$work/classes.jar"
[ -f "$out/thirdparty.jks" ] || "$JDK/bin/keytool" -genkeypair -keystore "$out/thirdparty.jks" -storepass probe123 -keypass probe123 \
    -alias probe -keyalg RSA -keysize 2048 -validity 365 -dname "CN=Third Party Probe" >/dev/null 2>&1
for variant in trusted thirdparty; do
    rename=()
    [ "$variant" = trusted ] || rename=(--rename-manifest-package org.agentos.hardware.probe.thirdparty)
    "$TOOLS/aapt2" link -o "$work/$variant.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml "${rename[@]}"
    (cd "$work/dex" && zip -q "../$variant.apk" classes.dex)
    "$TOOLS/zipalign" -f 4 "$work/$variant.apk" "$work/$variant-aligned.apk"
    if [ "$variant" = trusted ]; then
        "$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" --out "$out/probe-$variant.apk" "$work/$variant-aligned.apk"
    else
        "$TOOLS/apksigner" sign --ks "$out/thirdparty.jks" --ks-pass pass:probe123 --out "$out/probe-$variant.apk" "$work/$variant-aligned.apk"
    fi
done
echo "Built $out/probe-trusted.apk and $out/probe-thirdparty.apk"
