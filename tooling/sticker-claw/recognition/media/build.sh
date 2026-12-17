#!/bin/bash
# Build with SDK 36. Without a keystore the APK is intentionally unsigned.
set -euo pipefail
umask 077
mkdir -p "${1:?Usage: build.sh OUTPUT_DIR [PATH_TO_EXISTING_KEYSTORE]}"
dest=$(cd "$1" && pwd)
if [ "$#" = 2 ]; then key=$(realpath "$2"); fi
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
bt="$sdk/build-tools/${BUILD_TOOLS_VERSION:-36.0.0}"
android="$sdk/platforms/android-36/android.jar"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
mkdir -p "$out/assets" "$out/classes" "$out/dex" "$out/webview"
cp webview/{*.mjs,webview.html,package*.json} "$out/webview/"
(cd "$out/webview" && npm ci --ignore-scripts --omit=dev --no-audit --no-fund && node bundle.mjs "$out/assets/convert")
"$bt/aapt2" link -I "$android" -A "$out/assets" --manifest AndroidManifest.xml -o "$out/raw.apk"
javac -encoding UTF-8 --release 17 -cp "$android" -d "$out/classes" src/ai/taku/lab/stickermedia/*.java
jar --create --file "$out/classes.jar" -C "$out/classes" .
python3 -B ../../../../system/assistant/scripts/check-android-api.py "$android" "$out/classes.jar"
"$bt/d8" --lib "$android" --min-api 35 --output "$out/dex" "$out/classes.jar"
(cd "$out/dex" && zip -q "$out/raw.apk" classes.dex)
"$bt/zipalign" -f 4 "$out/raw.apk" "$out/aligned.apk"
if [ -n "${key:-}" ]; then
    opts=(--ks "$key")
    if [ -n "${STICKER_KS_PASS:-}" ]; then opts+=(--ks-pass env:STICKER_KS_PASS); fi
    "$bt/apksigner" sign "${opts[@]}" --out "$out/StickerLab.apk" "$out/aligned.apk"
    bash ../../verify-signature.sh "$out/StickerLab.apk"
    cp "$out/StickerLab.apk" "$dest/StickerLab.apk"
else
    cp "$out/aligned.apk" "$dest/StickerLab-unsigned.apk"
fi
"$bt/aapt" dump permissions "$out/aligned.apk"
