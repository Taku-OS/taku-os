#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Offline UI decisions and OS boundary checks. No SDK, downloads, camera, credentials or cloud.
set -euo pipefail
MODULE_ROOT="$(cd "$(dirname "$0")" && pwd)"
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ]; then JDK="$(dirname "$(dirname "$(command -v javac)")")"; fi
OUT=$(mktemp -d "${TMPDIR:-/tmp}/taku-tryon-host.XXXXXX")
trap 'rm -rf -- "$OUT"' EXIT
APP="$MODULE_ROOT/app/src/org/taku/tryon"
SOURCES=("$APP/api/ApiArguments.java" "$APP/api/CredentialWriteGate.java"
  "$APP/realtime/MeetingConsent.java" "$MODULE_ROOT/tests/host/realtime/MeetingConsentTest.java"
  "$APP/realtime/CallHandoff.java" "$MODULE_ROOT/tests/host/realtime/CallHandoffTest.java"
  "$APP/realtime/RtcPixelConversion.java"
  "$APP/realtime/CosplayPolicy.java" "$APP/realtime/CosplayRequestStore.java"
  "$MODULE_ROOT/contract/org/taku/tryon/contract/OutfitContract.java"
  "$MODULE_ROOT/tests/host/realtime/ScreenOutfitTest.java"
  "$MODULE_ROOT/contract/org/taku/cosplay/api/CosplayContract.java")
"$JDK/bin/javac" --release 17 -encoding UTF-8 -d "$OUT" "${SOURCES[@]}" \
  "$MODULE_ROOT"/tests/host/api/*.java "$MODULE_ROOT/tests/host/realtime/RtcPixelConversionTest.java"
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.ScreenOutfitTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.api.ApiArgumentsTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.api.CredentialWriteGateTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.CallHandoffTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.MeetingConsentTest
if [[ ${1:-} == --extended ]]; then
  ISLAND="$MODULE_ROOT/../island"
  JSON_JAR=$(python3 "$MODULE_ROOT/../../scripts/pinned_json_jar.py")
  "$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$JSON_JAR" -d "$OUT" \
    "$ISLAND"/tests/host-shims/android/util/*.java \
    "$ISLAND/src/com/android/systemui/taku/island/IslandPayload.java" \
    "$APP/realtime/ScreenOutfitStatus.java" "$MODULE_ROOT/tests/host/realtime/ScreenOutfitStatusTest.java"
  "$JDK/bin/java" -cp "$OUT:$JSON_JAR" org.taku.tryon.realtime.ScreenOutfitStatusTest
  WS="$MODULE_ROOT/../../out/tryon-native-deps/downloads/Java-WebSocket-1.6.0.jar"
  if [[ -f "$WS" ]]; then
    "$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$JSON_JAR:$WS" -d "$OUT" \
      "$APP/realtime/ViduSessionClient.java" "$MODULE_ROOT/tests/host/realtime/ViduSessionTest.java"
    "$JDK/bin/java" -cp "$OUT:$JSON_JAR:$WS" org.taku.tryon.realtime.ViduSessionTest
  else
    echo "Vidu transport test skipped. Build the APK to cache Java-WebSocket first."
  fi
  "$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$JSON_JAR" -d "$OUT" \
    "$APP/realtime/XmaxSessionClient.java" "$MODULE_ROOT/tests/host/realtime/XmaxTemporaryKeyTest.java"
  "$JDK/bin/java" -cp "$OUT:$JSON_JAR" org.taku.tryon.realtime.XmaxTemporaryKeyTest
  "$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$OUT" -d "$OUT" \
    "$APP"/realtime/{ShoppingIslandGeometry,ShoppingIslandGesture,ShoppingPreviewLayout,TryOnStep,TryOnFeedback,CallTryOnFailures}.java \
    "$MODULE_ROOT"/tests/host/realtime/{ShoppingPreviewLayout,TryOnStep,TryOnFeedback}Test.java
  "$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.TryOnStepTest
  "$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.TryOnFeedbackTest
  "$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.ShoppingPreviewLayoutTest
  python3 "$MODULE_ROOT/tests/presentation/test-video-diagnostics.py"
fi
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.RtcPixelConversionTest

python3 "$MODULE_ROOT/tests/check-boundaries.py"
python3 "$MODULE_ROOT/tests/presentation/test-editor-actions.py"
python3 "$MODULE_ROOT/tests/api-pipes/test-credential-pipes.py"
python3 "$MODULE_ROOT/tests/presentation/test-system-host.py"
python3 "$MODULE_ROOT/tests/presentation/test-host-failure.py"
python3 "$MODULE_ROOT/tests/presentation/test-meeting-handoff.py"
python3 "$MODULE_ROOT/tests/presentation/test-outfit-review.py"
python3 "$MODULE_ROOT/tests/presentation/test-devkit-config.py"

# Keep checksum/cache rejection coverage for the modified build dependency downloader.
python3 "$MODULE_ROOT/tests/test-native-deps.py"
