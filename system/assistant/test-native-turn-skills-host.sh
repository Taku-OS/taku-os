#!/bin/bash
# Exercise the real native turn/context/skill path against a local stdio RPC fixture.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/native-turn-skills-host"
task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/BuiltinMcpConfig.java \
 system/assistant/broker/org/agentos/lab/CodexAppServer.java \
 system/assistant/broker/org/agentos/lab/PhoneNetwork.java \
 system/assistant/broker/org/agentos/lab/FeedTurns.java \
 system/assistant/broker/org/agentos/lab/ModelRefusals.java \
 system/assistant/broker/org/agentos/lab/TurnFailure.java \
 system/assistant/broker/org/agentos/lab/MagpieGatewayAuth.java \
 system/assistant/broker/org/agentos/lab/ScreenScreenshotWindow.java \
 system/assistant/broker/org/agentos/lab/MagpieWorkerRelay.java \
 system/assistant/broker/org/agentos/lab/TaskExecution.java \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/broker/org/agentos/lab/GeneratedFiles.java \
 system/assistant/broker/org/agentos/lab/LiveTaskProgress.java \
 system/assistant/broker/org/agentos/lab/HarnessContext.java \
 system/assistant/broker/org/agentos/lab/GenUiGuide.java \
 system/memory/src/org/agentos/memory/RecallRequest.java \
 system/assistant/broker/org/agentos/lab/ProactiveCron.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventBus.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventContext.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java \
 system/assistant/broker/org/agentos/lab/EventExecutionScope.java \
 system/assistant/broker/org/agentos/lab/EventOutcome.java \
 system/assistant/broker/org/agentos/lab/EventReach.java \
 system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
 system/assistant/broker/org/agentos/lab/WakeState.java \
 system/assistant/broker/org/agentos/lab/EventTurn.java \
 system/assistant/broker/org/agentos/lab/SensitiveActionConfirmation.java \
 system/assistant/broker/org/agentos/lab/SmsConfirmation.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventSources.java \
 system/assistant/broker/org/agentos/lab/ConnectorSafety.java \
 system/assistant/broker/org/agentos/lab/DeviceContextGate.java \
 system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
 system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventStore.java \
 system/assistant/broker/org/agentos/lab/ProactiveDecisionCoordinator.java \
 system/assistant/broker/org/agentos/lab/ProactiveEvents.java \
 system/assistant/broker/org/agentos/lab/HarnessStore.java \
 system/assistant/broker/org/agentos/lab/AgentSkills.java \
 system/assistant/broker/org/agentos/lab/BuiltinSkillUpdate.java \
 system/assistant/tests/native-turn-skills/android/system/Os.java \
 system/assistant/tests/native-turn-skills/org/agentos/lab/*.java
# The fixture redirects the final AgentSkills.HOME for each rig. Keep those reads interpreted
# so the JVM cannot fold the path from an earlier rig into compiled code.
"$JDK/bin/java" -Xint -cp "$task_out/classes:$task_json" org.agentos.lab.NativeTurnSkillsTest | tee "$task_out/result.txt"
