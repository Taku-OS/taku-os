#!/bin/bash
# Host-only regression for TakuServices, TakuServiceTools, TakuServiceRequest, and OpenAccess policy.
set -euo pipefail
cd "$(python3 -c 'import os,sys;print(os.path.dirname(os.path.realpath(sys.argv[1])))' "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
OUTPUT=out/taku-services-host
rm -rf "$OUTPUT/classes"
mkdir -p "$OUTPUT/classes"
JSON_JAR="${TAKU_TEST_JSON_JAR:-$PWD/out/connectors-host/json-20240303.jar}"
if [ ! -f "$JSON_JAR" ]; then
  JSON_JAR="$OUTPUT/json-20240303.jar"
  python3 - <<'PY'
from pathlib import Path
import hashlib, urllib.request
p = Path('out/taku-services-host/json-20240303.jar')
expected = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest() != expected:
    with urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar', timeout=30) as response:
        data = response.read()
    assert hashlib.sha256(data).hexdigest() == expected, 'Test-only org.json checksum mismatch'
    p.write_bytes(data)
PY
fi

# Compile Kotlin request validator + Java broker/policy sources against android.jar stubs first.
compile_jvm "$OUTPUT/classes" "$ANDROID_JAR:$JSON_JAR" \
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
  system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
  system/assistant/broker/org/agentos/lab/CardMediaPolicy.java \
  system/assistant/broker/org/agentos/lab/TakuServices.java \
  system/assistant/broker/org/agentos/lab/TakuServiceTools.java \
  system/assistant/broker/org/agentos/lab/ClawPipeline.java \
  system/assistant/src/org/agentos/assistant/ClawJobs.java \
  system/assistant/src/org/agentos/assistant/ClawIdentity.java \
  system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java \
  system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
  system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
  system/assistant/src/org/agentos/assistant/UiConfirmationVouchers.java \
  system/assistant/src/org/agentos/assistant/TakuServiceRequest.kt \
  system/surfaces/contract/org/agentos/surfaces/SurfaceSpec.java \
  system/surfaces/wire/org/agentos/surfaces/SurfaceCodec.java \
  system/assistant/src/org/agentos/assistant/BackgroundQuestion.java \
  system/assistant/tests/org/agentos/assistant/PendingCardProjection.java

"$JDK/bin/javac" --release 17 --add-modules jdk.httpserver \
  -cp "$OUTPUT/classes:$ANDROID_JAR:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
  -d "$OUTPUT/classes" \
  system/assistant/tests/org/agentos/lab/TakuServicesTest.java

python3 system/assistant/tests/claw-fresh-selection.py "$JSON_JAR"

# The local CONNECT fixture terminates TLS for these names and the resolver address only.
# Keep normal certificate checks.
fixture=$(mktemp -d "${TMPDIR:-/tmp}/taku-services-tls.XXXXXX")
trap 'rm -rf "$fixture"' EXIT
printf '127.0.0.1 localhost\n198.18.0.7 cdn.example.com worker.example.com\n' > "$fixture/hosts"
"$JDK/bin/keytool" -genkeypair -alias fixture -keyalg EC -validity 1 \
  -dname CN=worker.example.com -ext SAN=dns:worker.example.com,dns:cdn.example.com,dns:models.example.net,ip:1.1.1.1 \
  -keystore "$fixture/tls.p12" -storetype PKCS12 -storepass fixture -noprompt
"$JDK/bin/java" --add-modules jdk.httpserver -Djdk.net.hosts.file="$fixture/hosts" \
  -Djavax.net.ssl.keyStore="$fixture/tls.p12" -Djavax.net.ssl.keyStorePassword=fixture \
  -Djavax.net.ssl.trustStore="$fixture/tls.p12" -Djavax.net.ssl.trustStorePassword=fixture \
  -cp "$OUTPUT/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" \
  org.agentos.lab.TakuServicesTest | tee "$OUTPUT/result.txt"

# Use the same freshly compiled broker to check the actual SystemUI payload contract.
out=$(mktemp -d)
trap 'rm -rf "$out" "$fixture"' EXIT
cp="$out:$JSON_JAR:$OUTPUT/classes:$ANDROID_JAR"
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$cp" -d "$out" \
    system/island/src/com/android/systemui/taku/island/{IslandPayload,IslandStore}.java \
    system/island/tests/host-shims/android/util/*.java \
    system/assistant/src/org/agentos/assistant/{ClawDocument,ClawHandoff}.java \
    system/assistant/src/org/agentos/assistant/ClawIsland.java \
    system/assistant/tests/song-mic/org/agentos/assistant/R.java \
    system/assistant/tests/org/agentos/assistant/ClawIslandTest.java \
    system/assistant/tests/org/agentos/lab/ClawCountersTest.java
"$JDK/bin/java" -ea -cp "$cp" org.agentos.assistant.ClawIslandTest
"$JDK/bin/java" -ea -cp "$cp" org.agentos.lab.ClawCountersTest
