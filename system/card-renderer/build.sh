#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
mkdir -p out
tmp=$(mktemp -d out/build.XXXXXX)
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp"/{classes,dex,assets}
cp ../design-system/generated/tokens.css "$tmp/assets/"
cp assets/*.js "$tmp/assets/"
if ! test -f out/webkit.aar; then
  curl -fsSL https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.14.0/webkit-1.14.0.aar -o "$tmp/webkit.aar"
  mv "$tmp/webkit.aar" out/webkit.aar
fi
echo '265604786ea1c9679e3f860f7f13072375c141f46db9092ed8ef5ecd599a516d  out/webkit.aar' | shasum -a 256 -c -
unzip -p out/webkit.aar classes.jar >"$tmp/webkit.jar"
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest AndroidManifest.xml -A "$tmp/assets" -o "$tmp/app.apk"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:$tmp/webkit.jar" -d "$tmp/classes" src/*.java
"$JDK/bin/jar" cf "$tmp/classes.jar" -C "$tmp/classes" .
"$TOOLS/d8" --lib "$ANDROID_JAR" --min-api 36 --output "$tmp/dex" "$tmp/classes.jar" "$tmp/webkit.jar"
zip -qj "$tmp/app.apk" "$tmp/dex/classes.dex"
"$TOOLS/zipalign" -f 4 "$tmp/app.apk" "$tmp/aligned.apk"
if ! test -f out/dev.jks; then
  "$JDK/bin/keytool" -genkeypair -keystore out/dev.jks -storepass android -keyalg RSA -alias dev -dname 'CN=Taku Cards Development' -validity 3650
fi
"$TOOLS/apksigner" sign --ks out/dev.jks --ks-pass pass:android --out out/TakuCards.apk "$tmp/aligned.apk"
"$TOOLS/apksigner" verify --print-certs out/TakuCards.apk | awk '/certificate SHA-256 digest/ { print $NF }' >out/cert.sha256
