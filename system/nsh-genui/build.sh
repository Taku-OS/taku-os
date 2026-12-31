#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Standalone development build for the isolated non-privileged TakuNshGenUi APK.
# Packages:
#  - pinned nsh runtime (classes.jar + arm64-v8a/libnsh.so)
#  - cross-compiled ARM64 Rust JNI bundler (arm64-v8a/libtaku_nsh_compiler.so)
#  - fixed on-device taku-ui assets, with the design system's Latin fonts and the Feed presets' sky
#  - strips all network permissions (verified by aapt2 dump permissions)
set -euo pipefail

cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh

module=system/nsh-genui
out="$module/out"
mkdir -p "$out"

NSH_AAR="${NSH_AAR:-$module/downloads/nsh.aar}"
COMPILER_SO="${NSH_COMPILER_SO:-$module/prebuilt/arm64-v8a/libtaku_nsh_compiler.so}"

if [[ ! -f "$NSH_AAR" ]]; then
  echo "Missing pinned nsh.aar at $NSH_AAR (fetch v0.10.1 nsh-embed-android.zip)" >&2
  exit 1
fi
if [[ ! -f "$COMPILER_SO" ]]; then
  echo "Missing ARM64 compiler JNI library at $COMPILER_SO (run $module/compiler-jni/build-compiler.sh)" >&2
  exit 1
fi

work="$(mktemp -d "$out/build.XXXXXX")"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/aar" "$work/classes" "$work/dex" "$work/assets" "$work/lib/arm64-v8a"

unzip -qo "$NSH_AAR" classes.jar jni/arm64-v8a/libnsh.so -d "$work/aar"
cp -f "$work/aar/jni/arm64-v8a/libnsh.so" "$work/lib/arm64-v8a/libnsh.so"
cp -f "$COMPILER_SO" "$work/lib/arm64-v8a/libtaku_nsh_compiler.so"
cp -R "$module/assets/taku-ui" "$work/assets/taku-ui"
mkdir -p "$work/assets/taku-ui/fonts"
# Without the Chinese faces: every card would hold a copy of what Android already has.
cp system/design-system/res/font/{hanken_grotesk_{medium,regular,semibold},jetbrains_mono_regular,space_grotesk_regular}.ttf "$work/assets/taku-ui/fonts/"
# The sky of the flight card in the app's own presets, which keeps the only copy.
cp system/agent-app/modules/taku-home/android/src/main/assets/feed/presets/flight-sky.jpg "$work/assets/taku-ui/media/"

"$TOOLS/aapt2" link -I "$ANDROID_JAR" \
  --manifest "$module/AndroidManifest.xml" \
  -A "$work/assets" \
  -o "$work/package.apk"

"$KOTLINC" -jvm-target 17 -no-stdlib -no-reflect \
  -classpath "$ANDROID_JAR:$work/aar/classes.jar:$KOTLIN_LIB/kotlin-stdlib.jar" \
  -d "$work/classes" \
  "$module"/src/org/agentos/nshgenui/*.kt "$module"/src/org/agentos/nshgenui/activation/*.kt \
  system/agent-app/contract/genui/org/agentos/genui/*.kt

"$JDK/bin/jar" --create --file "$work/app-classes.jar" -C "$work/classes" .

"$TOOLS/d8" --lib "$ANDROID_JAR" --min-api 36 --output "$work/dex" \
  "$work/app-classes.jar" \
  "$work/aar/classes.jar" \
  "$KOTLIN_LIB/kotlin-stdlib.jar"

(cd "$work/dex" && zip -q ../package.apk classes*.dex)
# Store native .so libraries uncompressed for 16 KB page-aligned mmap on Android 15+/17.
(cd "$work" && zip -q -0 package.apk lib/arm64-v8a/libnsh.so lib/arm64-v8a/libtaku_nsh_compiler.so)

"$TOOLS/zipalign" -f -P 16 4 "$work/package.apk" "$work/aligned.apk"

if [[ ! -f "$out/dev.jks" ]]; then
  "$JDK/bin/keytool" -genkeypair -keyalg RSA -keystore "$out/dev.jks" \
    -storepass android -keypass android -alias dev \
    -dname 'CN=Taku NSH GenUI Development' -validity 3650
fi

"$TOOLS/apksigner" sign --ks "$out/dev.jks" --ks-pass pass:android \
  --out "$out/TakuNshGenUi.apk" "$work/aligned.apk"
"$TOOLS/apksigner" verify "$out/TakuNshGenUi.apk"

# Verify zero network permissions leaked into the built APK.
perms="$("$TOOLS/aapt2" dump permissions "$out/TakuNshGenUi.apk")"
if echo "$perms" | grep -qE "INTERNET|ACCESS_NETWORK_STATE"; then
  echo "ERROR: Network permission found in TakuNshGenUi.apk:" >&2
  echo "$perms" >&2
  exit 1
fi

ls -lh "$out/TakuNshGenUi.apk"
printf '%s\n' "Built system/nsh-genui/out/TakuNshGenUi.apk (network permissions stripped)."
