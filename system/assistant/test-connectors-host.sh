#!/bin/bash
# Host-only regression for the connector client (Connectors) against a fake Taku Workers gateway.
set -euo pipefail
cd "$(python3 -c 'import os,sys;print(os.path.dirname(os.path.realpath(sys.argv[1])))' "$0")/../.."
source scripts/android-env.sh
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
  system/assistant/broker/org/agentos/lab/Connectors.java \
  system/assistant/broker/org/agentos/lab/ConnectorSafety.java \
  system/assistant/broker/org/agentos/lab/ConnectorFeed.java \
  system/assistant/broker/org/agentos/lab/FeedAgent.java \
  system/assistant/broker/org/agentos/lab/FeedTurns.java \
  system/assistant/broker/org/agentos/lab/ProactiveEventBus.java \
  system/assistant/broker/org/agentos/lab/ProactiveEventContext.java \
  system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java \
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
