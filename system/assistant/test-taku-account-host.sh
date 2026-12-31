#!/bin/bash
# Host-only regression for Taku Account encryption store, auth state machine, and Broker loopback relay.
# The relay registers taku-credits through the real MagpieSettings (Android file APIs stubbed).
set -euo pipefail
cd "$(python3 -c 'import os,sys;print(os.path.dirname(os.path.realpath(sys.argv[1])))' "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
OUTPUT=out/taku-account-host
mkdir -p "$OUTPUT/classes"
JSON_JAR="${TAKU_TEST_JSON_JAR:-$PWD/out/jev-magpie-host/json-20240303.jar}"
if [ ! -f "$JSON_JAR" ]; then
  JSON_JAR="$OUTPUT/json-20240303.jar"
  python3 - <<'PY'
from pathlib import Path
import hashlib, urllib.request
p = Path('out/taku-account-host/json-20240303.jar')
expected = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest() != expected:
    with urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar', timeout=30) as response:
        data = response.read()
    assert hashlib.sha256(data).hexdigest() == expected, 'Test-only org.json checksum mismatch'
    p.write_bytes(data)
PY
fi
CP="$JSON_JAR:$ANDROID_JAR"
"$JDK/bin/javac" --release 17 --add-modules jdk.httpserver -cp "$CP" -d "$OUTPUT/classes" \
  system/assistant/tests/taku-account-host/org/agentos/assistant/NativeClient.java \
  system/assistant/src/org/agentos/assistant/TakuAccountStore.java \
  system/assistant/src/org/agentos/assistant/TakuAccountClient.java \
  system/assistant/src/org/agentos/assistant/TakuAuthManager.java \
  system/assistant/src/org/agentos/assistant/OpenAccessInput.java \
  system/assistant/src/org/agentos/assistant/TakuAccountOpenAccess.java \
  system/assistant/tests/org/agentos/assistant/TakuAccountStoreTest.java \
  system/assistant/tests/org/agentos/assistant/TakuAuthManagerTest.java \
  system/assistant/tests/org/agentos/assistant/TakuSignInSyncTest.java \
  system/assistant/tests/matter-runtime/android/util/Log.java \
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
  system/assistant/broker/org/agentos/lab/MagpieGatewayAuth.java \
  system/assistant/broker/org/agentos/lab/ScreenScreenshotWindow.java \
  system/assistant/broker/org/agentos/lab/MagpieWorkerRelay.java \
  system/assistant/tests/org/agentos/lab/TakuProxyRelayTest.java \
  system/assistant/tests/org/agentos/lab/ScreenScreenshotWindowTest.java \
  system/assistant/tests/org/agentos/lab/MagpieWorkerRelayTest.java
# A host name that is not a loopback name, so the relay's upstream route is exercised on loopback sockets.
# The phone has no default JVM proxy; one set on this computer must not carry these requests.
printf '127.0.0.1 localhost worker.example.com\n' > "$OUTPUT/hosts"
for test in \
  org.agentos.assistant.TakuAccountStoreTest \
  org.agentos.assistant.TakuAuthManagerTest \
  org.agentos.assistant.TakuSignInSyncTest \
  org.agentos.lab.TakuProxyRelayTest \
  org.agentos.lab.MagpieWorkerRelayTest; do
  "$JDK/bin/java" --add-modules jdk.httpserver -Djdk.net.hosts.file="$OUTPUT/hosts" \
    '-Dhttp.nonProxyHosts=localhost|127.*|[::1]|worker.example.com' -cp "$OUTPUT/classes:$CP" "$test"
done | tee "$OUTPUT/result.txt"

# The control plane only uses the generated staging resource when constructed on Android.
mkdir -p "$OUTPUT/generated"
cat > "$OUTPUT/generated/R.java" <<'JAVA'
package org.agentos.assistant;
final class R { static final class bool { static final int taku_relay_staging = 1; } }
JAVA
compile_jvm "$OUTPUT/classes" "$OUTPUT/classes:$CP" \
  "$OUTPUT/generated/R.java" \
  system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java \
  system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
  system/assistant/src/org/agentos/assistant/TakuRelayControl.kt \
  system/assistant/tests/agent-gateway/org/agentos/assistant/MemoryPreferences.java \
  system/assistant/tests/taku-account-host/org/agentos/lab/TestPhoneNetwork.java \
  system/assistant/tests/taku-account-host/org/agentos/assistant/TakuRelayControlTest.kt
"$JDK/bin/java" --add-modules jdk.httpserver -cp "$OUTPUT/classes:$CP:$KOTLIN_LIB/kotlin-stdlib.jar" \
  org.agentos.assistant.TakuRelayControlTest | tee -a "$OUTPUT/result.txt"
