#!/bin/bash
# Production recommendation/cancellation/one-shot handoff against controlled transports.
# No Android process, camera, model, credential or device write.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
JSON_JAR="$PWD/out/ime-replies-host/json-20240303.jar"
test -f "$JSON_JAR" || { echo 'Run system/assistant/test-confirmation-host.sh first.' >&2; exit 1; }
for pair in 'MeetingLookAgentRuntimeTest MeetingLookRecommendations' 'MeetingLookBridgeTest MeetingLookBridge' 'MeetingLookHandoffTest MeetingLookHandoff'; do
  read -r test_class production_class <<< "$pair"
  output="$PWD/out/meeting-look-host/$test_class"
  mkdir -p "$output"
  "$JDK/bin/javac" --release 17 -cp "$JSON_JAR" -d "$output" \
    "system/assistant/broker/org/agentos/lab/$production_class.java" \
    "system/assistant/tests/meeting-look/$test_class.java"
  "$JDK/bin/java" -cp "$output:$JSON_JAR" "org.agentos.lab.$test_class" "$output/fixture-projections"
done
