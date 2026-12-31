#!/usr/bin/env bash
# Host-only: LiveTalk reconnect budget, video intent, live-text replies, async task results, user-request gating, tasks approved on the screen, screen steps, and Hey Taku and side key calls.
set -euo pipefail
MODULE=$(cd "$(dirname "$0")/.." && pwd)
ROOT=$(cd "$MODULE/../../../.." && pwd)
source "$ROOT/scripts/android-env.sh"
source "$ROOT/scripts/compile-jvm.sh"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

rm -rf "$OUT/classes"; mkdir -p "$OUT/classes"
JSON_JAR=$(python3 "$ROOT/scripts/pinned_json_jar.py")
COROUTINES="$KOTLIN_LIB/kotlinx-coroutines-core-jvm.jar"
test -f "$COROUTINES" || { echo "Missing $COROUTINES (bundled with the Kotlin compiler)" >&2; exit 1; }
compile_jvm "$OUT/classes" "$JSON_JAR:$COROUTINES" \
  "$MODULE"/tests/live-talk/fakes/*.kt \
  "$ROOT"/system/audio-engine/contract/org/agentos/audio/*.kt \
  "$ROOT/system/audio-engine/src/org/agentos/audio/AudioParameters.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveTalk.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveTalkSetup.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveHistoryContext.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveVoiceAnswer.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveWake.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveScreenActions.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveScreenGuard.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveSideKey.kt" \
  "$MODULE/tests/live-talk/LiveTalkLockedTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkReportingTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkInterleavingTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkRoutingTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkReplacementTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkStatusTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkConnectTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkReconnectTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkStartCueTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkStopTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkHistoryTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkAsyncTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkUserRequestTest.kt" \
  "$MODULE/tests/live-talk/LiveWakeTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkCallModelTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkProfileTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkSpokenRequestTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkScreenTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkSideKeyTest.kt"
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkReportingTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkInterleavingTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkRoutingTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkReplacementTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkStatusTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkLockedTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkConnectTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkReconnectTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkStartCueTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkStopTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkHistoryTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkAsyncTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkUserRequestTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveWakeTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkCallModelTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkProfileTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkSpokenRequestTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkScreenTestKt
"$JDK/bin/java" -cp "$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkSideKeyTestKt
# CON509-M3: the real Grok driver feeding the real LiveTalk, against the Audio Engine's socket/media fakes.
AUDIO="$ROOT/system/audio-engine"
rm -rf "$OUT/chain-classes"; mkdir -p "$OUT/chain-classes"
compile_jvm "$OUT/chain-classes" "$OUT/classes:$JSON_JAR:$COROUTINES" -Xfriend-paths="$OUT/classes" -nowarn \
  "$AUDIO"/tests/live-driver/fakes/*.kt "$AUDIO"/tests/live-driver-basic/fakes/*.kt \
  "$AUDIO"/contract/org/agentos/audio/*.kt "$AUDIO/src/org/agentos/audio/MossWireProtocol.kt" "$AUDIO/src/org/agentos/audio/GrokLiveDriver.kt" \
  "$AUDIO/src/org/agentos/audio/LiveDuplex.kt" "$AUDIO/src/org/agentos/audio/LiveLink.kt" \
  "$AUDIO/src/org/agentos/audio/LiveDevicePrivacy.kt" "$AUDIO/src/org/agentos/audio/LiveConnectCuePolicy.kt" \
  "$AUDIO/src/org/agentos/audio/LiveGreeting.kt" "$AUDIO/src/org/agentos/audio/WakePolicy.kt" \
  "$MODULE/tests/live-provider-chain/GrokStopChainTest.kt"
"$JDK/bin/java" -cp "$OUT/chain-classes:$OUT/classes:$JSON_JAR:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.audio.GrokStopChainTestKt
