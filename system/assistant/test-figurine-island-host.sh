#!/bin/bash
# Figurine ready card: offer validation, install only after View, open once installed, discard on Dismiss.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$PWD/out"
task_out="$(mktemp -d "$PWD/out/figurine-island-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
  system/assistant/src/org/agentos/assistant/{FigurineOffer,DiningFollowupIsland}.java \
  system/assistant/broker/org/agentos/lab/LocalAppUpload.java \
  system/assistant/tests/figurine-island/org/agentos/assistant/FigurineOfferTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.assistant.FigurineOfferTest "$task_out"
