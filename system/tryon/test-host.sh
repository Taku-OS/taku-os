#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Offline UI decisions and OS boundary checks. No SDK, downloads, camera, credentials or cloud.
set -euo pipefail
MODULE_ROOT="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$MODULE_ROOT/../.." && pwd)"
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ]; then JDK="$(dirname "$(dirname "$(command -v javac)")")"; fi
OUT="$REPO_ROOT/out/tryon/host-tests"
mkdir -p "$OUT"
APP="$MODULE_ROOT/app/src/org/taku/tryon"
SOURCES=("$APP/api/ApiArguments.java" "$APP/api/CredentialWriteGate.java"
  "$APP/realtime/ShoppingIslandGeometry.java" "$APP/realtime/ShoppingPreviewLayout.java"
  "$APP/realtime/RtcPixelConversion.java"
  "$APP/realtime/TryOnStep.java" "$APP/realtime/TryOnFeedback.java"
  "$MODULE_ROOT/contract/org/taku/cosplay/api/CosplayContract.java")
"$JDK/bin/javac" --release 17 -encoding UTF-8 -d "$OUT" "${SOURCES[@]}" \
  "$MODULE_ROOT"/tests/host/{api,realtime}/*.java
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.api.ApiArgumentsTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.api.CredentialWriteGateTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.TryOnStepTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.TryOnFeedbackTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.ShoppingPreviewLayoutTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.realtime.RtcPixelConversionTest

python3 "$MODULE_ROOT/tests/check-boundaries.py"
python3 "$MODULE_ROOT/tests/presentation/test-editor-actions.py"
python3 "$MODULE_ROOT/tests/presentation/test-video-diagnostics.py"
python3 "$MODULE_ROOT/tests/api-pipes/test-credential-pipes.py"
python3 "$MODULE_ROOT/tests/presentation/test-system-host.py"
python3 "$MODULE_ROOT/tests/presentation/test-host-failure.py"

# Keep checksum/cache rejection coverage for the modified build dependency downloader.
python3 "$MODULE_ROOT/tests/test-native-deps.py"
