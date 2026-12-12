#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
python3 system/audio-engine/tests/EntryPointSecurityTest.py
source scripts/android-env.sh
source scripts/kotlin-env.sh
mkdir -p system/audio-engine/out/tests
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/client/org/agentos/audio/SpeechChunks.kt system/audio-engine/src/org/agentos/audio/FileSpeechSegments.kt system/audio-engine/src/org/agentos/audio/RouteGate.kt system/audio-engine/src/org/agentos/audio/FeedGate.kt system/audio-engine/src/org/agentos/audio/Uninterruptible.kt system/audio-engine/src/org/agentos/audio/DictationPolicy.kt system/audio-engine/src/org/agentos/audio/PcmLevelMeter.kt system/audio-engine/src/org/agentos/audio/WhisperPcmRanges.kt system/audio-engine/src/org/agentos/audio/WhisperSignalGate.kt system/audio-engine/tests/RuntimeTest.kt system/audio-engine/tests/ConcurrencyTest.kt system/audio-engine/tests/DictationRuntimeTest.kt system/audio-engine/tests/DictationPolicyTest.kt system/audio-engine/tests/FalDictationRealtimeTest.kt -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/runtime.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.RuntimeTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.ConcurrencyTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.DictationRuntimeTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.DictationPolicyTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.FalDictationRealtimeTestKt
# MOSS-Live wire format uses org.json; host runs pin the same JSON jar as the assistant host tests.
python3 - system/audio-engine/out/tests <<'PY'
import hashlib,pathlib,sys,urllib.request
p=pathlib.Path(sys.argv[1])/'json-20240303.jar'
digest='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest()!=digest:
 b=urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar',timeout=30).read()
 assert hashlib.sha256(b).hexdigest()==digest
 p.write_bytes(b)
PY
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt system/audio-engine/src/org/agentos/audio/AudioParameters.kt system/audio-engine/client/org/agentos/audio/AudioOpenParams.kt system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt system/audio-engine/tests/MossWireProtocolTest.kt system/audio-engine/tests/AudioParametersLiveTest.kt system/audio-engine/tests/StandbyVadBufferTest.kt -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/moss.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossWireProtocolTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.AudioParametersLiveTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.StandbyVadBufferTestKt
# Ear: reader/inference queue, restore decision, hit cue, front-end counters, presets and wake attach.
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/Ear.kt \
  system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt system/audio-engine/src/org/agentos/audio/LiveConnectCuePolicy.kt system/audio-engine/tests/EarTest.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/ear.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/ear.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.EarTestKt
# Live/wake transition log: ring, dedupe, restart readback (Context is linked, never called).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveTransitionLog.kt system/audio-engine/tests/LiveTransitionLogTest.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar:"$ANDROID_JAR" -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/transition-log.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/transition-log.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.LiveTransitionLogTestKt
# Live communication-route rules: headset arrival, removal fallback, platform switches (device types only).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveAudioRoute.kt system/audio-engine/tests/LiveAudioRouteTest.kt \
  -classpath "$ANDROID_JAR" -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-route.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-route.jar org.agentos.audio.LiveAudioRouteTestKt
