#!/usr/bin/env bash
# Build a zip-aligned, unsigned APK. The developer chooses the signing identity.
set -euo pipefail
cd "$(dirname "$0")"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
: "${sdk:?Set ANDROID_SDK_ROOT to the Android SDK directory}"
: "${JAVA_HOME:?Set JAVA_HOME to JDK 21}"
bt="$sdk/build-tools/36.0.0"
platform="$sdk/platforms/android-36/android.jar"
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p build
stage=$(mktemp -d "${TMPDIR:-/tmp}/taku-widget-build.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage/gen" "$stage/classes" "$stage/dex"
"$bt/aapt2" compile --dir res -o "$stage/resources.zip"
link_args=(-I "$platform" --manifest AndroidManifest.xml --java "$stage/gen" -o "$stage/base.apk")
if [ -d assets ]; then
  link_args+=(-A assets)
fi
"$bt/aapt2" link "${link_args[@]}" "$stage/resources.zip"
sources=()
while IFS= read -r -d '' path; do sources+=("$path"); done < <(find src "$stage/gen" -name '*.java' -print0)
javac --release 11 -classpath "$platform" -d "$stage/classes" "${sources[@]}"
jar cf "$stage/code.jar" -C "$stage/classes" .
"$bt/d8" --lib "$platform" --min-api 31 --output "$stage/dex" "$stage/code.jar"
(cd "$stage/dex" && zip -q "$stage/base.apk" classes.dex)
"$bt/zipalign" -f 4 "$stage/base.apk" build/TakuMusic-unsigned.apk
echo "Created build/TakuMusic-unsigned.apk"
