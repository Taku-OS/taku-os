#!/bin/bash
# SDK-only development build. Keep the WebView host off the platform identity.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
module=system/web-preview
python3 scripts/prepare-image-assets.py --asset "$module/assets/three.module.min.js" \
    --asset "$module/assets/three.core.min.js"
out="$module/out"
mkdir -p "$out"
tmp=$(mktemp -d "$out/build.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/classes" "$tmp/dex"
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest "$module/AndroidManifest.xml" \
    -A "$module/assets" -o "$tmp/package.apk"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$tmp/classes" "$module"/src/org/agentos/webpreview/*.java
"$JDK/bin/jar" --create --file "$tmp/classes.jar" -C "$tmp/classes" .
python3 system/assistant/scripts/check-android-api.py "$ANDROID_JAR" "$tmp/classes.jar"
"$TOOLS/d8" --lib "$ANDROID_JAR" --min-api 36 --output "$tmp/dex" "$tmp/classes.jar"
(cd "$tmp/dex" && zip -q ../package.apk classes*.dex)
"$TOOLS/zipalign" -f 4 "$tmp/package.apk" "$tmp/aligned.apk"
if [[ ! -f "$out/dev.jks" ]]; then
  "$JDK/bin/keytool" -genkeypair -keyalg RSA -keystore "$out/dev.jks" -storepass android \
      -keypass android -alias dev -dname 'CN=Local Web Preview Development' -validity 3650
fi
"$TOOLS/apksigner" sign --ks "$out/dev.jks" --ks-pass pass:android --out "$out/TakuWebPreview.apk" "$tmp/aligned.apk"
"$TOOLS/apksigner" verify "$out/TakuWebPreview.apk"
