#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
out="$PWD/out/foreground-host"
json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$out/classes"
"$JDK/bin/javac" --release 17 -cp "$json:$ANDROID_JAR" -d "$out/classes" \
  system/assistant/broker/org/agentos/lab/ForegroundSession.java \
  system/assistant/broker/org/agentos/lab/ForegroundApproval.java \
  system/assistant/broker/org/agentos/lab/ForegroundRequest.java \
  system/assistant/broker/org/agentos/lab/ForegroundConsequences.java \
  system/assistant/broker/org/agentos/lab/ForegroundHeartbeat.java \
  system/assistant/broker/org/agentos/lab/ForegroundFrame.java \
  system/assistant/broker/org/agentos/lab/ForegroundOverlayGate.java \
  system/assistant/tests/main-screen/org/agentos/lab/ForegroundOverlayGateTest.java \
  system/assistant/tests/main-screen/org/agentos/lab/ForegroundHeartbeatTest.java \
  system/assistant/tests/main-screen/org/agentos/lab/ForegroundFrameTest.java \
  system/assistant/tests/main-screen/org/agentos/lab/ForegroundConsequencesTest.java \
  system/assistant/src/org/agentos/assistant/ForegroundAccess.java \
  system/assistant/tests/main-screen/org/agentos/assistant/ForegroundAccessTest.java \
  system/assistant/tests/main-screen/org/agentos/lab/ForegroundRequestTest.java \
  system/assistant/tests/main-screen/org/agentos/lab/ForegroundApprovalTest.java \
  system/assistant/broker/org/agentos/lab/ForegroundStore.java \
  system/assistant/tests/main-screen/org/agentos/lab/ForegroundSessionTest.java \
  system/assistant/tests/main-screen/org/agentos/lab/ForegroundStoreTest.java
"$JDK/bin/java" -cp "$out/classes:$json" org.agentos.lab.ForegroundSessionTest
store=$(mktemp -d "$out/store-XXXXXX")
"$JDK/bin/java" -cp "$out/classes:$json" org.agentos.lab.ForegroundStoreTest "$store"

"$JDK/bin/java" -cp "$out/classes:$json" org.agentos.lab.ForegroundApprovalTest

"$JDK/bin/java" -cp "$out/classes:$json" org.agentos.lab.ForegroundRequestTest
"$JDK/bin/java" -cp "$out/classes:$json" org.agentos.lab.ForegroundConsequencesTest
"$JDK/bin/java" -cp "$out/classes:$json" org.agentos.lab.ForegroundHeartbeatTest
"$JDK/bin/java" -cp "$out/classes:$json" org.agentos.lab.ForegroundFrameTest
"$JDK/bin/java" -cp "$out/classes:$json" org.agentos.lab.ForegroundOverlayGateTest
"$JDK/bin/java" -cp "$out/classes:$json:$ANDROID_JAR" org.agentos.assistant.ForegroundAccessTest
