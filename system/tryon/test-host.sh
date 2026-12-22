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
  "$APP/realtime/RtcPixelConversion.java"
  "$MODULE_ROOT/contract/org/taku/cosplay/api/CosplayContract.java")
"$JDK/bin/javac" --release 17 -encoding UTF-8 -d "$OUT" "${SOURCES[@]}" \
  "$MODULE_ROOT"/tests/host/api/*.java "$MODULE_ROOT/tests/host/realtime/RtcPixelConversionTest.java"
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.api.ApiArgumentsTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.api.CredentialWriteGateTest
if [[ ${1:-} == --extended ]]; then
  "$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$OUT" -d "$OUT" \
    "$APP"/realtime/{ShoppingIslandGeometry,ShoppingPreviewLayout,TryOnStep,TryOnFeedback}.java \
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

# Keep checksum/cache rejection coverage for the modified build dependency downloader.
python3 "$MODULE_ROOT/tests/test-native-deps.py"
