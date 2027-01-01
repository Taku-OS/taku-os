#!/bin/bash
# Audio engine host tests, in independent parts. `bash test.sh` runs every part; `bash test.sh PART...`
# runs only those, so `npm run verify` (check:live) can run the parts side by side.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh
# Each run builds in its own temporary directory and leaves nothing behind (AGENTS.md).
TESTS=$(mktemp -d)
trap 'rm -rf "$TESTS"' EXIT
# MOSS-Live wire format uses org.json; host runs pin the same JSON jar as the assistant host tests.
JSON_JAR=$(python3 scripts/pinned_json_jar.py)

part_runtime() {
  python3 system/audio-engine/tests/EntryPointSecurityTest.py
  "$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/client/org/agentos/audio/SpeechChunks.kt system/audio-engine/src/org/agentos/audio/FileSpeechSegments.kt system/audio-engine/src/org/agentos/audio/RouteGate.kt system/audio-engine/src/org/agentos/audio/FeedGate.kt system/audio-engine/src/org/agentos/audio/Uninterruptible.kt system/audio-engine/src/org/agentos/audio/DictationPolicy.kt system/audio-engine/src/org/agentos/audio/PcmLevelMeter.kt system/audio-engine/src/org/agentos/audio/WhisperPcmRanges.kt system/audio-engine/src/org/agentos/audio/WhisperSignalGate.kt system/audio-engine/tests/RuntimeTest.kt system/audio-engine/tests/ConcurrencyTest.kt system/audio-engine/tests/DictationRuntimeTest.kt system/audio-engine/tests/DictationPolicyTest.kt system/audio-engine/tests/FalDictationRealtimeTest.kt -include-runtime -jvm-target 17 -d $TESTS/runtime.jar
  "$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.RuntimeTestKt
  "$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.ConcurrencyTestKt
  "$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.DictationRuntimeTestKt
  "$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.DictationPolicyTestKt
  "$JDK/bin/java" -cp $TESTS/runtime.jar org.agentos.audio.FalDictationRealtimeTestKt
}

part_wire() {
  "$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt system/audio-engine/src/org/agentos/audio/AudioParameters.kt system/audio-engine/client/org/agentos/audio/AudioOpenParams.kt system/audio-engine/tests/MossWireProtocolTest.kt system/audio-engine/tests/AudioParametersLiveTest.kt -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -d $TESTS/moss.jar
  "$JDK/bin/java" -cp $TESTS/moss.jar:"$JSON_JAR" org.agentos.audio.MossWireProtocolTestKt
  "$JDK/bin/java" -cp $TESTS/moss.jar:"$JSON_JAR" org.agentos.audio.AudioParametersLiveTestKt
}

part_wake() {
  # Hey Taku: queue, keywords, capture claimed once and expiring, the session's opening, greetings per provider,
  # runtime states, listener and yield decisions, Stop/Pause per boot and force-stop detection (pure).
  "$KOTLINC" system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/WakePolicy.kt \
    system/audio-engine/src/org/agentos/audio/LiveGreeting.kt system/audio-engine/tests/WakePolicyTest.kt \
    -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/wake.jar
  "$JDK/bin/java" -cp $TESTS/wake.jar:"$JSON_JAR" org.agentos.audio.WakePolicyTestKt
}

part_route() {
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
}

part_http() {
  # Live connect timing hooks against the real OkHttp 4.12 jar (WebSocket calls ignore EventListener).
  python3 system/audio-engine/network/prepare.py
  LIVE_HTTP_CP="system/audio-engine/out/network/okhttp-4.12.0.jar:system/audio-engine/out/network/okio-jvm-3.6.0.jar"
  "$KOTLINC" system/audio-engine/tests/live-http/{LiveConnectHttpTest,SystemClock}.kt system/audio-engine/src/org/agentos/audio/LiveConnectTiming.kt \
    system/audio-engine/src/org/agentos/audio/LiveConnectHttp.kt -classpath "$LIVE_HTTP_CP" -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-http.jar
  "$JDK/bin/java" -cp "$TESTS/live-http.jar:$LIVE_HTTP_CP" org.agentos.audio.LiveConnectHttpTestKt
}

