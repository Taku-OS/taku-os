#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
repo=../..
: "${TAKU_ANDROID_API:=37.0}"
source "$repo/scripts/android-env.sh"
source "$repo/scripts/compile-jvm.sh"

signing=${TAKU_VAULT_SIGNING_DIR:-$repo/out/development-signing}
if [ -z "${TAKU_VAULT_SIGNING_DIR:-}" ]; then
    python3 "$repo/scripts/aosp-test-keys.py" "$signing"
fi

mkdir -p out
work=$(mktemp -d out/.vault-build.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/dex"

"$TOOLS/aapt2" compile --dir res -o "$work/resources.zip"
# The shared design system (system/design-system): its fonts, generated colors (with
# values-night), dimensions, text appearances and icons, merged into the app's own package.
"$TOOLS/aapt2" compile --dir ../design-system/res -o "$work/design-system-res.zip"
"$TOOLS/aapt2" compile --dir ../design-system/generated/android/res -o "$work/design-system-generated.zip"
"$TOOLS/aapt2" link -o "$work/unsigned.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
    --java "$work/generated" "$work/resources.zip" \
    --auto-add-overlay -R "$work/design-system-res.zip" -R "$work/design-system-generated.zip"
compile_jvm "$work/classes" "$ANDROID_JAR" src/org/taku/vault/*.kt "$work/generated/org/taku/vault/R.java" \
    ../design-system/android/src/org/agentos/design/*.kt \
    ../design-system/android/glass/org/agentos/design/glass/*.kt \
    ../design-system/generated/android/src/org/agentos/design/*.kt
"$JDK/bin/jar" --create --file "$work/classes.jar" -C "$work/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work/dex" "$work/classes.jar" \
    "$KOTLIN_LIB/kotlin-stdlib.jar"
(cd "$work/dex" && zip -q ../unsigned.apk classes*.dex)
"$TOOLS/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" \
    --out "$work/TakuVault.apk" "$work/aligned.apk"
"$TOOLS/apksigner" verify "$work/TakuVault.apk"
mv -f "$work/TakuVault.apk" out/TakuVault.apk
printf '%s\n' 'Built system/vault/out/TakuVault.apk.'
