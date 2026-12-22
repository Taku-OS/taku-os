#!/bin/bash
set -euo pipefail
# build.sh [--components]   with the component library, or cards drawn from HTML only.
components=; case "${1:-}" in --components) components=1 ;; '') ;; *) echo "usage: build.sh [--components]" >&2; exit 2 ;; esac
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
mkdir -p out
tmp=$(mktemp -d out/build.XXXXXX)
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp"/{classes,dex,assets}
cp ../design-system/generated/tokens.css "$tmp/assets/"
python3 fonts.py "$tmp/assets"
# The component library is third-party source and stays out of the repo. A build that includes it needs the pinned copy
# and the exact built files library/runtime.lock.json records, and its tokens must agree with ours.
if test -n "$components"; then
  python3 library/verify.py out/library/runtime out/library
  python3 library_tokens.py out/library/src/tokens >"$tmp/library-tokens.css"
  cp out/library/runtime/runtime.js "$tmp/assets/components.js"
  # In a layer below ours: on the page only its token names matter, inside a component all of it applies.
  { echo "@layer library {"; cat "$tmp/library-tokens.css" library/reset.css out/library/runtime/runtime.css; echo "}"; } >"$tmp/assets/components.css"
  cp out/library/runtime/components.json "$tmp/assets/"
else
  echo "Without the component library: cards are HTML only." >&2
fi
cp assets/*.js assets/*.css "$tmp/assets/"
if ! test -f out/webkit.aar; then
  curl -fsSL https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.14.0/webkit-1.14.0.aar -o "$tmp/webkit.aar"
  mv "$tmp/webkit.aar" out/webkit.aar
fi
echo '265604786ea1c9679e3f860f7f13072375c141f46db9092ed8ef5ecd599a516d  out/webkit.aar' | shasum -a 256 -c -
unzip -p out/webkit.aar classes.jar >"$tmp/webkit.jar"
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest AndroidManifest.xml -A "$tmp/assets" -o "$tmp/app.apk"
if ! test -f out/core.aar; then
  curl -fsSL https://dl.google.com/dl/android/maven2/androidx/core/core/1.16.0/core-1.16.0.aar -o "$tmp/core.aar"
  mv "$tmp/core.aar" out/core.aar
fi
echo '6bf03d39dbe3744acce227d3b697374c3625aae1025fbec8ad9fd7bd58bce431  out/core.aar' | shasum -a 256 -c -
unzip -p out/core.aar classes.jar >"$tmp/core.jar"
unzip -q "$tmp/core.jar" androidx/core/util/Pair.class -d "$tmp/classes"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:$tmp/webkit.jar" -d "$tmp/classes" src/*.java ../agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/feed/CardRendererMessages.java ../web-preview/src/org/agentos/webpreview/WebSandbox.java
"$JDK/bin/jar" cf "$tmp/classes.jar" -C "$tmp/classes" .
"$TOOLS/d8" --lib "$ANDROID_JAR" --min-api 36 --output "$tmp/dex" "$tmp/classes.jar" "$tmp/webkit.jar"
zip -qj "$tmp/app.apk" "$tmp/dex/classes.dex"
"$TOOLS/zipalign" -f 4 "$tmp/app.apk" "$tmp/aligned.apk"
if ! test -f out/dev.jks; then
  "$JDK/bin/keytool" -genkeypair -keystore out/dev.jks -storepass android -keyalg RSA -alias dev -dname 'CN=Taku Cards Development' -validity 3650
fi
"$TOOLS/apksigner" sign --ks out/dev.jks --ks-pass pass:android --out out/TakuCards.apk "$tmp/aligned.apk"
"$TOOLS/apksigner" verify --print-certs out/TakuCards.apk | awk '/certificate SHA-256 digest/ { print $NF }' >out/cert.sha256
