#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
python3 system/audio-engine/tests/EntryPointSecurityTest.py
source scripts/android-env.sh
source scripts/kotlin-env.sh
# Each run builds in its own temporary directory and leaves nothing behind (AGENTS.md).
TESTS=$(mktemp -d)
trap 'rm -rf "$TESTS"' EXIT
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/client/org/agentos/audio/SpeechChunks.kt system/audio-engine/src/org/agentos/audio/FileSpeechSegments.kt system/audio-engine/src/org/agentos/audio/ModelSlot.kt system/audio-engine/tests/ModelSlotTest.kt system/audio-engine/src/org/agentos/audio/TimeStretch.kt system/audio-engine/tests/TimeStretchTest.kt system/audio-engine/src/org/agentos/audio/RouteGate.kt system/audio-engine/src/org/agentos/audio/FeedGate.kt system/audio-engine/src/org/agentos/audio/Uninterruptible.kt system/audio-engine/src/org/agentos/audio/DictationPolicy.kt system/audio-engine/src/org/agentos/audio/PcmLevelMeter.kt system/audio-engine/src/org/agentos/audio/WhisperPcmRanges.kt system/audio-engine/src/org/agentos/audio/WhisperSignalGate.kt system/audio-engine/tests/RuntimeTest.kt system/audio-engine/tests/ConcurrencyTest.kt system/audio-engine/tests/DictationRuntimeTest.kt system/audio-engine/tests/DictationPolicyTest.kt system/audio-engine/tests/FalDictationRealtimeTest.kt -include-runtime -jvm-target 17 -d $TESTS/runtime.jar
"$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.RuntimeTestKt
"$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.ConcurrencyTestKt
"$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.ModelSlotTestKt
"$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.TimeStretchTestKt
"$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.DictationRuntimeTestKt
"$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.DictationPolicyTestKt
"$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.FalDictationRealtimeTestKt
JSON_JAR=$(python3 scripts/pinned_json_jar.py)
"$KOTLINC" system/audio-engine/src/org/agentos/audio/RecordingPolicy.kt system/audio-engine/src/org/agentos/audio/RecordingSession.kt system/audio-engine/tests/RecordingPolicyTest.kt system/audio-engine/tests/RecordingRunControllerTest.kt -include-runtime -jvm-target 17 -d $TESTS/recording-policy.jar
"$JDK/bin/java" -cp $TESTS/recording-policy.jar org.agentos.audio.RecordingPolicyTestKt
"$JDK/bin/java" -cp "$TESTS/recording-policy.jar" org.agentos.audio.RecordingRunControllerTestKt
# The production socket exchange and recording gate with a scripted broker.
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/AudioContract.kt \
  system/audio-engine/src/org/agentos/audio/{EngineConfig,ConfigDiagnostics,RecordingConfigGate,RecordingSession,RecordingEvents}.kt \
  system/audio-engine/tests/config/*.kt -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -d "$TESTS/config.jar"
"$JDK/bin/java" -cp "$TESTS/config.jar:$JSON_JAR" org.agentos.audio.ConfigTestKt
# Execute the real recording dispatch and index against fake lock-state and capture controls.
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/RecordingPolicy.kt system/audio-engine/src/org/agentos/audio/RecordingEvents.kt system/audio-engine/src/org/agentos/audio/Recording{Index,Recall}.kt system/audio-engine/src/org/agentos/audio/RecordingAccess.kt system/audio-engine/tests/recording-access/*.kt -classpath $JSON_JAR -include-runtime -jvm-target 17 -nowarn -d $TESTS/recording-access.jar
"$JDK/bin/java" -cp $TESTS/recording-access.jar:$JSON_JAR org.agentos.audio.RecordingAccessTestKt
"$KOTLINC" system/audio-engine/src/org/agentos/audio/RecordingPolicy.kt system/audio-engine/src/org/agentos/audio/RecordingEvents.kt system/audio-engine/src/org/agentos/audio/Recording{Index,Recall}.kt system/audio-engine/tests/RecordingIndexTest.kt -classpath $JSON_JAR -include-runtime -jvm-target 17 -d $TESTS/recording-index.jar
"$JDK/bin/java" -cp $TESTS/recording-index.jar:$JSON_JAR org.agentos.audio.RecordingIndexTestKt
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt system/audio-engine/src/org/agentos/audio/AudioParameters.kt system/audio-engine/client/org/agentos/audio/AudioOpenParams.kt system/audio-engine/tests/MossWireProtocolTest.kt system/audio-engine/tests/AudioParametersLiveTest.kt -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -d $TESTS/moss.jar
"$JDK/bin/java" -cp $TESTS/moss.jar:"$JSON_JAR" org.agentos.audio.MossWireProtocolTestKt
"$JDK/bin/java" -cp $TESTS/moss.jar:"$JSON_JAR" org.agentos.audio.AudioParametersLiveTestKt
# Hey Taku: queue, keywords, capture claimed once and expiring, the session's opening, greetings per provider,
# runtime states, listener and yield decisions, Stop/Pause per boot and force-stop detection (pure).
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/WakePolicy.kt \
  system/audio-engine/src/org/agentos/audio/LiveGreeting.kt system/audio-engine/tests/WakePolicyTest.kt \
  -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/wake.jar
"$JDK/bin/java" -cp $TESTS/wake.jar:"$JSON_JAR" org.agentos.audio.WakePolicyTestKt
# Live communication-route rules: headset arrival, removal fallback, platform switches (device types only).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveAudioRoute.kt system/audio-engine/tests/LiveAudioRouteTest.kt \
  -classpath "$ANDROID_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-route.jar
"$JDK/bin/java" -cp $TESTS/live-route.jar org.agentos.audio.LiveAudioRouteTestKt
# The real LiveAudioIo route handling against a scriptable AudioManager: callback order, refused
# selections, late apply, and release after the opening device was unplugged.
"$KOTLINC" system/audio-engine/tests/live-audio-io/fakes/*.kt system/audio-engine/tests/live-audio-io/LiveAudioIoRouteTest.kt \
  system/audio-engine/tests/live-audio-io/LiveAudioIoCaptureTest.kt \
  system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/LiveAudioIo.kt system/audio-engine/src/org/agentos/audio/LiveCaptureClock.kt \
  system/audio-engine/src/org/agentos/audio/LiveAudioRoute.kt system/audio-engine/src/org/agentos/audio/LiveDuplex.kt \
  system/audio-engine/src/org/agentos/audio/AudioCapabilities.kt \
  -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-audio-io.jar
"$JDK/bin/java" -cp $TESTS/live-audio-io.jar:"$JSON_JAR" org.agentos.audio.LiveAudioIoRouteTestKt
"$JDK/bin/java" -cp $TESTS/live-audio-io.jar:"$JSON_JAR" org.agentos.audio.LiveAudioIoCaptureTestKt
# Live connect timing hooks against the real OkHttp 4.12 jar (WebSocket calls ignore EventListener).
python3 system/audio-engine/network/prepare.py
LIVE_HTTP_CP="system/audio-engine/out/network/okhttp-4.12.0.jar:system/audio-engine/out/network/okio-jvm-3.6.0.jar"
"$KOTLINC" system/audio-engine/tests/live-http/*.kt system/audio-engine/src/org/agentos/audio/LiveConnectTiming.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectHttp.kt -classpath "$LIVE_HTTP_CP" -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-http.jar
"$JDK/bin/java" -cp "$TESTS/live-http.jar:$LIVE_HTTP_CP" org.agentos.audio.LiveConnectHttpTestKt
# MossLiveDriver control flow against Android/socket/media fakes (CON-373 R1 regressions).
"$KOTLINC" system/audio-engine/tests/live-driver/fakes/*.kt system/audio-engine/tests/live-driver/MossLiveDriverTest.kt system/audio-engine/tests/live-driver/MossLiveConnectTest.kt \
  system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt \
  system/audio-engine/src/org/agentos/audio/MossLiveDriver.kt system/audio-engine/src/org/agentos/audio/LiveDevicePrivacy.kt \
  system/audio-engine/src/org/agentos/audio/WakePolicy.kt system/audio-engine/src/org/agentos/audio/LiveGreeting.kt \
  system/audio-engine/src/org/agentos/audio/LiveLink.kt system/audio-engine/tests/live-driver/MossLiveReconnectTest.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectTiming.kt system/audio-engine/src/org/agentos/audio/LiveDuplex.kt \
  system/audio-engine/src/org/agentos/audio/AudioParameters.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectCuePolicy.kt system/audio-engine/tests/live-driver/MossLiveCueTest.kt \
  -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/moss-driver.jar
"$JDK/bin/java" -cp $TESTS/moss-driver.jar:"$JSON_JAR" org.agentos.audio.MossLiveDriverTestKt
"$JDK/bin/java" -cp $TESTS/moss-driver.jar:"$JSON_JAR" org.agentos.audio.MossLiveConnectTestKt
"$JDK/bin/java" -cp $TESTS/moss-driver.jar:"$JSON_JAR" org.agentos.audio.MossLiveReconnectTestKt
"$JDK/bin/java" -cp $TESTS/moss-driver.jar:"$JSON_JAR" org.agentos.audio.MossLiveCueTestKt
# Gemini Live and Grok Voice: late silent context and silent stop against the same socket/media fakes (CON509-M2/M3).
"$KOTLINC" system/audio-engine/tests/live-driver/fakes/*.kt system/audio-engine/tests/live-driver-basic/fakes/*.kt \
  system/audio-engine/tests/live-driver-basic/BasicLiveContextTest.kt \
  system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt \
  system/audio-engine/src/org/agentos/audio/GeminiLiveDriver.kt system/audio-engine/src/org/agentos/audio/GrokLiveDriver.kt \
  system/audio-engine/src/org/agentos/audio/LiveDevicePrivacy.kt system/audio-engine/src/org/agentos/audio/LiveLink.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectCuePolicy.kt system/audio-engine/src/org/agentos/audio/LiveDuplex.kt \
  system/audio-engine/src/org/agentos/audio/WakePolicy.kt system/audio-engine/src/org/agentos/audio/LiveGreeting.kt \
  -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/basic-driver.jar
"$JDK/bin/java" -cp $TESTS/basic-driver.jar:"$JSON_JAR" org.agentos.audio.BasicLiveContextTestKt
# Live connect feedback: start cue once per session, dialing pulse rhythm, silence before capture (pure policy).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveConnectCuePolicy.kt system/audio-engine/tests/LiveConnectCuePolicyTest.kt -include-runtime -jvm-target 17 -d $TESTS/connect-cue.jar
"$JDK/bin/java" -cp $TESTS/connect-cue.jar org.agentos.audio.LiveConnectCuePolicyTestKt
# Live capture gaps: a single worker stall is survivable, recurring stalls end the session.
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/LiveCaptureClock.kt \
  system/audio-engine/tests/LiveCaptureClockTest.kt -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-capture-clock.jar
"$JDK/bin/java" -cp $TESTS/live-capture-clock.jar org.agentos.audio.LiveCaptureClockTestKt
# Screen-share FLAG_SECURE mask decisions and staged probe-resource cleanup (pure policy).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveSecureMask.kt system/audio-engine/tests/LiveSecureMaskTest.kt -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-secure-mask.jar
"$JDK/bin/java" -cp $TESTS/live-secure-mask.jar org.agentos.audio.LiveSecureMaskTestKt
# Live screen sharing: protected and unknown apps in front mask the share (pure policy).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveScreenPolicy.kt system/audio-engine/tests/LiveScreenPolicyTest.kt -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-screen-policy.jar
"$JDK/bin/java" -cp $TESTS/live-screen-policy.jar org.agentos.audio.LiveScreenPolicyTestKt
# Live foreground promotions are owned per client (pure bookkeeping).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LivePromotions.kt system/audio-engine/tests/LivePromotionsTest.kt -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-promotions.jar
"$JDK/bin/java" -cp $TESTS/live-promotions.jar org.agentos.audio.LivePromotionsTestKt
# MOSS-Live connection state machine (pure reducer).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveLink.kt system/audio-engine/tests/LiveLinkTest.kt -include-runtime -jvm-target 17 -d $TESTS/live-link.jar
"$JDK/bin/java" -cp $TESTS/live-link.jar org.agentos.audio.LiveLinkTestKt
# Open-access provider gate and settings decode (configureWake, wakeControl and the wake gate) against Android/broker fakes.
"$KOTLINC" system/audio-engine/tests/open-access/*.kt system/audio-engine/src/org/agentos/audio/{WakePolicy,RecordingPolicy}.kt \
  system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt \
  system/audio-engine/src/org/agentos/audio/AudioSettings.kt system/audio-engine/src/org/agentos/audio/AudioHomeRequests.kt \
  system/audio-engine/src/org/agentos/audio/DictationPolicy.kt \
  -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/open-access.jar
"$JDK/bin/java" -cp $TESTS/open-access.jar:"$JSON_JAR" org.agentos.audio.AudioOpenAccessProviderTestKt
# The Taku Audio page's request order: a focus refresh that arrives during a request is read once after it.
"$JDK/bin/java" -cp $TESTS/open-access.jar:"$JSON_JAR" org.agentos.audio.AudioHomeRequestsTestKt
# Real source selection, configuration callbacks and PCM mixing on a scripted audio system.
REC=system/audio-engine/src/org/agentos/audio
"$KOTLINC" system/audio-engine/tests/recording-inputs/*.kt "$REC"/Recording{Session,Events,Monitor,Inputs,Index,Recall,Policy,Timeline,Vad,Asr,Metrics}.kt "$REC/SpeechSlices.kt" \
  -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d "$TESTS/recording-inputs.jar"
"$JDK/bin/java" -cp "$TESTS/recording-inputs.jar:$JSON_JAR" org.agentos.audio.TestKt