part_live_text() {
  # Models that the phone listens or speaks for. The drivers run on their real worker against a synthetic peer,
  # socket or server; the user's own server is also asked over real HTTP on loopback.
  python3 system/audio-engine/tests/LiveProfileRegistryTest.py
  LIVE_TEXT=system/audio-engine/src/org/agentos/audio
  "$KOTLINC" system/audio-engine/tests/live-driver/fakes/*.kt system/audio-engine/tests/live-driver-basic/fakes/Base64.kt system/audio-engine/tests/live-text-driver/*.kt \
    system/audio-engine/contract/org/agentos/audio/*.kt \
    $LIVE_TEXT/{LiveConversationDriver,LiveSpeech,LiveScreenShare,LiveScreenStep,LiveSecureMask,LiveTextModel,LiveSpeechTurns,SkydiveDriver,SkydiveCommands,SkydiveLens,SkydiveSignaling,QwenOmniDriver,LocalCustomDriver,ZipformerEars,LiveModelServer}.kt \
    $LIVE_TEXT/{MossWireProtocol,LiveDevicePrivacy,LiveLink,LiveConnectCuePolicy,LiveDuplex,WakePolicy,LiveGreeting}.kt \
    $LIVE_TEXT/realtime/{WebRtcPeerTransport,ExternalAudio,VideoTrackPublisher,FrameClock}.kt \
    -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/live-text.jar
  "$JDK/bin/java" -cp $TESTS/live-text.jar:"$JSON_JAR" org.agentos.audio.SkydiveDriverTestKt
  "$JDK/bin/java" -cp $TESTS/live-text.jar:"$JSON_JAR" org.agentos.audio.TextModelDriverTestKt
  "$JDK/bin/java" -cp $TESTS/live-text.jar:"$JSON_JAR" org.agentos.audio.LiveScreenShareTestKt
  "$JDK/bin/java" -cp $TESTS/live-text.jar:"$JSON_JAR" org.agentos.audio.ZipformerEarsTestKt
  python3 system/audio-engine/network/prepare.py
  LIVE_HTTP_CP="system/audio-engine/out/network/okhttp-4.12.0.jar:system/audio-engine/out/network/okio-jvm-3.6.0.jar:$JSON_JAR"
  "$KOTLINC" system/audio-engine/tests/live-http/LocalEndpointTest.kt system/audio-engine/contract/org/agentos/audio/AudioContract.kt $LIVE_TEXT/{LocalEndpoint,LiveModelServer}.kt \
    -classpath "$LIVE_HTTP_CP" -include-runtime -jvm-target 17 -nowarn -d $TESTS/local-endpoint.jar
  "$JDK/bin/java" -cp "$TESTS/local-endpoint.jar:$LIVE_HTTP_CP" org.agentos.audio.LocalEndpointTestKt
}

part_moss_driver() {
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
}

part_basic_driver() {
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
}

part_policies() {
  # Pure policies, compiled together: live connect feedback (start cue once per session, dialing
  # pulse rhythm, silence before capture); capture gaps (a single worker stall is survivable,
  # recurring stalls end the session); screen-share FLAG_SECURE mask decisions and staged
  # probe-resource cleanup; protected and unknown apps in front mask the share; foreground
  # promotions owned per client; the MOSS-Live connection state machine.
  "$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveConnectCuePolicy.kt system/audio-engine/tests/LiveConnectCuePolicyTest.kt \
    system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/LiveCaptureClock.kt system/audio-engine/tests/LiveCaptureClockTest.kt \
    system/audio-engine/src/org/agentos/audio/LiveSecureMask.kt system/audio-engine/tests/LiveSecureMaskTest.kt \
    system/audio-engine/contract/org/agentos/audio/LiveScreenPolicy.kt system/audio-engine/tests/LiveScreenPolicyTest.kt \
    system/audio-engine/src/org/agentos/audio/LivePromotions.kt system/audio-engine/tests/LivePromotionsTest.kt \
    system/audio-engine/src/org/agentos/audio/LiveLink.kt system/audio-engine/tests/LiveLinkTest.kt \
    -include-runtime -jvm-target 17 -nowarn -d $TESTS/policies.jar
  for test in LiveConnectCuePolicyTestKt LiveCaptureClockTestKt LiveSecureMaskTestKt LiveScreenPolicyTestKt LivePromotionsTestKt LiveLinkTestKt; do
    "$JDK/bin/java" -cp $TESTS/policies.jar org.agentos.audio.$test
  done
}

part_translation() {
  # Video and call translation pages: the fal model default on read/edit/start, overlapping edits and a start
  # racing an edit, and main-thread work that expires instead of running after a timeout.
  "$KOTLINC" system/audio-engine/tests/translation/*.kt system/audio-engine/src/org/agentos/audio/TranslationPages.kt \
    system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/contract/org/agentos/audio/VoiceCatalog.kt \
    -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/translation.jar
  "$JDK/bin/java" -cp $TESTS/translation.jar:"$JSON_JAR" org.agentos.audio.TranslationPagesTestKt
}

part_open_access() {
  # Open-access provider gate and settings decode (configureWake, wakeControl and the wake gate) against Android/broker fakes.
  "$KOTLINC" system/audio-engine/tests/open-access/*.kt system/audio-engine/src/org/agentos/audio/WakePolicy.kt \
    system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/contract/org/agentos/audio/VoiceCatalog.kt system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt \
    system/audio-engine/src/org/agentos/audio/AudioSettings.kt system/audio-engine/src/org/agentos/audio/TranslationAccess.kt \
    system/audio-engine/src/org/agentos/audio/DictationPolicy.kt \
    -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -nowarn -d $TESTS/open-access.jar
  "$JDK/bin/java" -cp $TESTS/open-access.jar:"$JSON_JAR" org.agentos.audio.AudioOpenAccessProviderTestKt
}

part_realtime() {
  # Peer transport: the shared PCM ring and its pacing, one end per session (worker death included), video
  # permissions, and the limits of where native WebRTC may be used. Device proof is tests/realtime-device.py.
  python3 system/audio-engine/tests/RealtimeBoundaryTest.py
  "$KOTLINC" system/audio-engine/src/org/agentos/audio/realtime/{BoundService,ExternalAudio,FrameClock,IsolatedPeerTransport,VideoTrackPublisher,WebRtcPeerTransport}.kt \
    system/audio-engine/tests/realtime/*.kt -classpath "$JSON_JAR" -include-runtime -jvm-target 17 -d $TESTS/realtime.jar
  "$JDK/bin/java" -cp $TESTS/realtime.jar:"$JSON_JAR" org.agentos.audio.realtime.ExternalAudioTestKt
  "$JDK/bin/java" -cp $TESTS/realtime.jar:"$JSON_JAR" org.agentos.audio.realtime.IsolatedPeerTransportTestKt
  "$JDK/bin/java" -cp $TESTS/realtime.jar:"$JSON_JAR" org.agentos.audio.realtime.BoundServiceTestKt
}

[ $# -gt 0 ] || set -- runtime wire wake route http moss-driver basic-driver live-text policies translation open-access realtime
for part in "$@"; do
  declare -F "part_${part//-/_}" >/dev/null || { echo "Unknown audio engine test part: $part" >&2; exit 2; }
done
for part in "$@"; do
  "part_${part//-/_}"
done
