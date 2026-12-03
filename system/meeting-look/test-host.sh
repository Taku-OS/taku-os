#!/bin/bash
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
# Real meeting state/lease/permission logic, fake data only; no process, camera or network.
set -euo pipefail
MODULE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$MODULE/../.." && pwd)"
source "$ROOT/scripts/android-env.sh"
OUT="$ROOT/out/meeting-look-native-host"
mkdir -p "$OUT"
JSON="$ROOT/out/ime-replies-host/json-20240303.jar"
test -f "$JSON" || { echo 'Run system/assistant/test-confirmation-host.sh first.' >&2; exit 1; }
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:$JSON" \
  -sourcepath "$MODULE/src:$MODULE/contracts" -d "$OUT" "$MODULE/tests/"*Test.java
for test in "$MODULE/tests/"*Test.java; do
  name="$(basename "$test" .java)"
  "$JDK/bin/java" -cp "$OUT:$JSON:$ANDROID_JAR" "org.taku.tryon.realtime.$name"
done
