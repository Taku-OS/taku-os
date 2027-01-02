#!/bin/bash
# Host-only regression for the connector client (Connectors) against a fake Taku Workers gateway, and
# for the project coordinator (GenUiCoordinator): what it keeps of an automatic reminders card, which
# projects it compiles again after an update, which version a presentation goes back to, what
# it deletes, how the Agent designs a card for a system service while its caller goes on, the shape a card is published in,
# that the model has to say where a card goes, that each turn of a conversation has a card of its own,
# whose pictures a project may name and how they reach the compiler, that an operation is sent once and only to
# the version it was meant for, that a repeated or stopped submit finds the build it was given, and that a
# compiled build reaches the Home Feed or its Panel once, also after a failure or a restart.
set -euo pipefail
cd "$(python3 -c 'import os,sys;print(os.path.dirname(os.path.realpath(sys.argv[1])))' "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
OUTPUT=out/connectors-host
mkdir -p "$OUTPUT/classes"
JSON_JAR="${TAKU_TEST_JSON_JAR:-$PWD/out/jev-magpie-host/json-20240303.jar}"
if [ ! -f "$JSON_JAR" ]; then
  JSON_JAR="$OUTPUT/json-20240303.jar"
  python3 - <<'PY'
from pathlib import Path
import hashlib, urllib.request
p = Path('out/connectors-host/json-20240303.jar')
expected = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest() != expected:
    with urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar', timeout=30) as response:
        data = response.read()
    assert hashlib.sha256(data).hexdigest() == expected, 'Test-only org.json checksum mismatch'
    p.write_bytes(data)
PY
fi
# Compiled against Android's org.json first (checked JSONException, no keySet()), as the device build is;
# run on the real org.json, since android.jar only carries stubs.
"$JDK/bin/javac" --release 17 --add-modules jdk.httpserver -cp "$ANDROID_JAR:$JSON_JAR" -d "$OUTPUT/classes" \
  system/assistant/broker/org/agentos/lab/AiPolicy.java \
  system/assistant/broker/org/agentos/lab/MagpieProviderSecrets.java \
  system/assistant/broker/org/agentos/lab/SystemAiSettings.java \
  system/assistant/tests/magpie-host/android/os/*.java \
  system/assistant/tests/magpie-host/android/system/*.java \
  system/assistant/tests/magpie-host/org/agentos/lab/*.java \
  system/assistant/broker/org/agentos/lab/MagpieSettings.java \
  system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
  system/assistant/broker/org/agentos/lab/TakuCreditsCatalog.java \
  system/assistant/broker/org/agentos/lab/TakuProxyRelay.java \
  system/assistant/broker/org/agentos/lab/PhoneNetwork.java \
  system/assistant/broker/org/agentos/lab/Connectors.java \
  system/assistant/broker/org/agentos/lab/ConnectorSafety.java \
  system/assistant/broker/org/agentos/lab/ConnectorFeed.java \
  system/assistant/broker/org/agentos/lab/FeedAgent.java \
  system/assistant/broker/org/agentos/lab/GenUiGuide.java \
  system/assistant/broker/org/agentos/lab/FeedTurns.java \
  system/assistant/broker/org/agentos/lab/ProactiveEventBus.java \
  system/assistant/broker/org/agentos/lab/ProactiveEventContext.java \
  system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java \
  system/assistant/broker/org/agentos/lab/EventExecutionScope.java \
  system/assistant/broker/org/agentos/lab/EventOutcome.java \
  system/assistant/broker/org/agentos/lab/EventReach.java \
  system/assistant/broker/org/agentos/lab/WakeState.java \
  system/assistant/broker/org/agentos/lab/EventTurn.java \
  system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
  system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
  system/assistant/broker/org/agentos/lab/ProactiveEventSources.java \
  system/assistant/broker/org/agentos/lab/ProactiveEventStore.java \
  system/assistant/broker/org/agentos/lab/ProactiveDecisionCoordinator.java \
  system/assistant/broker/org/agentos/lab/ProactiveEvents.java \
  system/assistant/broker/org/agentos/lab/ProactiveCron.java \
  system/assistant/broker/org/agentos/lab/DeviceContextGate.java \
  system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
  system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
  system/assistant/broker/org/agentos/lab/ConnectorTools.java \
  system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
  system/assistant/tests/org/agentos/lab/ConnectorsTest.java \
  system/assistant/tests/org/agentos/lab/ConnectorFeedTest.java
"$JDK/bin/java" --add-modules jdk.httpserver -cp "$OUTPUT/classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.ConnectorsTest | tee "$OUTPUT/result.txt"
"$JDK/bin/java" --add-modules jdk.httpserver -cp "$OUTPUT/classes:$JSON_JAR:$ANDROID_JAR" org.agentos.lab.ConnectorFeedTest | tee -a "$OUTPUT/result.txt"

# The coordinator is linked against Android and run on stand-ins for the few framework types it uses.
GENUI=system/assistant/tests/genui-coordinator
rm -rf "$OUTPUT/genui"
mkdir -p "$OUTPUT/genui/fakes"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$OUTPUT/genui/fakes" $(find "$GENUI/fakes" -name '*.java')
compile_jvm "$OUTPUT/genui/classes" "$OUTPUT/genui/fakes:$OUTPUT/classes:$JSON_JAR:$ANDROID_JAR" \
  "$GENUI"/org/agentos/assistant/{AgentGatewayProtocol,PanelRegistry,NativeClient,TakuAuthManager}.kt \
  system/assistant/src/org/agentos/assistant/{GenUiCoordinator,GenUiCardComposer,GenUiDesignLedger,GenUiBinding,CardImages,GenUiImages,GenUiLeases,GenUiReceipts,GenUiPublications,GenUiDestinations,GenUiRetention,PanelProtocol,RetriedWork,TaskRuntime,Deadline,NativeAnswer}.kt \
  system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
  system/agent-app/contract/genui/org/agentos/genui/{GenUiToolchain,GenUiPin,RenderTarget}.kt \
  "$GENUI/org/agentos/lab/PhoneNativeTools.java" \
  system/assistant/broker/org/agentos/lab/PhoneGenUi.java \
  "$GENUI"/org/agentos/lab/{ReminderCardDataTest,OutdatedProjectsTest,CandidateProjectsTest,UnusedProjectsTest,ComposedCardsTest,CardLayoutTest,CardPinTest,CardPlaceTest,ChatTurnCardsTest,ProjectImagesTest,CardDeliveryTest,TurnSubmissionsTest,PublicationsTest}.java
for test in ReminderCardDataTest OutdatedProjectsTest CandidateProjectsTest UnusedProjectsTest ComposedCardsTest CardLayoutTest CardPinTest CardPlaceTest ChatTurnCardsTest ProjectImagesTest CardDeliveryTest TurnSubmissionsTest PublicationsTest; do
  "$JDK/bin/java" -cp "$OUTPUT/genui/fakes:$OUTPUT/genui/classes:$OUTPUT/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" \
    "org.agentos.lab.$test" | tee -a "$OUTPUT/result.txt"
done
