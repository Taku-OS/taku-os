#!/bin/bash
# Build from the official Sites skill, a verified ARM64 runtime and the offline packer.
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")"/../../.. && pwd)"
output="${CLAW_OUTPUT:-$root/out/sticker-claw}"
skill="${TAKU_SITES_SKILL:?Set TAKU_SITES_SKILL to the official standard 0.4.2 skill directory}"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
bt="$sdk/build-tools/${BUILD_TOOLS_VERSION:-36.0.0}"
jar="$sdk/platforms/android-36/android.jar"
mkdir -p "$output"
output=$(cd "$output" && pwd)
if [[ -n "${CLAW_KEYSTORE:-}" ]]; then key=$(realpath "$CLAW_KEYSTORE"); fi
cd "$(dirname "$0")"
out=$(mktemp -d "$output/.apk.XXXXXXXX")
trap 'rm -rf "$out"' EXIT
mkdir -p "$out/assets" "$out/classes" "$out/dex"
javac -encoding UTF-8 --release 17 -cp "$jar" -d "$out/classes" src/*.java
jar --create --file "$out/classes.jar" -C "$out/classes" .
python3 -B "$root/system/assistant/scripts/check-android-api.py" "$jar" "$out/classes.jar"
"$bt/d8" --lib "$jar" --min-api 35 --output "$out/dex" "$out/classes.jar"
# Assemble the pinned Sites distribution and mobile transfer adapter.
python3 -B bundle-sites.py "$skill" "$out/assets/skill.zip"
node ../package/build.mjs
cp ../package/pack.mjs "$out/assets/pack.mjs"
node ../package/build.mjs --preview-dir "$out/assets"
cat "$out/assets/skill.zip" "$out/assets/pack.mjs" | shasum -a 256 | cut -c1-32 > "$out/assets/rev"
"$bt/aapt2" link -I "$jar" -A "$out/assets" --manifest AndroidManifest.xml -o "$out/raw.apk"
(cd "$out/dex" && zip -q "$out/raw.apk" classes.dex)
python3 runtime.py "$out/raw.apk" "$output"
"$bt/zipalign" -f -P 16 4 "$out/raw.apk" "$out/aligned.apk"
"$bt/aapt" dump permissions "$out/aligned.apk"
if [[ -n "${key:-}" ]]; then
    opts=(--ks "$key")
    if [[ -n "${CLAW_STORE_PASS:-}" ]]; then opts+=(--ks-pass env:CLAW_STORE_PASS); fi
    "$bt/apksigner" sign "${opts[@]}" --out "$out/ClawLab.apk" "$out/aligned.apk"
    bash ../verify-signature.sh "$out/ClawLab.apk"
    mv "$out/ClawLab.apk" "$output/ClawLab.apk"
    shasum -a 256 "$output/ClawLab.apk"
else
    mv "$out/aligned.apk" "$output/ClawLab-unsigned.apk"
    shasum -a 256 "$output/ClawLab-unsigned.apk"
fi
