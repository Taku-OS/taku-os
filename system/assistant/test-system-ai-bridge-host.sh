#!/bin/bash
# The actual settings bridge with operations side by side, through the actual broker client, with the broker behind its
# socket and Android's settings tables in memory.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
out="$PWD/out/system-ai-bridge-host"
json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$json" ]; then bash system/assistant/test-confirmation-host.sh; fi
source=system/assistant/src/org/agentos/assistant
tests=system/assistant/tests
classpath="$out/classes:$json:$ANDROID_JAR"
rm -rf "$out/classes"
compile_jvm "$out/classes" "$json:$ANDROID_JAR" \
 "$source"/{SystemAiUiBridge,SystemAiCompatibility,SceneRoutes,JevApiClient}.java \
 "$source"/{JevSettings,ComposerOptions,ComposerPreferences,NativeClient,NativeAnswer,Deadline}.kt \
 "$source"/{AgentGatewayProtocol,AgentGatewaySubmissions,GatewayAdmission,PanelProtocol,ComposerPlugins,ComposerQuote,ConnectorsRequest,LegacyMenuFrame}.kt \
 "$source"/FigurinePackage.java \
 system/assistant/broker/org/agentos/lab/{MailArgumentPrivacy,ComposerInput}.java \
 "$tests"/agent-gateway/org/agentos/assistant/GatewayTestDoubles.java \
 "$tests"/jev-settings/android/net/LocalSocketPeer.kt \
 "$tests"/jev-settings/org/agentos/assistant/{AgentFrontendLauncher,JevCredentialStore}.java \
 "$tests"/system-ai-bridge/org/agentos/assistant/{AssistantInvocationCapture,AudioEngine,TakuAccountTokenServer,TakuAuthManager}.java
# The stand-ins replace Android classes the sources were compiled against, so they are compiled after them.
"$JDK/bin/javac" --release 17 -cp "$classpath:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$out/classes" \
 $(find "$tests/jev-settings/android" -name '*.java') \
 "$tests"/agent-gateway/org/agentos/assistant/MemoryPreferences.java \
 "$tests"/system-ai-bridge/org/agentos/assistant/SystemAiUiBridgeTest.java
"$JDK/bin/java" -cp "$classpath:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.SystemAiUiBridgeTest
