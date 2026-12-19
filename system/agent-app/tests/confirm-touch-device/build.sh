#!/bin/bash
# Builds what the Confirm touch probe runs, into out/confirm-touch/:
#   app    TakuAgent-debug.apk: `assembleDebug` without Expo's dev client (without-dev-client.init.gradle),
#          so __DEV__ is on and React Native's DevSupport loads its JS from Metro; Gradle signs it
#          with the Expo template's android/app/debug.keystore.
#   probe  ConfirmTouchProbe.apk: the instrumentation for org.agentos.agent, signed with that same
#          debug keystore (Android instruments an app only from an APK with the app's certificate).
# With no argument it builds both, app first.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh
APP=system/agent-app
OUT=out/confirm-touch
KEYSTORE=$APP/android/app/debug.keystore

build_app() {
  # The release script's preparation, then the debug variant instead of the release one.
  (cd "$APP" && node scripts/export-reply-contract.ts && node scripts/build-voice-effects.cjs && node scripts/patch-enriched-markdown.cjs \
    && CI=1 EXPO_NO_TELEMETRY=1 node node_modules/expo/bin/cli prebuild --platform android --no-install)
  printf 'sdk.dir=%s\n' "$SDK" > "$APP/android/local.properties"
  (cd "$APP/android" && ./gradlew --init-script ../tests/confirm-touch-device/without-dev-client.init.gradle :app:assembleDebug \
    -PreactNativeArchitectures="${TAKU_AGENT_ARCHITECTURES:-arm64-v8a}" --console=plain)
  mkdir -p "$OUT"
  cp "$APP/android/app/build/outputs/apk/debug/app-debug.apk" "$OUT/TakuAgent-debug.apk"
}

build_probe() {
  [ -f "$KEYSTORE" ] || { echo "Missing $KEYSTORE: build the app first (the Expo prebuild brings it)." >&2; exit 1; }
  local work=$OUT/probe
  rm -rf "$work" && mkdir -p "$work/dex"
  # The probe runs in the app's process on the app's Kotlin standard library (React Native's 2.2):
  # compile to that language and API.
  "$KOTLINC" $APP/tests/confirm-touch-device/ConfirmTouchProbe.kt -jvm-target 17 -language-version 2.2 -api-version 2.2 -Werror \
    -classpath "$ANDROID_JAR" -d "$work/classes.jar"
  "$TOOLS/d8" --min-api 30 --lib "$ANDROID_JAR" --classpath "$KOTLIN_LIB/kotlin-stdlib.jar" --output "$work/dex" "$work/classes.jar"
  cat > "$work/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.agentos.agent.confirmtouch">
<uses-sdk android:minSdkVersion="30" android:targetSdkVersion="36" />
<application android:label="Confirm touch probe" />
<instrumentation android:name="org.agentos.agent.confirmtouch.ConfirmTouchProbe" android:targetPackage="org.agentos.agent" />
</manifest>
XML
  "$TOOLS/aapt2" link -o "$work/unsigned.apk" -I "$ANDROID_JAR" --manifest "$work/AndroidManifest.xml"
  (cd "$work/dex" && zip -q ../unsigned.apk classes.dex)
  "$TOOLS/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
  # The Android debug keystore's public, well-known credentials.
  "$TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android \
    --out "$OUT/ConfirmTouchProbe.apk" "$work/aligned.apk"
  rm -rf "$work"
  if [ -f "$OUT/TakuAgent-debug.apk" ]; then
    local app probe
    app=$("$TOOLS/apksigner" verify --print-certs "$OUT/TakuAgent-debug.apk" | grep 'SHA-256 digest')
    probe=$("$TOOLS/apksigner" verify --print-certs "$OUT/ConfirmTouchProbe.apk" | grep 'SHA-256 digest')
    [ "$app" = "$probe" ] || { echo "The probe and the app are signed differently:"$'\n'"$app"$'\n'"$probe" >&2; exit 1; }
    echo "App and probe share one certificate: $app"
  fi
}

case "${1:-all}" in
  app) build_app ;;
  probe) build_probe ;;
  all) build_app; build_probe ;;
  *) echo "usage: build.sh [app|probe|all]" >&2; exit 2 ;;
esac
