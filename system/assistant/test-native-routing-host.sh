#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
source scripts/task-broker.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-native-routing.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json.jar"
python3 scripts/fetch-host-json.py "$task_json"

# Android framework types are linked only; socket/UI methods are not called in this host test.
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/PhoneSubAgents.java \
 system/assistant/broker/org/agentos/lab/BillSplitCalculator.java \
 system/assistant/broker/org/agentos/lab/PaymentNotificationParser.java \
 system/assistant/broker/org/agentos/lab/PaymentSplitTool.java \
 system/assistant/broker/org/agentos/lab/PhoneVenmo.java \
 system/assistant/broker/org/agentos/lab/PhoneTextInput.java \
 system/assistant/broker/org/agentos/lab/SessionRemovalRuntime.java \
 system/assistant/broker/org/agentos/lab/ThreadListOrder.java \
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
 system/assistant/broker/org/agentos/lab/UiCardRequest.kt \
 system/assistant/broker/org/agentos/lab/FoodDeliveryTool.java \
 system/assistant/broker/org/agentos/lab/PhoneVault.kt \
 system/assistant/broker/org/agentos/lab/VaultSecretScrubber.kt \
 system/assistant/tests/vault/org/agentos/lab/VaultTransportHostAdapters.java \
 system/assistant/broker/org/agentos/lab/RedditPhoneActions.java \
 system/assistant/broker/org/agentos/lab/RedditSearchProxy.java \
 system/assistant/broker/org/agentos/lab/CalendarBridge.java \
 system/assistant/broker/org/agentos/lab/CallsBridge.java \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/PhotosBridge.java \
 system/assistant/broker/org/agentos/lab/ClockBridge.java \
 system/assistant/broker/org/agentos/lab/DeviceSettingsBridge.java \
 system/assistant/broker/org/agentos/lab/{P3CapabilityBridge,CalculatorBridge,UpdaterBridge,BackupBridge}.java \
 system/assistant/broker/org/agentos/lab/FilesBridge.java \
 system/assistant/broker/org/agentos/lab/ContactsBridge.java \
 system/assistant/broker/org/agentos/lab/SmsBridge.java \
 system/assistant/broker/org/agentos/lab/NotificationsBridge.java \
 system/assistant/broker/org/agentos/lab/MediaBridge.java \
 system/assistant/broker/org/agentos/lab/WeatherBridge.java \
 system/assistant/broker/org/agentos/lab/RecorderBridge.java \
 system/assistant/broker/org/agentos/lab/CameraBridge.java \
 system/assistant/broker/org/agentos/lab/QuickActionsBridge.java \
 system/assistant/broker/org/agentos/lab/QuickActionsCapture.java \
 system/assistant/src/org/agentos/assistant/QuickActionsLogic.java \
 system/assistant/broker/org/agentos/lab/AppsBridge.java \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/broker/org/agentos/lab/TurnStep.java \
 system/assistant/broker/org/agentos/lab/AgentSessionReducer.java \
 system/assistant/broker/org/agentos/lab/ImeReplyError.java \
 system/assistant/broker/org/agentos/lab/MagpieGatewayAuth.java \
 system/assistant/broker/org/agentos/lab/AgyGemini.java \
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
 system/assistant/broker/org/agentos/lab/SystemAiSettings.java \
 system/assistant/broker/org/agentos/lab/AiPolicy.java \
 system/assistant/broker/org/agentos/lab/WorkspaceTextFiles.kt \
 system/assistant/broker/org/agentos/lab/SessionEvents.java \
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
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeTestDoubles.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeHostServer.java \
 system/assistant/tests/native-routing/org/agentos/lab/VaultTaskBrokerHostAdapter.java \
 system/assistant/tests/native-routing/org/agentos/lab/AgentViewsTestDouble.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeRoutingTest.java \
 system/assistant/tests/org/agentos/lab/TravelPlanTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeSocketTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeFamilyRoutingTest.java \
 system/assistant/tests/lan-printer/org/agentos/lab/PrinterSim.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeLanPrinterTest.java
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeRoutingTest | tee "$task_out/result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.TravelPlanTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeFamilyRoutingTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeSocketTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeLanPrinterTest | tee -a "$task_out/result.txt"
mkdir -p "$task_out/task-ownership"
compile_jvm "$task_out/task-ownership" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/BuiltinMcpConfig.java \
 system/assistant/broker/org/agentos/lab/CodexAppServer.java \
 system/assistant/broker/org/agentos/lab/ModelRefusals.java \
 system/assistant/broker/org/agentos/lab/TurnFailure.java \
 system/assistant/broker/org/agentos/lab/ScreenScreenshotWindow.java \
 system/assistant/broker/org/agentos/lab/MagpieWorkerRelay.java \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/broker/org/agentos/lab/LiveTaskProgress.java \
 system/assistant/broker/org/agentos/lab/PhoneSubAgents.java \
 system/assistant/broker/org/agentos/lab/BillSplitCalculator.java \
 system/assistant/broker/org/agentos/lab/PaymentNotificationParser.java \
 system/assistant/broker/org/agentos/lab/PaymentSplitTool.java \
 system/assistant/broker/org/agentos/lab/PhoneVenmo.java \
 system/assistant/broker/org/agentos/lab/SessionRemovalRuntime.java \
 system/assistant/broker/org/agentos/lab/ThreadListOrder.java \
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
 system/assistant/broker/org/agentos/lab/DeviceContextGate.java \
 system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
 system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventStore.java \
 system/assistant/broker/org/agentos/lab/ProactiveDecisionCoordinator.java \
 system/assistant/broker/org/agentos/lab/ProactiveEvents.java \
 system/assistant/broker/org/agentos/lab/SessionRemovals.java \
 system/assistant/broker/org/agentos/lab/CleanupWork.java \
 system/assistant/broker/org/agentos/lab/BoundedUtf8.java \
 system/assistant/broker/org/agentos/lab/AgentAccount.java \
 system/assistant/broker/org/agentos/lab/PhoneNetwork.java \
 system/assistant/broker/org/agentos/lab/VideoUnderstandClient.java \
 system/assistant/broker/org/agentos/lab/LocationBridge.java \
 system/assistant/broker/org/agentos/lab/TravelPlan.java \
 system/assistant/broker/org/agentos/lab/TravelPlanBridge.java \
 system/assistant/broker/org/agentos/lab/MemoryChoice.java \
 system/assistant/broker/org/agentos/lab/LibraryChanges.java \
 system/assistant/broker/org/agentos/lab/GeneratedFiles.java \
 system/assistant/broker/org/agentos/lab/TurnMedia.java \
 system/assistant/broker/org/agentos/lab/SongAccess.java \
 system/assistant/broker/org/agentos/lab/NativeBridge.java \
 system/assistant/broker/org/agentos/lab/NotebookNoteTool.java \
 system/ai/client/org/agentos/ai/NotebookSocialSource.java \
 system/assistant/broker/org/agentos/lab/UiCardRequest.kt \
 system/assistant/broker/org/agentos/lab/FoodDeliveryTool.java \
 system/assistant/broker/org/agentos/lab/PhoneVault.kt \
 system/assistant/broker/org/agentos/lab/VaultSecretScrubber.kt \
 system/assistant/tests/vault/org/agentos/lab/VaultTransportHostAdapters.java \
 system/assistant/broker/org/agentos/lab/RedditPhoneActions.java \
 system/assistant/broker/org/agentos/lab/RedditSearchProxy.java \
 system/assistant/broker/org/agentos/lab/CalendarBridge.java \
 system/assistant/broker/org/agentos/lab/CallsBridge.java \
 system/assistant/broker/org/agentos/lab/NativeProviderCall.java \
 system/assistant/broker/org/agentos/lab/PhotosBridge.java \
 system/assistant/broker/org/agentos/lab/ClockBridge.java \
 system/assistant/broker/org/agentos/lab/DeviceSettingsBridge.java \
 system/assistant/broker/org/agentos/lab/{P3CapabilityBridge,CalculatorBridge,UpdaterBridge,BackupBridge}.java \
 system/assistant/broker/org/agentos/lab/FilesBridge.java \
 system/assistant/broker/org/agentos/lab/ContactsBridge.java \
 system/assistant/broker/org/agentos/lab/SmsBridge.java \
 system/assistant/broker/org/agentos/lab/NotificationsBridge.java \
 system/assistant/broker/org/agentos/lab/MediaBridge.java \
 system/assistant/broker/org/agentos/lab/WeatherBridge.java \
 system/assistant/broker/org/agentos/lab/RecorderBridge.java \
 system/assistant/broker/org/agentos/lab/CameraBridge.java \
 system/assistant/broker/org/agentos/lab/QuickActionsBridge.java \
 system/assistant/broker/org/agentos/lab/QuickActionsCapture.java \
 system/assistant/src/org/agentos/assistant/QuickActionsLogic.java \
 system/assistant/broker/org/agentos/lab/AppsBridge.java \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/broker/org/agentos/lab/TurnStep.java \
 system/assistant/broker/org/agentos/lab/AgentSessionReducer.java \
 system/assistant/broker/org/agentos/lab/ImeReplyError.java \
 system/assistant/broker/org/agentos/lab/MagpieGatewayAuth.java \
 system/assistant/broker/org/agentos/lab/AgyGemini.java \
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
 system/assistant/broker/org/agentos/lab/SystemAiSettings.java \
 system/assistant/broker/org/agentos/lab/AiPolicy.java \
 system/assistant/broker/org/agentos/lab/WorkspaceTextFiles.kt \
 system/assistant/broker/org/agentos/lab/SessionEvents.java \
 system/assistant/broker/org/agentos/lab/WorkspaceAdmissions.java \
 system/assistant/broker/org/agentos/lab/SpotifyApproval.java \
 system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
 system/assistant/broker/org/agentos/lab/PhoneAskUser.java \
 system/assistant/broker/org/agentos/lab/TakuProxyRelay.java \
 system/assistant/broker/org/agentos/lab/TakuCreditsCatalog.java \
 system/assistant/broker/org/agentos/lab/Connectors.java \
 system/assistant/broker/org/agentos/lab/ConnectorFeed.java \
 system/assistant/broker/org/agentos/lab/PhoneGenUi.java \
 system/assistant/broker/org/agentos/lab/ConnectorSafety.java \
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
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeTestDoubles.java \
 system/assistant/tests/native-routing/org/agentos/lab/AgentViewsTestDouble.java \
 system/assistant/tests/native-routing/org/agentos/lab/CodexTaskOwnershipTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/LiveTaskProgressTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/ModelRefusalsTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/CodexModelDefaultTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/CodexSignInTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeCallDispatchTest.java \
 system/assistant/tests/org/agentos/lab/AccountStateTest.java
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/task-ownership:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.CodexTaskOwnershipTest | tee "$task_out/task-ownership-result.txt"
"$JDK/bin/java" -cp "$task_out/task-ownership:$task_json" org.agentos.lab.LiveTaskProgressTest | tee -a "$task_out/task-ownership-result.txt"
"$JDK/bin/java" -cp "$task_out/task-ownership:$task_json" org.agentos.lab.ModelRefusalsTest | tee -a "$task_out/task-ownership-result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/task-ownership:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.CodexModelDefaultTest | tee -a "$task_out/task-ownership-result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/task-ownership:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.CodexSignInTest | tee -a "$task_out/task-ownership-result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/task-ownership:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeCallDispatchTest | tee -a "$task_out/task-ownership-result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/task-ownership:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.AccountStateTest | tee -a "$task_out/task-ownership-result.txt"

