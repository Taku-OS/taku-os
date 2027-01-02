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
 system/assistant/broker/org/agentos/lab/UiCardRequest.kt \
 system/assistant/src/org/agentos/assistant/AssistantAccounts.kt \
 system/assistant/src/org/agentos/assistant/ChatGptLogin.kt \
 system/assistant/src/org/agentos/assistant/AssistantRequests.kt \
 system/assistant/broker/org/agentos/lab/MailArgumentPrivacy.java \
 system/assistant/src/org/agentos/assistant/AgentGatewayProtocol.kt \
 system/assistant/src/org/agentos/assistant/GatewayAdmission.kt \
 system/assistant/src/org/agentos/assistant/GatewayClient.kt \
 system/assistant/src/org/agentos/assistant/CardImages.kt \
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
 system/assistant/src/org/agentos/assistant/Deadline.kt \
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
 system/assistant/broker/org/agentos/lab/PhoneNetwork.java \
 system/assistant/src/org/agentos/assistant/TakuAuthManager.java \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/src/org/agentos/assistant/UiConfirmationVouchers.java \
 system/assistant/src/org/agentos/assistant/TakuAccountTokenServer.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendState.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendJournal.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendSource.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendEvidence.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendTarget.java \
 system/assistant/tests/agent-gateway/org/agentos/assistant/*.java \
 system/assistant/tests/frontend-route/org/agentos/assistant/*.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.AgentGatewayProtocolTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.GatewayAdmissionTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.CardImagesTest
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

# Who reaches the owner's cards and conversations, by the actual trust, policy and user checks on a phone with a few callers.
access_classes="$task_out/genui-access-classes"
rm -rf "$access_classes"
mkdir -p "$access_classes"
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$access_classes" \
 system/assistant/src/org/agentos/assistant/AppPermissionCatalog.java
# The stand-ins have only what is asked of them, so they replace Android's classes after that.
"$JDK/bin/javac" --release 17 -cp "$access_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$access_classes" \
 $(find system/assistant/tests/genui-access -name '*.java')
"$JDK/bin/java" -cp "$access_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.GenUiAccessTest
"$JDK/bin/java" -cp "$access_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.SharedSessionAccessTest

# The actual sign-in failure codes, with a broker that refuses the start.
login_classes="$task_out/login-classes"
rm -rf "$login_classes"
mkdir -p "$login_classes"
login_path="$login_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar"
"$JDK/bin/javac" --release 17 -cp "$login_path" -d "$login_classes" \
 system/assistant/tests/jev-settings/android/util/Log.java \
 system/assistant/tests/chatgpt-login/org/agentos/assistant/ChatGptLoginTest.java
"$JDK/bin/java" -cp "$login_path" org.agentos.assistant.ChatGptLoginTest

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

# Run the actual settings bridge, onboarding and screen suggestions for Jev through the actual broker client, with the
# broker behind its socket and Android's settings table in memory. The broker imports a key with its actual code.
jev_classes="$task_out/jev-settings-classes"
jev_tests=system/assistant/tests/jev-settings
jev_path="$jev_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar"
jev_sources=(
 system/assistant/src/org/agentos/assistant/JevSettings.kt
 system/assistant/src/org/agentos/assistant/AiConnections.kt
 system/assistant/src/org/agentos/assistant/AccountStatus.java
 system/assistant/src/org/agentos/assistant/JevApiClient.java
 system/assistant/src/org/agentos/assistant/SystemAiCompatibility.java
 system/assistant/src/org/agentos/assistant/SystemAiUiBridge.java
 system/assistant/src/org/agentos/assistant/AudioEngine.java
 system/assistant/src/org/agentos/assistant/AgentRepository.kt
 system/assistant/src/org/agentos/assistant/JevScreenDecision.java
 system/assistant/src/org/agentos/assistant/ImageScreenSuggestion.java
 system/assistant/src/org/agentos/assistant/ScreenSuggestionJson.java
 system/assistant/src/org/agentos/assistant/BackgroundScreenTasks.kt
 system/assistant/src/org/agentos/assistant/BackgroundTaskResult.java
 system/assistant/src/org/agentos/assistant/AgentConversation.java
 system/assistant/src/org/agentos/assistant/NativeToolPresentation.java
 system/assistant/src/org/agentos/assistant/TaskRequests.kt
 system/assistant/src/org/agentos/assistant/SessionRemovalRequests.kt
 system/assistant/broker/org/agentos/lab/{AiPolicy,AgyAcpPolicy,MagpieProviderSecrets,MagpieSettings,SystemAiSettings}.java
 system/assistant/tests/magpie-host/org/agentos/lab/{SystemAi,TaskBroker}.java
 "$jev_tests"/android/net/LocalSocketPeer.kt
 "$jev_tests"/org/agentos/surfaces/client/SurfaceClient.java
 "$jev_tests"/org/agentos/assistant/{AssistantInvocationCapture,AgentFrontendLauncher,JevCredentialStore,SourceAdapters}.java
)
rm -rf "$jev_classes"
mkdir -p "$jev_classes"
JAVACMD="$JDK/bin/java" "$KOTLINC" -jvm-target 17 -no-stdlib -no-reflect -Xfriend-paths="$task_out/classes" \
 -classpath "$jev_path" -d "$jev_classes" "${jev_sources[@]}"
"$JDK/bin/javac" --release 17 -cp "$jev_path" -d "$jev_classes" $(printf '%s\n' "${jev_sources[@]}" | grep '\.java$')
# The stand-ins replace Android classes the sources were compiled against, so they are compiled after them.
"$JDK/bin/javac" --release 17 -cp "$jev_path" -d "$jev_classes" $(find "$jev_tests/android" -name '*.java') \
 "$jev_tests"/org/agentos/lab/HostMagpie.java "$jev_tests"/org/agentos/assistant/{HostBroker,JevSettingsTest,JevScreenSendTest,SessionRemovalRequestsTest}.java
"$JDK/bin/java" -cp "$jev_path" org.agentos.assistant.JevSettingsTest
"$JDK/bin/java" -cp "$jev_path" org.agentos.assistant.JevScreenSendTest
"$JDK/bin/java" -cp "$jev_path" org.agentos.assistant.SessionRemovalRequestsTest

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
 system/assistant/src/org/agentos/assistant/SidekickDelivery.kt \
 system/assistant/src/org/agentos/assistant/ComposerAttachments.kt
"$JDK/bin/javac" --release 17 -cp "$sweep_classes:$delivery_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
 -d "$sweep_classes" system/assistant/tests/claw-web/android/graphics/{Bitmap,BitmapFactory}.java \
 system/assistant/tests/composer-delivery/org/agentos/assistant/ComposerAttachmentsSweepTest.java
"$JDK/bin/java" -cp "$sweep_classes:$delivery_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerAttachmentsSweepTest
