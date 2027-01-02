#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
source scripts/task-broker.sh
bash system/assistant/test-ime-replies-host.sh
out="$PWD/out/system-ai-host"
rm -rf "$out/classes"
mkdir -p "$out/classes"
cp="$PWD/out/ime-replies-host/json-20240303.jar"
compile_jvm "$out/classes" "$cp" \
 system/assistant/broker/org/agentos/lab/AiPolicy.java \
 system/assistant/broker/org/agentos/lab/MagpieGatewayAuth.java \
 system/assistant/tests/org/agentos/lab/MagpieGatewayAuthTest.java \
 system/assistant/broker/org/agentos/lab/SystemAiSettings.java \
 system/assistant/broker/org/agentos/lab/SystemAiConfigCache.java \
 system/assistant/tests/org/agentos/lab/SystemAiConfigCacheTest.java \
 system/assistant/broker/org/agentos/lab/MagpieProviderSecrets.java \
 system/assistant/tests/org/agentos/lab/MagpieProviderSecretsTest.java \
 system/assistant/broker/org/agentos/lab/MemoryDecisionJson.java \
 system/assistant/broker/org/agentos/lab/UiSseStream.kt \
 system/assistant/tests/org/agentos/lab/UiSseStreamTest.java \
 system/assistant/tests/org/agentos/lab/SystemAiTest.java \
 system/assistant/tests/org/agentos/lab/SystemAiSettingsTest.java
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.SystemAiTest | tee "$out/result.txt"
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.MagpieGatewayAuthTest
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.UiSseStreamTest | tee "$out/ui-sse-result.txt"
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.SystemAiSettingsTest
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.SystemAiConfigCacheTest
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.MagpieProviderSecretsTest

"$JDK/bin/javac" --release 17 -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$out/classes" \
 system/assistant/tests/magpie-host/android/os/*.java \
 system/assistant/tests/magpie-host/android/system/*.java \
 system/assistant/tests/magpie-host/org/agentos/lab/*.java \
 system/assistant/broker/org/agentos/lab/MagpieSettings.java \
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
 system/assistant/tests/org/agentos/lab/AgyAcpPolicyTest.java \
 system/assistant/tests/org/agentos/lab/MagpieMigrationTest.java \
 system/assistant/tests/org/agentos/lab/MagpieProjectionRaceTest.java \
 system/assistant/tests/org/agentos/lab/MagpieSyncTest.java
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.MagpieMigrationTest
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.MagpieProjectionRaceTest

"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.MagpieSyncTest
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.AgyAcpPolicyTest

perm_out="$PWD/out/app-perm-host"
rm -rf "$perm_out"
mkdir -p "$perm_out"
compile_jvm "$perm_out" "$cp:$ANDROID_JAR:$TASK_BROKER_LIBRARIES" \
 "${TASK_BROKER_SOURCES[@]}" \
 system/ai/client/org/agentos/ai/AiClient.java \
 system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java \
 system/assistant/src/org/agentos/assistant/VaultOpenAccess.java \
 system/assistant/src/org/agentos/assistant/AgentActionPolicy.java \
 system/assistant/tests/org/agentos/lab/AppPermissionPolicyTest.java \
 system/assistant/tests/org/agentos/lab/AgentInvokeScopeTest.java \
 system/assistant/tests/org/agentos/assistant/AgentActionPolicyTest.java \
 system/assistant/tests/org/agentos/lab/NotebookSourceReviewTest.java \
 system/assistant/tests/org/agentos/ai/AiClientErrorTest.java
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" org.agentos.lab.AppPermissionPolicyTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" org.agentos.lab.AgentInvokeScopeTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" org.agentos.assistant.AgentActionPolicyTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" org.agentos.lab.NotebookSourceReviewTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" org.agentos.ai.AiClientErrorTest

# Test production SystemAi and MagpieSettings with an isolated settings-command stub.
broker_cp="$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES"
"$JDK/bin/javac" --release 17 -cp "$broker_cp" -d "$out/classes/startup" \
 system/assistant/tests/system-ai-startup/org/agentos/lab/SystemAiStartupLockTest.java
"$JDK/bin/java" -cp "$out/classes/startup:$broker_cp" org.agentos.lab.SystemAiStartupLockTest