# Compile the production broker to catch drift in the native screen lease and callback adapters.
compile_jvm "$task_out/dining" "$task_json:$ANDROID_JAR:$TASK_BROKER_LIBRARIES" \
 "${TASK_BROKER_SOURCES[@]}" \
 system/assistant/src/org/agentos/assistant/DiningPollBookingFlow.java \
 system/assistant/src/org/agentos/assistant/DiningRestaurantIdentity.java \
 system/assistant/src/org/agentos/assistant/{TaskDetails,LegacyMenuFrame}.kt \
 system/assistant/src/org/agentos/assistant/{AgentGatewayProtocol,GatewayAdmission,PanelProtocol,ConnectorsRequest}.kt \
 system/assistant/src/org/agentos/assistant/{ComposerPlugins,ComposerPreferences,ComposerQuote}.kt \
 system/assistant/src/org/agentos/assistant/FigurinePackage.java \
 system/assistant/tests/native-routing/org/agentos/assistant/DiningWatchFixture.java \
 system/assistant/tests/native-routing/org/agentos/lab/DiningBrokerTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/EventRecoveryTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/P3PhoneDispatchTest.java
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/dining:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" \
 org.agentos.lab.DiningBrokerTest | tee "$task_out/dining-result.txt"
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/dining:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" \
 org.agentos.lab.P3PhoneDispatchTest
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/dining:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES" \
 org.agentos.lab.EventRecoveryTest

# The same production broker, with only the Weather app and the Android user lookup behind it doubled.
mkdir -p "$task_out/event-dispatch"
event_cp="$task_out/dining:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES"
"$JDK/bin/javac" --release 17 -cp "$event_cp" -d "$task_out/event-dispatch" system/assistant/tests/event-dispatch/org/agentos/lab/*.java
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/event-dispatch:$event_cp" org.agentos.lab.EventDispatchTest

mkdir -p "$task_out/observed-action"

# Reuse the compiled production broker with an isolated Android playback state double.
mkdir -p "$task_out/spotify"
spotify_cp="$task_out/dining:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar:$TASK_BROKER_LIBRARIES"
"$JDK/bin/javac" --release 17 -cp "$spotify_cp" -d "$task_out/spotify" \
 system/assistant/tests/native-routing/android/media/session/PlaybackState.java \
 system/assistant/tests/native-routing/org/agentos/lab/SpotifyPlaybackTest.java
"$JDK/bin/java" -cp "$task_out/spotify:$spotify_cp" org.agentos.lab.SpotifyPlaybackTest | tee "$task_out/spotify-result.txt"
