#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
module=system/localapp-installer
jarpath="$module/downloads/apksig.jar"
python3 scripts/prepare-image-assets.py --asset "$jarpath"
output="$module/out"
mkdir -p "$output"
tmp=$(mktemp -d "$output/build.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/classes" "$tmp/dex"
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest "$module/AndroidManifest.xml" -A "$module/licenses" -o "$tmp/package.apk"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:$jarpath" -d "$tmp/classes" \
    "$module"/src/org/agentos/localinstaller/*.java system/surfaces/{contract,wire}/org/agentos/surfaces/*.java \
    system/surfaces/client/org/agentos/surfaces/client/*.java
"$JDK/bin/jar" --create --file "$tmp/classes.jar" -C "$tmp/classes" .
"$TOOLS/d8" --lib "$ANDROID_JAR" --min-api 36 --output "$tmp/dex" "$tmp/classes.jar" "$jarpath"
(cd "$tmp/dex" && zip -q ../package.apk classes*.dex)
"$TOOLS/zipalign" -f 4 "$tmp/package.apk" "$tmp/aligned.apk"
python3 scripts/aosp-test-keys.py out/development-signing
"$TOOLS/apksigner" sign --key out/development-signing/platform.pk8 --cert out/development-signing/platform.x509.pem \
    --out "$output/TakuLocalInstaller.apk" "$tmp/aligned.apk"
