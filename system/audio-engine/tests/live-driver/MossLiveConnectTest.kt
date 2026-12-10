// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket

private fun MossLiveDriver.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun MossLiveDriver.assign(name: String, value: Any?) { javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value) }
private fun MossLiveDriver.call(name: String, vararg args: Any?) = javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)

private class Recorder : AudioDriver.Sink {
  val events = mutableListOf<LiveAudioEvent>(); var readies = 0; var failures = mutableListOf<String>(); var releases = 0
  override fun ready() { readies++ }; override fun text(text: String, final: Boolean) {}
  override fun completed() {}; override fun failed(code: String) { failures.add(code) }; override fun released(restored: Boolean) { releases++ }
  override fun live(event: LiveAudioEvent) { events.add(event) }
  fun timings(phase: String) = events.filterIsInstance<LiveAudioEvent.Connection>().last { it.phase == phase && it.timings != null }.timings!!
}

private fun driver(http: OkHttpClient, capture: StandbyVadEngine? = null): Pair<MossLiveDriver, Recorder> {
  val sink = Recorder()
  val d = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = "none"), capture, http)
  d.assign("sink", sink)
  return d to sink
}
private fun tick(ms: Long) { SystemClock.now += ms }
private fun MossLiveDriver.handshake(rate: Int = 48000, codec: String? = null) {
  // Work.Open is what the dispatcher thread hands the worker; send the attach the same way.
  val open = javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "Open" }
  call("handle", open.declaredConstructors.single().newInstance(field("connectionGeneration"), field("socket")))
  tick(40); call("handleEvent", MossWireProtocol.Event.SessionAttached("provider-1"))
  tick(30); call("handleEvent", MossWireProtocol.Event.MediaConfigured(rate, codec, null))
  tick(20); call("handleEvent", MossWireProtocol.Event.SessionUpdated(null))
}

/**
 * Connect breakdown and audio/network overlap (host only; OkHttp, AudioRecord and AudioTrack are fakes).
 */
