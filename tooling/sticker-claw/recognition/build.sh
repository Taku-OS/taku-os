#!/bin/bash
set -euo pipefail
umask 077
mkdir -p "${1:?Usage: build.sh OUTPUT_DIR}"
dest=$(cd "$1" && pwd)
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
android="$sdk/platforms/android-36/android.jar"
d8="$sdk/build-tools/36.0.0/d8"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
mkdir -p "$out/classes" "$out/dex"
javac --release 17 -cp "$android" -d "$out/classes" ../../../system/assistant/src/org/agentos/assistant/{StickerGrid,StickerMatch,StickerRecents,StickerScreen}.java
jar --create --file "$out/classes.jar" -C "$out/classes" .
python3 -B ../../../system/assistant/scripts/check-android-api.py "$android" "$out/classes.jar"
"$d8" --min-api 36 --lib "$android" --output "$out/dex" "$out/classes.jar"
jar --create --date=2026-01-01T00:00:00Z --file "$out/recognize.jar" -C "$out/dex" classes.dex
sha=$(shasum -a 256 "$out/recognize.jar" | cut -c1-64)
sed "s/@SHA256@/$sha/g" recognize.sh > "$out/recognize.sh"
chmod 0444 "$out/recognize.jar"
mv -f "$out/recognize.jar" "$out/recognize.sh" "$dest/"