# The real LiveAudioIo route handling against a scriptable AudioManager: callback order, refused
# selections, late apply, and release after the opening device was unplugged.
"$KOTLINC" system/audio-engine/tests/live-audio-io/fakes/*.kt system/audio-engine/tests/live-audio-io/LiveAudioIoRouteTest.kt \
  system/audio-engine/tests/live-audio-io/LiveAudioIoCaptureTest.kt \
  system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/LiveAudioIo.kt system/audio-engine/src/org/agentos/audio/LiveCaptureClock.kt \
  system/audio-engine/src/org/agentos/audio/LiveAudioRoute.kt -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-audio-io.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-audio-io.jar org.agentos.audio.LiveAudioIoRouteTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-audio-io.jar org.agentos.audio.LiveAudioIoCaptureTestKt
# Live connect timing hooks against the real OkHttp 4.12 jar (WebSocket calls ignore EventListener).
python3 system/audio-engine/network/prepare.py
LIVE_HTTP_CP="system/audio-engine/out/network/okhttp-4.12.0.jar:system/audio-engine/out/network/okio-jvm-3.6.0.jar"
"$KOTLINC" system/audio-engine/tests/live-http/*.kt system/audio-engine/src/org/agentos/audio/LiveConnectTiming.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectHttp.kt -classpath "$LIVE_HTTP_CP" -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-http.jar
"$JDK/bin/java" -cp "system/audio-engine/out/tests/live-http.jar:$LIVE_HTTP_CP" org.agentos.audio.LiveConnectHttpTestKt
# MossLiveDriver control flow against Android/socket/media fakes (CON-373 R1 regressions).
"$KOTLINC" system/audio-engine/tests/live-driver/fakes/*.kt system/audio-engine/tests/live-driver/robot/*.kt system/audio-engine/tests/live-driver/MossLiveDriverTest.kt system/audio-engine/tests/live-driver/MossLiveConnectTest.kt \
  system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt \
  system/audio-engine/src/org/agentos/audio/MossLiveDriver.kt system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt \
  system/audio-engine/src/org/agentos/audio/LiveLink.kt system/audio-engine/tests/live-driver/MossLiveReconnectTest.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectTiming.kt \
  system/audio-engine/src/org/agentos/audio/AudioParameters.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectCuePolicy.kt system/audio-engine/tests/live-driver/MossLiveCueTest.kt \
  system/audio-engine/src/org/agentos/audio/RobotProtocol.kt system/audio-engine/src/org/agentos/audio/RobotSettings.kt \
  system/audio-engine/src/org/agentos/audio/RobotWire.kt system/audio-engine/src/org/agentos/audio/LiveRobotBridge.kt \
  system/audio-engine/src/org/agentos/audio/RobotLink.kt system/audio-engine/src/org/agentos/audio/RobotStallGuard.kt \
  system/audio-engine/src/org/agentos/audio/RobotOwnership.kt \
  system/audio-engine/src/org/agentos/audio/RobotFastPath.kt system/audio-engine/tests/live-driver/MossLiveRobotTest.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/moss-driver.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveDriverTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveConnectTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveReconnectTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveCueTestKt
# Robot fast path in the driver against a scripted gateway: immediate stop, async results, lifecycle stops, standby, voice stop, stall guard,
# late poll answers of a task a newer one replaced, a cancelled task around a refused or accepted replacement (also while its own
# acceptance is on the way), what a task's end asks of the model after a refused or accepted replacement, a call answered
# while its motion runs on (a loop, a task past its wait) around cancelled, accepted, refused and lost commands and every stop,
# and the late result of such a motion: the frames the model gets when it ends by itself, and none after a stop or a replacement;
# an answer that says the motion goes on ("looping", "still executing") is ROBOT_STOPPED when a stop came before the model had it.
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveRobotTestKt
# Gemini Live and Grok Voice: late silent context and silent stop against the same socket/media fakes (CON509-M2/M3).
"$KOTLINC" system/audio-engine/tests/live-driver/fakes/*.kt system/audio-engine/tests/live-driver/robot/*.kt system/audio-engine/tests/live-driver-basic/fakes/*.kt \
  system/audio-engine/tests/live-driver-basic/BasicLiveContextTest.kt system/audio-engine/tests/live-driver-basic/GeminiLiveRobotTest.kt \
  system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt \
  system/audio-engine/src/org/agentos/audio/RobotTrace.kt system/audio-engine/src/org/agentos/audio/GeminiLiveDriver.kt system/audio-engine/src/org/agentos/audio/GeminiRobotSession.kt system/audio-engine/src/org/agentos/audio/GrokLiveDriver.kt \
  system/audio-engine/src/org/agentos/audio/LiveVideoShare.kt system/audio-engine/src/org/agentos/audio/LiveFrameBackpressure.kt \
  system/audio-engine/src/org/agentos/audio/RobotProtocol.kt system/audio-engine/src/org/agentos/audio/RobotSettings.kt \
  system/audio-engine/src/org/agentos/audio/RobotWire.kt system/audio-engine/src/org/agentos/audio/LiveRobotBridge.kt \
  system/audio-engine/src/org/agentos/audio/RobotLink.kt system/audio-engine/src/org/agentos/audio/RobotStallGuard.kt \
  system/audio-engine/src/org/agentos/audio/RobotOwnership.kt system/audio-engine/src/org/agentos/audio/RobotFastPath.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/basic-driver.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/basic-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.BasicLiveContextTestKt
# Gemini Live with video and robot mode against the scripted gateway MOSS-Live's robot test uses: the setup with and without
# robot mode (tools, schema types, rules, model id), pictures as realtimeInput.video, backpressure that drops pictures only
# and never the microphone or a tool answer, the five robot tools through the shared fast path, robot_stop on the socket
# thread, the voice, typed and emergency stop with the stop latch, the lost picture, the lock, the stall reminder as a client
# turn only while nobody speaks, and a goAway replacement, a pause and a close that stop the robot first.
"$JDK/bin/java" -cp system/audio-engine/out/tests/basic-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.GeminiLiveRobotTestKt
# Live connect feedback: start cue once per session, dialing pulse rhythm, silence before capture (pure policy).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveConnectCuePolicy.kt system/audio-engine/tests/LiveConnectCuePolicyTest.kt -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/connect-cue.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/connect-cue.jar org.agentos.audio.LiveConnectCuePolicyTestKt
# Live capture gaps: a single worker stall is survivable, recurring stalls end the session.
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/LiveCaptureClock.kt \
  system/audio-engine/tests/LiveCaptureClockTest.kt -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-capture-clock.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-capture-clock.jar org.agentos.audio.LiveCaptureClockTestKt
# Picture backpressure for a provider that takes video as JPEG pictures on the microphone's socket (Gemini Live):
# pictures are dropped, never queued, and never counted against the microphone's backlog allowance.
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveFrameBackpressure.kt system/audio-engine/tests/LiveFrameBackpressureTest.kt -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-frame-backpressure.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-frame-backpressure.jar org.agentos.audio.LiveFrameBackpressureTestKt
# Live camera: upright rotation for every sensor and grip, orientation snapping, sizes, framing, pacing (pure policy).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveCameraPolicy.kt system/audio-engine/tests/LiveCameraPolicyTest.kt -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/live-camera.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-camera.jar org.agentos.audio.LiveCameraPolicyTestKt
# Screen-share FLAG_SECURE mask decisions and staged probe-resource cleanup (pure policy).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveSecureMask.kt system/audio-engine/tests/LiveSecureMaskTest.kt -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-secure-mask.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-secure-mask.jar org.agentos.audio.LiveSecureMaskTestKt
# MOSS-Live connection state machine (pure reducer).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveLink.kt system/audio-engine/tests/LiveLinkTest.kt -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/live-link.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-link.jar org.agentos.audio.LiveLinkTestKt
# Open-access provider gate, settings decode (configureWake, wakeControl, the standby and wake patches) and `live` diagnostics against Android/broker fakes.
"$KOTLINC" system/audio-engine/tests/open-access/*.kt \
  system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/RobotTrace.kt system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt \
  system/audio-engine/src/org/agentos/audio/AudioSettings.kt system/audio-engine/src/org/agentos/audio/AudioSettingsEdits.kt system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt \
  system/audio-engine/src/org/agentos/audio/DictationPolicy.kt system/audio-engine/src/org/agentos/audio/Ear.kt \
  system/audio-engine/src/org/agentos/audio/RobotSettings.kt system/audio-engine/src/org/agentos/audio/RobotLink.kt \
  system/audio-engine/src/org/agentos/audio/RobotProtocol.kt system/audio-engine/src/org/agentos/audio/RobotOpenAccess.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/open-access.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/open-access.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.AudioOpenAccessProviderTestKt
# The Live provider capability table: each provider's row, live.providers in the settings read, robot mode following the
# selected provider's capability, and selectLiveProvider between moss-live, gemini-live and fal-grok keeping live.robot.
"$JDK/bin/java" -cp system/audio-engine/out/tests/open-access.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.LiveProviderCapabilitiesTestKt
# Robot settings (configureLiveRobot, saveRobotToken, removeRobotToken) and the `robot` method through the same provider gate.
"$JDK/bin/java" -cp system/audio-engine/out/tests/open-access.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.RobotOpenAccessTestKt
# The Taku Audio page left open while settings change elsewhere: one field per robot, standby and wake control,
# following the configuration service's pushes from the first one on, and one subscription across visits.
"$JDK/bin/java" -cp system/audio-engine/out/tests/open-access.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.AudioSettingsEditsTestKt
# audio.capabilities before the first settings snapshot: bounded wait, then the saved settings or CONFIG_UNAVAILABLE with the cause.
"$KOTLINC" system/audio-engine/src/org/agentos/audio/ConfigurationGate.kt system/audio-engine/tests/ConfigurationGateTest.kt \
  -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/configuration-gate.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/configuration-gate.jar org.agentos.audio.ConfigurationGateTestKt
# Robot remote control: the gateway client against a local gateway over the real OkHttp, the address and token rules,
# the MOSS-Live robot tools and prompt (robot mode off leaves session.update untouched), stop words and the stall guard.
ROBOT_CP="$LIVE_HTTP_CP:system/audio-engine/out/tests/json-20240303.jar"
"$KOTLINC" system/audio-engine/tests/robot/*.kt system/audio-engine/tests/robot/fakes/*.kt system/audio-engine/contract/org/agentos/audio/AudioContract.kt \
  system/audio-engine/src/org/agentos/audio/RobotSettings.kt system/audio-engine/src/org/agentos/audio/RobotLink.kt \
  system/audio-engine/src/org/agentos/audio/RobotControlBridge.kt system/audio-engine/src/org/agentos/audio/RobotProtocol.kt \
  system/audio-engine/src/org/agentos/audio/RobotWire.kt system/audio-engine/src/org/agentos/audio/RobotTrace.kt system/audio-engine/src/org/agentos/audio/SharedRobotBrain.kt \
  system/audio-engine/src/org/agentos/audio/RobotStallGuard.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt \
  system/audio-engine/src/org/agentos/audio/RobotOwnership.kt system/audio-engine/src/org/agentos/audio/RobotFastPath.kt \
  -classpath "$ROBOT_CP" -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/robot.jar
"$JDK/bin/java" -cp "system/audio-engine/out/tests/robot.jar:$ROBOT_CP" org.agentos.audio.RobotProtocolTestKt
# One robot protocol, two wire formats: MOSS-Live and Gemini Live declare the same five tools, parameters and descriptions in
# their own shape, find the robot calls of their own frames, and Gemini's answers and turns have the documented form.
"$JDK/bin/java" -cp "system/audio-engine/out/tests/robot.jar:$ROBOT_CP" org.agentos.audio.RobotWireTestKt
"$JDK/bin/java" -cp "system/audio-engine/out/tests/robot.jar:$ROBOT_CP" org.agentos.audio.SharedRobotBrainTestKt
"$JDK/bin/java" -cp "system/audio-engine/out/tests/robot.jar:$ROBOT_CP" org.agentos.audio.RobotControlBridgeTestKt
# The production threads on the real clock: RobotFastPath with its real heartbeat ticker and record thread over the real
# gateway client against the local gateway. A task record that hangs for 10 s, heartbeats that are never answered: a newly
# accepted motion is still fed well inside the gateway's 2.5 s watchdog; a routine stopped at the robot is told by the
# next heartbeat with no stop request from the phone (about 11 s of wall clock).
"$JDK/bin/java" -cp "system/audio-engine/out/tests/robot.jar:$ROBOT_CP" org.agentos.audio.RobotHeartbeatTestKt
# Robot ownership: every ordering of submit outcomes, poll results, calls answered while their motion runs on (a loop,
# a wait that ran out), the heartbeat and the task record that report such a motion over (told to the model once), cancels,
# stops (also travelling, lost and sent again) and stops made at the robot beside recoveries, seen in the stop counter of
# answers that arrive in any order, over two and three task calls against a small gateway, each bounded configuration on
# its own thread (about 15 million states, kept as three longs each, so 1.2 GB of heap is enough on any host);
# no orphan motion, no wrong stop, cancel honoured, order, voice, state, stop at the robot (RobotOwnership.kt).
"$JDK/bin/java" -Xmx1200m -cp "system/audio-engine/out/tests/robot.jar:$ROBOT_CP" org.agentos.audio.RobotOwnershipTestKt
