#!/usr/bin/env bash
# Host-only: the Live Talk and assistant island capsules against SystemUI's IslandPayload validator,
# and the island tap target's open/Retry decisions.
set -euo pipefail
MODULE=$(cd "$(dirname "$0")/.." && pwd)
ROOT=$(cd "$MODULE/../../../.." && pwd)
source "$ROOT/scripts/android-env.sh"
source "$ROOT/scripts/compile-jvm.sh"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

rm -rf "$OUT/classes"; mkdir -p "$OUT/classes"
JSON_JAR=$(python3 "$ROOT/scripts/pinned_json_jar.py")
ISLAND="$ROOT/system/island"
"$JDK/bin/javac" --release 17 -cp "$JSON_JAR" -d "$OUT/classes" "$ISLAND"/tests/host-shims/android/util/*.java \
  "$ISLAND/src/com/android/systemui/taku/island/IslandStore.java" \
  "$ISLAND/src/com/android/systemui/taku/island/IslandLockScreenPolicy.java" \
  "$ISLAND/src/com/android/systemui/taku/island/IslandPayload.java"
compile_jvm "$OUT/classes" "$OUT/classes:$JSON_JAR" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/island/LiveIslandCard.kt" \
  "$ROOT/system/tryon/contract/org/taku/cosplay/api/CosplayContract.java" \
  "$ROOT/system/tryon/contract/org/taku/tryon/contract/OutfitContract.java" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/CharacterTryOnPolicy.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/island/CharacterIslandCard.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/island/OutfitPreparingCard.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/island/AssistantCapsule.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/island/LiveOpenFlow.kt" \
  "$MODULE/tests/live-island/LiveIslandCardTest.kt" \
  "$MODULE/tests/live-island/AssistantCapsuleTest.kt" \
  "$MODULE/tests/live-island/LiveOpenFlowTest.kt"
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.LiveIslandCardTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.AssistantCapsuleTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.LiveOpenFlowTestKt
