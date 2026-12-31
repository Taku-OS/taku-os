#!/bin/bash
# Card image rules, pictures fetched for cards, and local subject crops for 3D generation.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$PWD/out"
task_out="$(mktemp -d "$PWD/out/card-media-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
  system/assistant/broker/org/agentos/lab/CardMediaPolicy.java \
  system/assistant/broker/org/agentos/lab/{CardMedia,GeneratedFiles}.java \
  system/assistant/tests/card-media/android/graphics/*.java \
  system/assistant/tests/card-media/org/agentos/lab/*.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.lab.CardMediaPolicyTest
"$JDK/bin/java" -Djava.awt.headless=true -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json" org.agentos.lab.FetchedPicturesTest
"$JDK/bin/java" -Djava.awt.headless=true -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json" org.agentos.lab.GeneratedMediaTest "$task_out"
