#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-agent-view-routing.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json.jar"
python3 scripts/fetch-host-json.py "$task_json"

# Only the native transport, unrelated phone endpoints, and host filesystem are adapters.
# NativeBridge, all three field filters, and PhoneSubAgents are production sources.
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/BoundedUtf8.java \
 system/assistant/broker/org/agentos/lab/AgentAccount.java \
 system/assistant/broker/org/agentos/lab/PhoneNetwork.java \
 system/assistant/broker/org/agentos/lab/VideoUnderstandClient.java \
 system/assistant/broker/org/agentos/lab/LocationBridge.java \
 system/assistant/broker/org/agentos/lab/TravelPlan.java \
 system/assistant/broker/org/agentos/lab/TravelPlanBridge.java \
 system/assistant/broker/org/agentos/lab/MemoryChoice.java \
 system/assistant/broker/org/agentos/lab/LibraryChanges.java \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/broker/org/agentos/lab/GeneratedFiles.java \
 system/assistant/broker/org/agentos/lab/TurnMedia.java \
 system/assistant/broker/org/agentos/lab/SongAccess.java \
 system/assistant/broker/org/agentos/lab/NativeBridge.java \
 system/assistant/broker/org/agentos/lab/NotebookNoteTool.java \
 system/ai/client/org/agentos/ai/NotebookSocialSource.java \
 system/assistant/broker/org/agentos/lab/FoodDeliveryTool.java \
 system/assistant/broker/org/agentos/lab/PhoneVault.kt \
 system/assistant/broker/org/agentos/lab/VaultSecretScrubber.kt \
 system/assistant/tests/vault/org/agentos/lab/VaultTransportHostAdapters.java \
 system/assistant/broker/org/agentos/lab/RedditPhoneActions.java \
 system/assistant/broker/org/agentos/lab/RedditSearchProxy.java \
 system/assistant/broker/org/agentos/lab/CalendarBridge.java \
 system/assistant/broker/org/agentos/lab/CallsBridge.java \
 system/assistant/broker/org/agentos/lab/{AppsBridge,P3CapabilityBridge,CalculatorBridge,UpdaterBridge,BackupBridge}.java \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/PhotosBridge.java \
 system/assistant/broker/org/agentos/lab/ClockBridge.java \
 system/assistant/broker/org/agentos/lab/DeviceSettingsBridge.java \
 system/assistant/broker/org/agentos/lab/FilesBridge.java \
 system/assistant/broker/org/agentos/lab/ContactsBridge.java \
 system/assistant/broker/org/agentos/lab/SmsBridge.java \
 system/assistant/broker/org/agentos/lab/NotificationsBridge.java \
 system/assistant/broker/org/agentos/lab/MediaBridge.java \
 system/assistant/broker/org/agentos/lab/WeatherBridge.java \
 system/assistant/broker/org/agentos/lab/RecorderBridge.java \
 system/assistant/broker/org/agentos/lab/{QuickActionsBridge,QuickActionsCapture}.java \
 system/assistant/src/org/agentos/assistant/QuickActionsLogic.java \
 system/assistant/broker/org/agentos/lab/CameraBridge.java \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/broker/org/agentos/lab/TurnStep.java \
 system/assistant/broker/org/agentos/lab/ImeReplyError.java \
 system/assistant/broker/org/agentos/lab/MagpieGatewayAuth.java \
 system/assistant/broker/org/agentos/lab/AgyGemini.java \
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
 system/assistant/broker/org/agentos/lab/SystemAiSettings.java \
 system/assistant/broker/org/agentos/lab/AiPolicy.java \
 system/assistant/broker/org/agentos/lab/WorkspaceTextFiles.kt \
 system/assistant/broker/org/agentos/lab/BillSplitCalculator.java \
 system/assistant/broker/org/agentos/lab/PaymentNotificationParser.java \
 system/assistant/broker/org/agentos/lab/PaymentSplitTool.java \
 system/assistant/broker/org/agentos/lab/PhoneVenmo.java \
 system/assistant/broker/org/agentos/lab/SessionRemovalRuntime.java \
 system/assistant/broker/org/agentos/lab/ProactiveCron.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventBus.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventContext.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java \
 system/assistant/broker/org/agentos/lab/EventExecutionScope.java \
 system/assistant/broker/org/agentos/lab/EventOutcome.java \
 system/assistant/broker/org/agentos/lab/EventReach.java \
 system/assistant/broker/org/agentos/lab/WakeState.java \
 system/assistant/broker/org/agentos/lab/EventTurn.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventSources.java \
 system/assistant/broker/org/agentos/lab/ConnectorSafety.java \
 system/assistant/broker/org/agentos/lab/DeviceContextGate.java \
 system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
 system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventStore.java \
 system/assistant/broker/org/agentos/lab/ProactiveDecisionCoordinator.java \
 system/assistant/broker/org/agentos/lab/ProactiveEvents.java \
 system/assistant/broker/org/agentos/lab/SessionRemovals.java \
 system/assistant/broker/org/agentos/lab/CleanupWork.java \
 system/assistant/broker/org/agentos/lab/WorkspaceAdmissions.java \
 system/assistant/broker/org/agentos/lab/SpotifyApproval.java \
 system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
 system/assistant/broker/org/agentos/lab/PhoneAskUser.java \
 system/assistant/broker/org/agentos/lab/TakuProxyRelay.java \
 system/assistant/broker/org/agentos/lab/TakuCreditsCatalog.java \
 system/assistant/broker/org/agentos/lab/Connectors.java \
 system/assistant/broker/org/agentos/lab/ConnectorFeed.java \
 system/assistant/broker/org/agentos/lab/PhoneGenUi.java \
 system/assistant/broker/org/agentos/lab/FeedAgent.java \
 system/assistant/broker/org/agentos/lab/GenUiGuide.java \
 system/assistant/broker/org/agentos/lab/FeedTurns.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/broker/org/agentos/lab/ConnectorTools.java \
 system/assistant/broker/org/agentos/lab/CardMediaPolicy.java \
 system/assistant/broker/org/agentos/lab/PinnedHttpsConnection.java \
 system/assistant/broker/org/agentos/lab/TakuServices.java \
 system/assistant/broker/org/agentos/lab/TakuServiceTools.java \
 system/assistant/broker/org/agentos/lab/ClawPipeline.java \
 system/assistant/src/org/agentos/assistant/{ClawJobs,ClawIdentity}.java \
 system/assistant/broker/org/agentos/lab/LanPrinter.java \
 system/assistant/broker/org/agentos/lab/LanPrinterTools.java \
 system/assistant/broker/org/agentos/lab/PhoneSubAgents.java \
 system/assistant/broker/org/agentos/lab/MailArgumentPrivacy.java \
 system/assistant/broker/org/agentos/lab/AgentViewProjection.java \
 system/assistant/broker/org/agentos/lab/AgentSessionReducer.java \
 system/assistant/broker/org/agentos/lab/SessionEvents.java \
 system/assistant/broker/org/agentos/lab/UiCardRequest.kt \
 system/assistant/broker/org/agentos/lab/MainReplyStream.kt \
 system/assistant/broker/org/agentos/lab/MainReplySession.kt \
 system/assistant/broker/org/agentos/lab/ThreadListOrder.java \
 system/assistant/broker/org/agentos/lab/AgentViews.kt \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeTestDoubles.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeHostServer.java \
 system/assistant/tests/main-reply/org/agentos/lab/MainReplyHostAdapters.java \
 system/assistant/tests/main-reply/android/system/Os.java \
 system/assistant/tests/org/agentos/lab/ThreadListOrderTest.java \
 system/assistant/tests/org/agentos/lab/AgentViewProjectionTest.java \
 system/assistant/tests/agent-view-routing/org/agentos/lab/AgentViewRoutingHostTest.java
task_classpath="$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -Dmain.reply.test.root="$task_out/state" -cp "$task_classpath" \
 org.agentos.lab.AgentViewRoutingHostTest "$@"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_classpath" org.agentos.lab.AgentViewProjectionTest

"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_classpath" org.agentos.lab.ThreadListOrderTest
