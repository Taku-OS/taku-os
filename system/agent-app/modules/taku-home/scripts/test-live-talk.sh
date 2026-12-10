#!/usr/bin/env bash
# Host-only: LiveTalk reconnect budget, video intent, standby receipts, live-text replies, async task results, robot mode and provider capabilities.
set -euo pipefail
MODULE=$(cd "$(dirname "$0")/.." && pwd)
ROOT=$(cd "$MODULE/../../../.." && pwd)
source "$ROOT/scripts/android-env.sh"
source "$ROOT/scripts/compile-jvm.sh"
OUT="$ROOT/out/live-talk-tests"
rm -rf "$OUT/classes"; mkdir -p "$OUT/classes"
python3 - "$OUT" <<'PY'
import hashlib,pathlib,sys,urllib.request
p=pathlib.Path(sys.argv[1])/'json-20240303.jar'
digest='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest()!=digest:
 b=urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar',timeout=30).read()
 assert hashlib.sha256(b).hexdigest()==digest
 p.write_bytes(b)
PY
COROUTINES="$KOTLIN_LIB/kotlinx-coroutines-core-jvm.jar"
test -f "$COROUTINES" || { echo "Missing $COROUTINES (bundled with the Kotlin compiler)" >&2; exit 1; }
compile_jvm "$OUT/classes" "$OUT/json-20240303.jar:$COROUTINES" \
  "$MODULE"/tests/live-talk/fakes/*.kt \
  "$ROOT"/system/audio-engine/contract/org/agentos/audio/*.kt \
  "$ROOT/system/audio-engine/src/org/agentos/audio/AudioParameters.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveTalk.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveHistoryContext.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveVoiceAnswer.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveRobotMode.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/LiveProviderCapabilities.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/LiveViewfinderWatch.kt" \
  "$MODULE/tests/live-talk/LiveTalkRobotTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkCapabilitiesTest.kt" \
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
  "$MODULE/tests/live-talk/LiveTalkColdStandbyTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkHistoryTest.kt" \
  "$MODULE/tests/live-talk/LiveTalkAsyncTest.kt"
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkReportingTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkInterleavingTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkRoutingTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkReplacementTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkStatusTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkLockedTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkConnectTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkReconnectTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkStartCueTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkStopTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkColdStandbyTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkHistoryTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkAsyncTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkRobotTestKt
"$JDK/bin/java" -cp "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.agent.home.assistant.LiveTalkCapabilitiesTestKt
# CON509-M3: the real Grok driver feeding the real LiveTalk, against the Audio Engine's socket/media fakes.
AUDIO="$ROOT/system/audio-engine"
rm -rf "$OUT/chain-classes"; mkdir -p "$OUT/chain-classes"
compile_jvm "$OUT/chain-classes" "$OUT/classes:$OUT/json-20240303.jar:$COROUTINES" -Xfriend-paths="$OUT/classes" -nowarn \
  "$AUDIO"/tests/live-driver/fakes/*.kt "$AUDIO"/tests/live-driver-basic/fakes/*.kt \
  "$AUDIO"/contract/org/agentos/audio/*.kt "$AUDIO/src/org/agentos/audio/MossWireProtocol.kt" "$AUDIO/src/org/agentos/audio/GrokLiveDriver.kt" \
  "$MODULE/tests/live-provider-chain/GrokStopChainTest.kt"
"$JDK/bin/java" -cp "$OUT/chain-classes:$OUT/classes:$OUT/json-20240303.jar:$COROUTINES:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.audio.GrokStopChainTestKt
