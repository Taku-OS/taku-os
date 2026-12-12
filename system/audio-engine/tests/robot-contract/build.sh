#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Builds the Gemini Live robot contract probe (see GeminiRobotContractProbe.kt). Run system/audio-engine/test.sh
# once first: it fetches the JSON and OkHttp jars this uses. Prints the java command for the probe.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh
S=system/audio-engine
CP="$S/out/network/okhttp-4.12.0.jar:$S/out/network/okio-jvm-3.6.0.jar:$S/out/tests/json-20240303.jar"
# Android and media stand-ins from the driver tests, without their OkHttp and Okio stand-ins: the gateway client needs the real ones.
FAKES=$(ls $S/tests/live-driver/fakes/*.kt | grep -v -e '/Http.kt$' -e '/Bytes.kt$')
"$KOTLINC" $FAKES $S/tests/live-driver-basic/fakes/Base64.kt $S/tests/live-driver-basic/fakes/AstraSettings.kt $S/src/org/agentos/audio/RobotTrace.kt $S/src/org/agentos/audio/SharedRobotBrain.kt $S/src/org/agentos/audio/GeminiRobotSession.kt $S/tests/robot-contract/GeminiRobotContractProbe.kt \
  $S/contract/org/agentos/audio/*.kt $S/src/org/agentos/audio/MossWireProtocol.kt $S/src/org/agentos/audio/GeminiLiveDriver.kt \
  $S/src/org/agentos/audio/LiveVideoShare.kt $S/src/org/agentos/audio/LiveFrameBackpressure.kt \
  $S/src/org/agentos/audio/RobotProtocol.kt $S/src/org/agentos/audio/RobotSettings.kt $S/src/org/agentos/audio/RobotWire.kt \
  $S/src/org/agentos/audio/LiveRobotBridge.kt $S/src/org/agentos/audio/RobotLink.kt $S/src/org/agentos/audio/RobotControlBridge.kt \
  $S/src/org/agentos/audio/RobotStallGuard.kt $S/src/org/agentos/audio/RobotOwnership.kt $S/src/org/agentos/audio/RobotFastPath.kt \
  -classpath "$CP" -include-runtime -jvm-target 17 -nowarn -d $S/out/tests/gemini-robot-probe.jar
echo "ROBOT_API_TOKEN=<token> \"$JDK/bin/java\" -cp \"$S/out/tests/gemini-robot-probe.jar:$CP\" org.agentos.audio.GeminiRobotContractProbeKt http://127.0.0.1:8785"