fun main() {
  EngineConfig.credential = "fixture-key"
  val http = LiveConnectHttp.sharedClient()

  // B2: the worker prepares route/AEC/track right after newWebSocket, without recording.
  val (live, sink) = driver(http)
  live.call("openConnection", false)
  val io = live.field("io") as LiveAudioIo
  check(io.prepared && !io.capturing && io.prepares == 1) { "audio prepared during the network connect, microphone not started" }
  val tracker = http.requests.last().tag(ConnectTimingTracker::class.java)!!
  // The OkHttp hooks (LiveConnectHttpTest covers them against the real 4.12 jar) mark these on the call thread.
  tracker.mark("dnsStart"); tick(15); tracker.mark("dnsEnd")
  tracker.mark("connectStart"); tick(25); tracker.mark("connectEnd"); tracker.mark("secureConnectStart")
  tick(35); tracker.mark("secureConnectEnd"); tracker.mark("requestHeadersStart")
  tick(45); tracker.mark("responseHeadersEnd")
  live.handshake(rate = 24000)
  check(io.capturing && io.outputRate == 24000 && io.reconfigures == 1 && io.prepares == 1) { "capture starts at ready; only the track is rebuilt for 24 kHz" }
  check(live.field("connected") == true && sink.readies == 1)
  val ok = sink.timings("connected")
  check(ok["ok"] == true && ok["dnsMs"] == 15L && ok["tcpMs"] == 25L && ok["tlsMs"] == 35L && ok["wsUpgradeMs"] == 45L) { "network stages: $ok" }
  check(ok["attachRttMs"] == 40L && ok["configureRttMs"] == 30L && ok["updateRttMs"] == 20L) { "handshake stages: $ok" }
  check(ok["audioParallel"] == true && ok["routeMs"] == 5L && ok["recordAecMs"] == 7L && ok["trackMs"] == 3L) { "audio stages: $ok" }
  check(ok["credentialMs"] == 0L && ok["connectionReused"] == false && ok["videoStartMs"] == null && ok["failure"] == null)
  check((ok["audioWaitMs"] as Long) <= (ok["totalEngineMs"] as Long))
  println("PASS B2: route/AEC/track prepared on the worker during connect; capture only at ready; 24 kHz rebuilds the track only")
  println("PASS M3: tracker bound through the request tag; DNS/TCP/TLS/upgrade and handshake RTTs recorded")

  // R1-m2: the default screen share starts inside ready(); its first key frame still completes videoStartMs.
  val (shared, sharedSink) = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live"), null, http).let { d ->
    val r = Recorder(); d.assign("sink", r); d to r }
  shared.call("openConnection", false)
  shared.handshake(codec = "h264")
  @Suppress("UNCHECKED_CAST") val queue = shared.field("work") as java.util.concurrent.ArrayBlockingQueue<Any>
  while(true) shared.call("handle", queue.poll() ?: break) // VideoStarted from the fake capture
  check(shared.field("videoSending") == true)
  tick(120)
  val video = shared.javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "Video" }
  shared.call("handle", video.declaredConstructors.single().newInstance(shared.field("connectionGeneration"), shared.field("videoCapture"), "screen", 1L, true, ByteArray(10)))
  val withVideo = sharedSink.events.filterIsInstance<LiveAudioEvent.Connection>().last { it.timings?.get("update") == "video" }.timings!!
  check(withVideo["videoStartMs"] == 120L) { "first key frame completes the same tracker: $withVideo" }
  println("PASS R1-m2: default share started in ready() reports videoStartMs on its first key frame")

  // Camera: a screen connection asks the provider for the same 2 FPS as before the camera existed, and a
  // camera switched on inside it stays within that rate.
  fun streamFps(d: MossLiveDriver) = org.json.JSONObject((d.field("socket") as WebSocket).messages.first { it.contains("media.configure") })
    .getJSONObject("video").getJSONObject("stream").getInt("fps")
  @Suppress("UNCHECKED_CAST") fun capture(d: MossLiveDriver) = (d.field("video\$delegate") as Lazy<LiveVideoIo>).value
  fun drain(d: MossLiveDriver) {
    @Suppress("UNCHECKED_CAST") val pending = d.field("work") as java.util.concurrent.ArrayBlockingQueue<Any>
    while(true) d.call("handle", pending.poll() ?: break)
  }
  check(streamFps(shared) == 2) { "screen connection keeps fps 2" }
  shared.call("setVideo", "camera"); drain(shared)
  check(shared.field("videoWanted") == "camera" && shared.field("videoSending") == true && capture(shared).fps == 2) { "camera inside a screen connection stays at its advertised rate" }
  // A conversation that starts with the camera asks for the camera's rate and captures at it.
  val (cam, camSink) = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = "camera"), null, http).let { d ->
    val r = Recorder(); d.assign("sink", r); d to r }
  cam.call("openConnection", false)
  cam.handshake(codec = "h264"); drain(cam)
  val camSocket = cam.field("socket") as WebSocket
  check(streamFps(cam) == 4 && capture(cam).fps == 4) { "camera connection advertises and captures 4 FPS" }
  check(camSocket.messages.any { it.contains("video.state") && it.contains("\"source\":\"camera\"") && it.contains("\"enabled\":true") })
  check(camSink.events.filterIsInstance<LiveAudioEvent.Video>().last() == LiveAudioEvent.Video("camera", true, masked = false, reason = "", phase = "active"))
  cam.call("handle", video.declaredConstructors.single().newInstance(cam.field("connectionGeneration"), cam.field("videoCapture"), "camera", 1L, true, byteArrayOf(1, 2)))
  check(camSocket.binary.last().let { it.size == 12 && it[0] == 0x05.toByte() && it[9] == 1.toByte() }) { "camera frames are tagged 0x05" }
  // The configured rate (robot settings) is what the next connection asks for, within 1..5.
  cam.cameraFps = 5
  camSocket.messages.clear()
  cam.assign("handshake", cam.field("handshake")!!.javaClass.enumConstants.first { it.toString() == "Attaching" })
  cam.call("handleEvent", MossWireProtocol.Event.SessionAttached("provider-2"))
  check(streamFps(cam) == 5) { "reconnect restores the camera and its configured rate" }
  // A camera that is lost ends video with the real reason; nothing stands in for it.
  val stopped = cam.javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "VideoStopped" }
  // The camera's callbacks carry their capture's token like the screen's: one of an earlier capture changes nothing.
  val camCapture = cam.field("videoCapture") as Long
  val camFrames = camSocket.binary.size
  cam.call("handle", video.declaredConstructors.single().newInstance(cam.field("connectionGeneration"), camCapture - 1, "camera", 2L, true, byteArrayOf(3, 4)))
  cam.call("handle", stopped.declaredConstructors.single().newInstance(cam.field("connectionGeneration"), camCapture - 1, "camera", "CAMERA_UNAVAILABLE"))
  check(camCapture != 0L && camSocket.binary.size == camFrames && cam.field("videoWanted") == "camera" && cam.field("videoSending") == true) { "a stale camera capture is ignored" }
  cam.call("handle", stopped.declaredConstructors.single().newInstance(cam.field("connectionGeneration"), camCapture, "camera", "CAMERA_UNAVAILABLE"))
  check(camSink.events.filterIsInstance<LiveAudioEvent.Video>().last() == LiveAudioEvent.Video("none", false, masked = false, reason = "CAMERA_UNAVAILABLE", phase = "error"))
  check(cam.field("videoWanted") == "none" && cam.field("videoSending") == false)
  // Locked phone: the camera is withheld exactly like the screen.
  android.app.KeyguardManager.locked = true
  val (lockedCam, lockedSink) = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = "camera"), null, http).let { d ->
    val r = Recorder(); d.assign("sink", r); d to r }
  lockedCam.call("openConnection", false)
  lockedCam.handshake(codec = "h264"); drain(lockedCam)
  check(lockedCam.field("videoSending") == false && lockedSink.events.filterIsInstance<LiveAudioEvent.Video>().last() ==
    LiveAudioEvent.Video("camera", false, masked = true, reason = "DEVICE_LOCKED", phase = "masked")) { "locked device masks the camera" }
  android.app.KeyguardManager.locked = false
  println("PASS camera: 0x05 frames, stream rate per source, CAMERA_UNAVAILABLE reported, DEVICE_LOCKED masking")

  // A pooled connection skips DNS/TCP/TLS: those stages are null, not 0.
  val reused = ConnectTimingTracker().apply { mark("start"); mark("requestHeadersStart"); tick(8); mark("responseHeadersEnd") }.snapshot()
  check(reused["connectionReused"] == true && reused["dnsMs"] == null && reused["tcpMs"] == null && reused["tlsMs"] == null && reused["wsUpgradeMs"] == 8L)
  println("PASS Minor 2: unreached and reused stages stay null rather than 0")

  // Resume rejected: a fresh call (new tracker) and the already prepared audio is reused, never re-prepared.
  val (resume, resumeSink) = driver(http)
  resume.call("openConnection", false)
  val resumeIo = resume.field("io") as LiveAudioIo
  resume.assign("providerSession", "old-session")
  val open = resume.javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "Open" }
  resume.call("handle", open.declaredConstructors.single().newInstance(resume.field("connectionGeneration"), resume.field("socket")))
  val firstTracker = http.requests.last().tag(ConnectTimingTracker::class.java)
  resume.call("handleEvent", MossWireProtocol.Event.Failure("session_not_found"))
  check(resume.field("io") === resumeIo && resumeIo.prepares == 1) { "resume rejected must not prepare audio again (RESOURCE_BUSY)" }
  check(http.requests.last().tag(ConnectTimingTracker::class.java) !== firstTracker)
  resume.handshake()
  val retried = resumeSink.timings("connected")
  check(retried["resumeRejected"] == true && retried["attempts"] == 2 && retried["audioParallel"] == true)
  println("PASS B2: resumeRejected reconnect reuses the prepared audio and times the replacement call on its own")

  // A wake capture still owns the microphone: nothing is prepared until ready() takes the wake audio.
  val (wake, _) = driver(http, StandbyVadEngine(Context(), "", {}, {}))
  wake.call("openConnection", false)
  check(wake.field("io") == null) { "no communication route while the wake capture holds the microphone" }
  wake.handshake()
  val wakeIo = wake.field("io") as LiveAudioIo
  check(wakeIo.prepared && wakeIo.capturing && wake.field("standbyVad") == null)
  println("PASS B2: standbyVad/new wake handoff never seizes the microphone during connect")

  // A muted open prepares nothing.
  val muted = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", muted = true), null, http)
  muted.call("openConnection", false)
  check(muted.field("io") == null)

  // B1: a failed connect still publishes its breakdown, and the shared client survives release.
  val (failing, failingSink) = driver(http)
  failing.call("openConnection", false)
  val failTracker = http.requests.last().tag(ConnectTimingTracker::class.java)!!
  failTracker.mark("dnsStart"); tick(120)
  failTracker.mark("callFailed")
  failing.call("connectFailed", "NETWORK_FAILED")
  val failed = failingSink.timings("failed")
  check(failed["ok"] == false && failed["failure"] == "NETWORK_FAILED" && failed["dnsMs"] == 120L && failed["tcpMs"] == null) { "failed: $failed" }
  check(failed["totalEngineMs"] != null)
  (failing.field("stopped") as java.util.concurrent.atomic.AtomicBoolean).set(true)
  failing.call("run")
  check(!http.dispatcher.executorService.shutdown && !http.connectionPool.evicted) { "a driver release must not shut the shared client down" }
  check((failing.field("io") as LiveAudioIo).released == 1)
  println("PASS B1: failed connect publishes ok=false with the stages reached; release keeps the shared OkHttpClient")
  EngineConfig.credential = null
  println("PASS MossLiveConnectTest: connect timing, parallel audio prepare, resume reuse, wake guard, shared client")
}
