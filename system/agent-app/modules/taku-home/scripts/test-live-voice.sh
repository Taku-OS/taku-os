#!/usr/bin/env bash
# Host-only: which Taku questions Live Talk may answer by voice.
set -euo pipefail
MODULE=$(cd "$(dirname "$0")/.." && pwd)
ROOT=$(cd "$MODULE/../../../.." && pwd)
source "$ROOT/scripts/android-env.sh"
source "$ROOT/scripts/compile-jvm.sh"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

rm -rf "$OUT/classes"; mkdir -p "$OUT/classes"
JSON_JAR=$(python3 "$ROOT/scripts/pinned_json_jar.py")
compile_jvm "$OUT/classes" "$JSON_JAR" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveVoiceAnswer.kt" \
  "$MODULE/tests/live-voice/LiveVoiceAnswerTest.kt"
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.LiveVoiceAnswerTestKt
