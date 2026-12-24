#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_out="$PWD/out/agent-gateway-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
rm -rf "$task_out/classes"
mkdir -p "$task_out/classes"
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
 system/surfaces/contract/org/agentos/surfaces/SurfaceSpec.java \
 system/surfaces/wire/org/agentos/surfaces/SurfaceCodec.java \
 system/assistant/src/org/agentos/assistant/BackgroundQuestion.java \
 system/assistant/src/org/agentos/assistant/AppBudgetApproval.kt \
 system/assistant/broker/org/agentos/lab/ContentSignals.java \
 system/assistant/src/org/agentos/assistant/AssistantAccounts.kt \
 system/assistant/src/org/agentos/assistant/AssistantRequests.kt \
 system/assistant/broker/org/agentos/lab/MailArgumentPrivacy.java \
 system/assistant/src/org/agentos/assistant/AgentGatewayProtocol.kt \
 system/assistant/src/org/agentos/assistant/GatewayAdmission.kt \
 system/assistant/src/org/agentos/assistant/FigurinePackage.java \
 system/assistant/src/org/agentos/assistant/LegacyMenuFrame.kt \
 system/assistant/src/org/agentos/assistant/SongFailure.java \
 system/assistant/src/org/agentos/assistant/SongAttachment.java \
 system/assistant/src/org/agentos/assistant/ComposerDelivery.kt \
 system/assistant/src/org/agentos/assistant/PanelNativeServices.kt \
 system/assistant/src/org/agentos/assistant/ComposerState.kt \
 system/assistant/src/org/agentos/assistant/InvocationGrant.kt \
 system/assistant/src/org/agentos/assistant/InvocationScreenshots.kt \
 system/assistant/src/org/agentos/assistant/ComposerPreferences.kt \
 system/assistant/src/org/agentos/assistant/ComposerPlugins.kt \
 system/assistant/src/org/agentos/assistant/ComposerQuote.kt \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/src/org/agentos/assistant/AgentGatewaySubmissions.kt \
 system/assistant/src/org/agentos/assistant/PanelProtocol.kt \
 system/assistant/src/org/agentos/assistant/RuntimeUiBridge.kt \
 system/assistant/src/org/agentos/assistant/TaskPointers.kt \
 system/assistant/src/org/agentos/assistant/AssistantAccounts.kt \
 system/assistant/src/org/agentos/assistant/AssistantRequests.kt \
 system/assistant/src/org/agentos/assistant/TaskDetails.kt \
 system/assistant/src/org/agentos/assistant/ComposerOptions.kt \
 system/assistant/src/org/agentos/assistant/NativeAnswer.kt \
 system/assistant/src/org/agentos/assistant/NativeClient.kt \
 system/assistant/src/org/agentos/assistant/SceneRoutes.java \
 system/assistant/src/org/agentos/assistant/DiningPollGroupSearch.java \
 system/assistant/src/org/agentos/assistant/DiningPollOperationLock.java \
 system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java \
 system/assistant/src/org/agentos/assistant/LiveGateway.kt \
 system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
 system/assistant/src/org/agentos/assistant/ConnectorsRequest.kt \
 system/assistant/src/org/agentos/assistant/TakuServiceRequest.kt \
 system/assistant/src/org/agentos/assistant/TakuAccountStore.java \
 system/assistant/src/org/agentos/assistant/TakuAccountClient.java \
 system/assistant/src/org/agentos/assistant/TakuAuthManager.java \
 system/assistant/src/org/agentos/assistant/UiConfirmationVouchers.java \
 system/assistant/src/org/agentos/assistant/TakuAccountTokenServer.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendState.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendJournal.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendSource.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendEvidence.java \
 system/assistant/tests/agent-gateway/org/agentos/assistant/*.java \
 system/assistant/tests/frontend-route/org/agentos/assistant/*.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.AgentGatewayProtocolTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.GatewayAdmissionTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.RuntimeAccessContractTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.NativeAnswerTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerStateTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.InvocationGrantTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.InvocationScreenshotsTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.AgentGatewaySubmissionTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.TaskDetailsTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.LiveGatewayTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerPanelContextTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerOptionsTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.DiningPollSendHostTest

# Run the actual request handling (cards, approvals) with a recording broker transport.
requests_classes="$task_out/requests-classes"
rm -rf "$requests_classes"
# A friend path lets the copy see the gateway module's internal protocol helpers.
JAVACMD="$JDK/bin/java" "$KOTLINC" -jvm-target 17 -no-stdlib -no-reflect -Xfriend-paths="$task_out/classes" \
 -classpath "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$requests_classes" \
 system/assistant/src/org/agentos/assistant/AssistantRequests.kt \
 system/assistant/tests/assistant-requests/org/agentos/assistant/*.kt
"$JDK/bin/java" -cp "$requests_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.AssistantRequestsTest

# Run the actual ComposerOptions coordinator with a controllable broker transport.
# Keep these stubs separate so the other gateway tests still compile NativeClient.
connection_classes="$task_out/connection-classes"
rm -rf "$connection_classes"
mkdir -p "$connection_classes"
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
 -d "$connection_classes" \
 system/assistant/tests/workspace-ui-host/android/content/Context.java \
 system/assistant/tests/composer-connection-host/android/os/*.java \
 system/assistant/tests/composer-connection-host/org/agentos/assistant/*.java
"$JDK/bin/java" -cp "$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerConnectionTest
"$JDK/bin/java" -cp "$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.AssistantRequestsTest
"$JDK/bin/java" -cp "$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.RedditApprovalRequestsTest
"$JDK/bin/java" -cp "$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.OutboundApprovalRequestsTest

# Run the actual settings bridge for Jev, with the broker's model catalog and Android's settings table in memory.
jev_classes="$task_out/jev-settings-classes"
rm -rf "$jev_classes"
compile_jvm "$jev_classes" "$task_out/classes:$task_json:$ANDROID_JAR" \
 system/assistant/src/org/agentos/assistant/JevSettings.kt \
 system/assistant/src/org/agentos/assistant/JevApiClient.java \
 system/assistant/src/org/agentos/assistant/JevCredentialStore.java \
 system/assistant/src/org/agentos/assistant/SystemAiCompatibility.java \
 system/assistant/src/org/agentos/assistant/SystemAiUiBridge.java \
 system/assistant/src/org/agentos/assistant/AudioEngine.java \
 system/assistant/tests/jev-settings/org/agentos/assistant/AssistantInvocationCapture.java \
 system/assistant/tests/jev-settings/org/agentos/assistant/AgentFrontendLauncher.java
# The stand-ins replace Android and broker classes the bridge was compiled against, so they are compiled after it.
"$JDK/bin/javac" --release 17 -cp "$jev_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$jev_classes" \
 $(find system/assistant/tests/jev-settings/android -name '*.java') \
 system/assistant/tests/jev-settings/org/agentos/assistant/NativeClient.java \
 system/assistant/tests/jev-settings/org/agentos/assistant/JevSettingsTest.java
"$JDK/bin/java" -cp "$jev_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.JevSettingsTest

# Menu delivery needs a files directory in addition to the shared broker transport.
delivery_classes="$task_out/delivery-classes"
rm -rf "$delivery_classes"
mkdir -p "$delivery_classes"
"$JDK/bin/javac" --release 17 -cp "$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$delivery_classes" \
 system/assistant/tests/matter-runtime/android/content/Context.java \
 system/assistant/tests/matter-runtime/android/app/KeyguardManager.java \
 system/assistant/tests/matter-runtime/android/os/UserManager.java \
 system/assistant/tests/composer-delivery/org/agentos/assistant/ComposerDeliveryTest.java
"$JDK/bin/java" -cp "$delivery_classes:$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerDeliveryTest

# The actual attachment sweep, with the delivery host's files directory; it replaces the delivery stub.
sweep_classes="$task_out/sweep-classes"
rm -rf "$sweep_classes"
JAVACMD="$JDK/bin/java" "$KOTLINC" -jvm-target 17 -no-stdlib -no-reflect -Xfriend-paths="$task_out/classes" \
 -classpath "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$sweep_classes" \
 system/assistant/src/org/agentos/assistant/ComposerAttachments.kt
"$JDK/bin/javac" --release 17 -cp "$sweep_classes:$delivery_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
 -d "$sweep_classes" system/assistant/tests/claw-web/android/graphics/{Bitmap,BitmapFactory}.java \
 system/assistant/tests/composer-delivery/org/agentos/assistant/ComposerAttachmentsSweepTest.java
"$JDK/bin/java" -cp "$sweep_classes:$delivery_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerAttachmentsSweepTest
