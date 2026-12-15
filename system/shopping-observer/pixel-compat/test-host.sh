#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Actual compatibility bridge tests only; no device, camera, key or model access.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../../.." && pwd)"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
JSON="$OUT/json-20240303.jar"
python3 -B "$ROOT/scripts/fetch-host-json.py" "$JSON"
python3 "$HERE/tests/test-phone-progress.py" "$JSON"
task_javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
task_java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$task_javac" --release 17 -cp "$JSON" -d "$OUT" \
  "$ROOT"/system/proactivity/contract/org/agentos/proactivity/api/*.java \
  "$HERE/src/org/agentos/proactivity/api/PixelLegacyProactivity.java" \
  "$HERE/tests/PixelLegacyProactivityTest.java"
"$task_java" -cp "$OUT:$JSON" org.agentos.proactivity.api.PixelLegacyProactivityTest
