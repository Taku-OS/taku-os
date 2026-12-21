#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
repo=../..
: "${TAKU_ANDROID_API:=37.0}"
source "$repo/scripts/android-env.sh"
variant=release
if [[ ${1:-} == --demo ]]; then variant=debug; fi
if [[ -z "${TAKU_KOTLINC:-}" && -x /opt/homebrew/opt/kotlin/libexec/bin/kotlinc ]]; then
    TAKU_KOTLINC=/opt/homebrew/opt/kotlin/libexec/bin/kotlinc
fi
source "$repo/scripts/compile-jvm.sh"

signing=${SUIJI_SIGNING_DIR:-$repo/out/development-signing}
if [ -z "${SUIJI_SIGNING_DIR:-}" ]; then
    python3 "$repo/scripts/aosp-test-keys.py" "$signing"
fi

mkdir -p out
work=$(mktemp -d out/.suiji-build.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/dex"

"$TOOLS/aapt2" compile --dir res -o "$work/resources.zip"
"$TOOLS/aapt2" compile --dir ../design-system/res -o "$work/fonts.zip"
"$TOOLS/aapt2" compile --dir ../design-system/generated/android/res -o "$work/design.zip"
"$TOOLS/aapt2" link -o "$work/unsigned.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
    --java "$work/generated" "$work/resources.zip" --auto-add-overlay -R "$work/fonts.zip" -R "$work/design.zip"
compile_jvm "$work/classes" "$ANDROID_JAR" src/*.kt "$variant"/*.kt ../design-system/android/src/org/agentos/design/*.kt ../design-system/android/glass/org/agentos/design/glass/*.kt ../design-system/generated/android/src/org/agentos/design/*.kt
"$JDK/bin/jar" --create --file "$work/classes.jar" -C "$work/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work/dex" "$work/classes.jar" \
    "$KOTLIN_LIB/kotlin-stdlib.jar"
(cd "$work/dex" && zip -q ../unsigned.apk classes*.dex)
"$TOOLS/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" \
    --out "$work/Suiji.apk" "$work/aligned.apk"
"$TOOLS/apksigner" verify "$work/Suiji.apk"
name=Suiji
if [[ "$variant" == debug ]]; then name=SuijiDemo; fi
mv -f "$work/Suiji.apk" "out/$name.apk"
printf '%s\n' "Built system/suiji/out/$name.apk."
