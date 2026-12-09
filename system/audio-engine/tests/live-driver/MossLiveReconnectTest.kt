// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException

private fun MossLiveDriver.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun MossLiveDriver.set(name: String, value: Any?) = javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
private fun MossLiveDriver.call(name: String, vararg args: Any?): Any? = try {
  javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
} catch(error: InvocationTargetException) { throw error.cause!! }

private class Sink : AudioDriver.Sink {
  val events = mutableListOf<LiveAudioEvent>(); val failures = mutableListOf<String>()
  override fun ready() {}; override fun text(text: String, final: Boolean) {}
  override fun completed() {}; override fun failed(code: String) { failures.add(code) }; override fun released(restored: Boolean) {}
  override fun live(event: LiveAudioEvent) { events.add(event) }
  fun phases() = events.filterIsInstance<LiveAudioEvent.Connection>().map { it.phase }
}

private fun tick(ms: Long) { SystemClock.now += ms }
private fun MossLiveDriver.connect() {
  val open = javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "Open" }
  call("handle", open.declaredConstructors.single().newInstance(field("connectionGeneration"), field("socket")))
  call("handleEvent", MossWireProtocol.Event.SessionAttached("provider-1"))
  call("handleEvent", MossWireProtocol.Event.MediaConfigured(48000, null, null))
  call("handleEvent", MossWireProtocol.Event.SessionUpdated(null))
}
/** What the OkHttp thread does when the socket of the current connection fails. */
private fun MossLiveDriver.drop(code: String = "NETWORK_FAILED") = call("socketEnded", field("connectionGeneration"), code)
private fun MossLiveDriver.attachSent() = (field("socket") as WebSocket).messages.map(::JSONObject).first { it.optString("action") == "attach_session" }

/**
 * MossLiveDriver keeps the session through drops and provider rotations (CON-477): retries inside
 * the driver with the audio route held, then cold standby or an end; hot standby that cannot go cold
 * is capped. Android, sockets and audio are fakes; the real network is never used.
 */
fun main() {
  EngineConfig.credential = "fixture-key"
  val http: OkHttpClient = LiveConnectHttp.sharedClient()
  fun driver(): Pair<MossLiveDriver, Sink> {
    val sink = Sink()
    val d = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = "none"), null, http)
    d.javaClass.getDeclaredField("sink").apply { isAccessible = true }.set(d, sink)
    d.call("openConnection", false); d.connect()
    check(d.field("connected") == true && d.field("link") == LiveLink.State.Connected())
    return d to sink
  }

  // A drop is retried in the driver: the audio route stays, Live Talk sees `reconnecting`, the session resumes.
  val (live, sink) = driver()
  val io = live.field("io") as LiveAudioIo
  val requests = http.requests.size
  live.drop()
  live.call("iterate")
  check(live.field("connected") == false && live.field("link") is LiveLink.State.Retrying) { "${live.field("link")}" }
  check(sink.phases().last() == "reconnecting" && sink.failures.isEmpty())
  check(io.released == 0 && live.field("io") === io) { "audio route kept during the outage" }
  live.call("iterate")
  check(http.requests.size == requests) { "no reconnect before the backoff" }
  tick(1_000); live.call("iterate")
  check(http.requests.size == requests + 1 && live.field("link") == LiveLink.State.Reconnecting(1, SystemClock.now - 1_000 + LiveLink.RETRY_BUDGET_MS))
  check(sink.phases().takeLast(2) == listOf("reconnecting", "reconnecting"))
  live.connect()
  check(live.attachSent().optString("session_id") == "provider-1") { "the replacement reattaches the provider session" }
  check(live.field("connected") == true && live.field("link") == LiveLink.State.Connected())
  check(live.field("io") === io && io.prepares == 1 && io.released == 0 && sink.phases().last() == "connected")
  println("PASS drop: retried in the driver with the audio route held, provider session reattached, Live Talk saw reconnecting")

  // A stale failure from the retired socket never counts against the new connection.
  val staleOwner = (live.field("connectionGeneration") as Long) - 1
  live.call("socketEnded", staleOwner, "NETWORK_FAILED"); live.call("iterate")
  check(live.field("link") == LiveLink.State.Connected())
  println("PASS stale socket reports are ignored")

  // R1-M1: the socket dies while a played chunk still awaits its ACK. Cleanup acknowledges it like the
  // real stopPlayback; that ACK must not throw a second NETWORK_FAILED out of the retry.
  LiveAudioIo.ackOnStop = true
  for(entry in listOf("capture", "onFailure")) {
    val dead = live.field("socket") as WebSocket
    dead.acceptSends = false
    if(entry == "capture") LiveAudioIo.captureUpload = true else live.drop()
    live.call("iterate") // capture: upload -> sendBinary=false -> NETWORK_FAILED; onFailure: the queued loss
    LiveAudioIo.captureUpload = false
    check(live.field("link") is LiveLink.State.Retrying && live.field("connected") == false) { "$entry: ${live.field("link")}" }
    check(live.field("socket") == null && io.outputs.isEmpty() && io.released == 0 && live.field("io") === io && sink.failures.isEmpty()) { entry }
    check(dead.messages.none { org.json.JSONObject(it).optString("action").startsWith("playback") }) { "$entry: nothing is sent to the retired socket" }
    tick(1_000); live.call("iterate"); live.connect()
    check(live.field("link") == LiveLink.State.Connected() && live.attachSent().optString("session_id") == "provider-1") { entry }
    println("PASS R1-M1 ($entry): pending playback ACK during cleanup is dropped, retry continues and reattaches")
  }
  LiveAudioIo.ackOnStop = false

  // session.closing{reconnect=true}: waits for a quiet moment, then switches without an outage.
  val before = http.requests.size
  live.call("handleEvent", MossWireProtocol.Event.Closing("session_rotation", true))
  check(live.field("link") is LiveLink.State.Rotating)
  live.call("conversation", MossWireProtocol.Event.SpeechStarted(true))
  live.call("iterate")
  check(http.requests.size == before) { "no switch while the user is speaking" }
  live.call("conversation", MossWireProtocol.Event.SpeechStarted(false))
  live.call("conversation", MossWireProtocol.Event.InputTranscript("i", "hello", true))
  live.call("iterate")
  check(http.requests.size == before + 1 && live.field("link") == LiveLink.State.Reconnecting(0, SystemClock.now + LiveLink.RETRY_BUDGET_MS))
  live.connect()
  check(live.field("link") == LiveLink.State.Connected() && io.released == 0 && sink.failures.isEmpty())
  // Past the grace period it switches even mid-speech.
  live.call("handleEvent", MossWireProtocol.Event.Closing("session_rotation", true))
  live.call("conversation", MossWireProtocol.Event.SpeechStarted(true))
  tick(LiveLink.ROTATE_GRACE_MS); live.call("iterate")
  check(live.field("link") is LiveLink.State.Reconnecting)
  live.connect()
  println("PASS rotation: session.closing switches at a quiet moment (or the deadline) and keeps audio and the session")

  // A connect that times out while reconnecting is another attempt, not the end.
  live.drop(); live.call("iterate"); tick(1_000); live.call("iterate")
  tick(20_001); live.call("iterate")
  check(live.field("link") is LiveLink.State.Retrying && (live.field("link") as LiveLink.State.Retrying).attempt == 2 && sink.failures.isEmpty())
  println("PASS CONNECT_TIMEOUT while reconnecting counts as one attempt")

  // Out of budget with cold standby available: cold standby, no failure, audio route released.
  while(live.field("link") is LiveLink.State.Retrying) {
    tick((live.field("link") as LiveLink.State.Retrying).retryAt - SystemClock.now); live.call("iterate")
    live.drop(); live.call("iterate")
  }
  check(live.field("link") == LiveLink.State.Cold && live.field("standbyState") == LiveStandbyPolicy.COLD) { "${live.field("link")}" }
  check(sink.failures.isEmpty() && io.released == 1 && live.field("standbyVad") != null)
  check(sink.events.filterIsInstance<LiveAudioEvent.Standby>().last().let { it.state == LiveStandbyPolicy.COLD && it.reason == LiveLink.NETWORK_LOST &&
    it.wakeMode == "keyword" && it.wakeWord == "Hey Taku" })
  println("PASS outage past 60 s goes to cold standby (network_lost) and releases the audio route")

  // Waking from that cold standby with the network still down retries again.
  live.call("wake", "task_event", null)
  check(live.field("link") == LiveLink.State.Connecting(true))
  live.drop(); live.call("iterate")
  check(live.field("link") is LiveLink.State.Retrying && sink.failures.isEmpty())
  println("PASS a wake while still offline retries instead of ending")

  // Without cold standby the outage ends the session with the network error.
  ModelResources.ready = false
  val (noCold, _) = driver()
  noCold.drop(); noCold.call("iterate")
  var ended: AudioFailure? = null
  while(ended == null) {
    tick((noCold.field("link") as LiveLink.State.Retrying).retryAt - SystemClock.now); noCold.call("iterate")
    noCold.drop()
    try { noCold.call("iterate") } catch(error: AudioFailure) { ended = error }
  }
  check(ended!!.code == "NETWORK_FAILED" && noCold.field("link") == LiveLink.State.Ended("NETWORK_FAILED"))
  println("PASS outage past 60 s without cold standby ends with NETWORK_FAILED")

  // Non-retryable socket errors end at once.
  val (rejected, _) = driver()
  rejected.drop("PROVIDER_REJECTED")
  check((rejected.field("failure") as java.util.concurrent.atomic.AtomicReference<*>).get() == "PROVIDER_REJECTED")
  println("PASS rejection (1008) is never retried")

  // R1-M2: hot standby keeps its limit across a drop and across a provider rotation.
  ModelResources.ready = false
  for(path in listOf("drop", "rotation")) {
    val (hr, hrSink) = driver()
    hr.call("enterHot", "quiet")
    val since = SystemClock.now
    tick(10_000)
    if(path == "drop") { hr.drop(); hr.call("iterate"); tick(1_000); hr.call("iterate") }
    else { hr.call("handleEvent", MossWireProtocol.Event.Closing("session_rotation", true)); hr.call("iterate") }
    hr.connect()
    check(hr.field("link") == LiveLink.State.Connected(since) && hr.field("standbyState") == LiveStandbyPolicy.HOT) { "$path: ${hr.field("link")}" }
    check(hrSink.events.filterIsInstance<LiveAudioEvent.Standby>().last() == LiveAudioEvent.Standby(LiveStandbyPolicy.HOT, "reconnected")) { "$path: Live Talk told it is still hot" }
    tick(since + LiveStandbyPolicy.current.coldTimeoutSec * 1000L - 1 - SystemClock.now); hr.call("checkStandby", SystemClock.now)
    try { tick(1); hr.call("checkStandby", SystemClock.now); error("$path: hot standby must stay capped") }
    catch(error: AudioFailure) { check(error.code == LiveLink.STANDBY_LIMIT) }
    println("PASS R1-M2 ($path): hot standby limit counts from its start across the reconnect; Live Talk is told it is still hot")
  }

  // Hot standby that can never turn cold ends after the cold timeout instead of uploading forever.
  val (hot, _) = driver()
  hot.call("enterHot", "quiet")
  check((hot.field("link") as LiveLink.State.Connected).hotSince == SystemClock.now)
  tick(LiveStandbyPolicy.current.coldTimeoutSec * 1000L - 1); hot.call("checkStandby", SystemClock.now)
  try { tick(1); hot.call("checkStandby", SystemClock.now); error("hot standby must be capped") }
  catch(error: AudioFailure) { check(error.code == LiveLink.STANDBY_LIMIT) }
  ModelResources.ready = true
  val (coldOk, _) = driver()
  coldOk.call("enterHot", "quiet")
  tick(LiveStandbyPolicy.current.coldTimeoutSec * 1000L + LiveStandbyPolicy.current.hotTimeoutSec * 1000L)
  coldOk.call("checkStandby", SystemClock.now)
  check(coldOk.field("standbyState") == LiveStandbyPolicy.COLD) { "cold-capable hot standby goes cold, not ended" }
  println("PASS hot standby cap: STANDBY_LIMIT only when cold standby is impossible")

  // Retry budget: the 60 s budget bounds the attempt in flight, not only when the next one starts. Every
  // attempt here times out; the last one starts before the budget ends and is cut at the budget's end.
  for(coldPossible in listOf(true, false)) {
    ModelResources.ready = coldPossible
    val (b, bSink) = driver()
    val t0 = SystemClock.now
    val budgetEnd = t0 + LiveLink.RETRY_BUDGET_MS
    b.drop(); b.call("iterate")
    var ended: AudioFailure? = null
    var attempts = 0
    while(ended == null && b.field("link") !is LiveLink.State.Cold) {
      when(val state = b.field("link")) {
        is LiveLink.State.Retrying -> { tick(state.retryAt - SystemClock.now); b.call("iterate"); attempts++ }
        is LiveLink.State.Reconnecting -> {
          val deadline = b.field("connectDeadline") as Long
          check(deadline <= budgetEnd) { "attempt deadline ${deadline - t0} ms past the drop" }
          tick(deadline - 1 - SystemClock.now); b.call("iterate")
          check(b.field("link") is LiveLink.State.Reconnecting) { "timed out early" }
          tick(1)
          try { b.call("iterate") } catch(error: AudioFailure) { ended = error }
        }
        else -> error("unexpected $state")
      }
    }
    check(SystemClock.now == budgetEnd && attempts == 3) { "outage lasted ${SystemClock.now - t0} ms over $attempts attempts" }
    if(coldPossible) check(b.field("link") == LiveLink.State.Cold && bSink.failures.isEmpty())
    else check(ended?.code == "CONNECT_TIMEOUT" && b.field("link") == LiveLink.State.Ended("CONNECT_TIMEOUT"))
    println("PASS retry budget (${if(coldPossible) "cold" else "no cold"}): the last attempt is cut at the 60 s budget, not 20 s later")
  }
  ModelResources.ready = true

  // R16-m1: the attempt deadline decides before the handshake does. A session.updated handled at or after
  // the deadline, or one whose audio preparation runs past it, is a CONNECT_TIMEOUT (next retry / cold / end),
  // never a late connection that stretches the outage. One handled before the deadline connects.
  fun queueUpdated(d: MossLiveDriver) {
    val message = d.javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "Message" }
    @Suppress("UNCHECKED_CAST") val queue = d.field("work") as java.util.concurrent.BlockingQueue<Any>
    queue.offer(message.declaredConstructors.single().newInstance(
      (d.field("generation") as java.util.concurrent.atomic.AtomicLong).get(), JSONObject().put("action", "session.updated").put("data", JSONObject()).toString()))
  }
  fun reconnectingToUpdate(): Pair<MossLiveDriver, Sink> {
    val (d, s) = driver()
    d.drop(); d.call("iterate"); tick(1_000); d.call("iterate")
    check(d.field("link") is LiveLink.State.Reconnecting)
    val open = d.javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "Open" }
    d.call("handle", open.declaredConstructors.single().newInstance(d.field("connectionGeneration"), d.field("socket")))
    d.call("handleEvent", MossWireProtocol.Event.SessionAttached("provider-1"))
    d.call("handleEvent", MossWireProtocol.Event.MediaConfigured(48000, null, null))
    return d to s
  }
  for(timing in listOf("before", "at", "across")) {
    val (d, s) = reconnectingToUpdate()
    val deadline = d.field("connectDeadline") as Long
    val io = d.field("io") as LiveAudioIo
    when(timing) {
      "before" -> tick(deadline - 1 - SystemClock.now)
      "at" -> tick(deadline - SystemClock.now)
      "across" -> { tick(deadline - 1 - SystemClock.now); io.release(); LiveAudioIo.prepareMs = 5 }
    }
    queueUpdated(d); d.call("iterate")
    LiveAudioIo.prepareMs = 0
    if(timing == "before") check(d.field("connected") == true && d.field("link") == LiveLink.State.Connected()) { "$timing: ${d.field("link")}" }
    else {
      check(d.field("connected") == false && s.failures.isEmpty()) { "$timing: a late handshake connected" }
      check((d.field("link") as? LiveLink.State.Retrying)?.attempt == 2) { "$timing: ${d.field("link")}" }
      check(s.phases().last() == "reconnecting" && d.field("socket") == null) { "$timing: ${s.phases()}" }
    }
    println("PASS R16-m1 ($timing deadline): ${if(timing == "before") "the handshake connects" else "the late handshake is a CONNECT_TIMEOUT and the next retry is scheduled"}")
  }
  // At the very end of the budget: the last attempt's deadline is the budget's end; a handshake handled there goes cold.
  run {
    val (d, s) = reconnectingToUpdate()
    val budgetEnd = (d.field("link") as LiveLink.State.Reconnecting).budgetEnd
    d.set("connectDeadline", budgetEnd)
    tick(budgetEnd - SystemClock.now)
    queueUpdated(d); d.call("iterate")
    check(d.field("connected") == false && d.field("link") == LiveLink.State.Cold && s.failures.isEmpty()) { "budget end: ${d.field("link")}" }
    println("PASS R16-m1 (budget end): a handshake at the 60 s budget's end goes to cold standby instead of connecting")
  }

  // R17-m1: the deadline is checked at the instant readiness is committed, after the mic-state send. A send
  // that starts before the deadline (or the 60 s budget's end) and returns at it is a CONNECT_TIMEOUT for
  // both the driver and the link; neither accepts a handshake the other refuses. A send revoked meanwhile
  // (pause / newer connection) publishes nothing.
  for(edge in listOf("deadline", "budget end", "revoked")) {
    val (d, s) = reconnectingToUpdate()
    val budgetEnd = (d.field("link") as LiveLink.State.Reconnecting).budgetEnd
    if(edge == "budget end") d.set("connectDeadline", budgetEnd)
    val deadline = d.field("connectDeadline") as Long
    tick(deadline - 1 - SystemClock.now)
    val ws = d.field("socket") as okhttp3.WebSocket
    ws.onSend = { text -> if(text.contains("\"mic_state\"")) { if(edge == "revoked") { d.live(LiveAudioCommand.Mute(true)); false } else { tick(1); true } } else true }
    queueUpdated(d); d.call("iterate")
    ws.onSend = null
    val link = d.field("link")
    when(edge) {
      "deadline" -> check(d.field("connected") == false && (link as? LiveLink.State.Retrying)?.attempt == 2 && s.failures.isEmpty()) { "$edge: connected=${d.field("connected")} link=$link" }
      "budget end" -> check(d.field("connected") == false && link == LiveLink.State.Cold && s.failures.isEmpty()) { "$edge: connected=${d.field("connected")} link=$link" }
      "revoked" -> {
        check(d.field("connected") == false && link is LiveLink.State.Reconnecting && s.phases().last() != "connected" && s.failures.isEmpty()) { "$edge: connected=${d.field("connected")} link=$link" }
        d.call("iterate")
        check(d.field("connected") == false && d.field("link") == LiveLink.State.Paused) { "$edge: the pause was not applied: ${d.field("link")}" }
      }
    }
    println("PASS R17-m1 ($edge): ${if(edge == "revoked") "a revoked mic-state send publishes no readiness" else "a mic-state send that returns at the $edge times out in the driver and the link alike"}")
  }

  // R16-m2: a pause and a resume both queued before the worker handles either. The old link state (connected,
  // retrying or rotating, possibly hot) is retired; only the resume's new connection opens, and once it is
  // ready nothing from the old link (retry timer, rotation, hot start, outage budget) acts on it.
  for(path in listOf("connected", "retrying", "rotating")) {
    val (d, _) = driver()
    d.call("enterHot", "quiet")
    when(path) {
      "retrying" -> { d.drop(); d.call("iterate"); check(d.field("link") is LiveLink.State.Retrying) }
      "rotating" -> { d.call("handleEvent", MossWireProtocol.Event.Closing("session_rotation", true)); check(d.field("link") is LiveLink.State.Rotating) }
    }
    val requests = http.requests.size
    d.live(LiveAudioCommand.Mute(true)); d.live(LiveAudioCommand.Mute(false))
    d.call("iterate")
    check(d.field("link") == LiveLink.State.Connecting(true) && http.requests.size == requests + 1) { "$path: ${d.field("link")}" }
    d.call("iterate")
    check(d.field("link") == LiveLink.State.Connecting(true) && http.requests.size == requests + 1) { "$path: the second queued change reopened the connection" }
    d.connect()
    check(d.field("connected") == true && d.field("link") == LiveLink.State.Connected()) { "$path: ${d.field("link")}" }
    // Past the old retry time (1 s) and rotation grace (5 s), short of the 15 s quiet that turns active into hot.
    tick(LiveLink.ROTATE_GRACE_MS + 1_000); d.call("iterate")
    check(d.field("connected") == true && d.field("link") == LiveLink.State.Connected() && http.requests.size == requests + 1) { "$path: old link acted on the new connection: ${d.field("link")}" }
    println("PASS R16-m2 ($path): a queued pause+resume retires the old link; the new connection is not reopened or reconnected by it")
  }
  // Handled one at a time, the same pair still pauses and then reconnects once.
  run {
    val (d, _) = driver()
    d.drop(); d.call("iterate")
    val requests = http.requests.size
    d.live(LiveAudioCommand.Mute(true)); d.call("iterate")
    check(d.field("link") == LiveLink.State.Paused && http.requests.size == requests)
    d.live(LiveAudioCommand.Mute(false)); d.call("iterate")
    check(d.field("link") == LiveLink.State.Connecting(true) && http.requests.size == requests + 1)
    d.connect(); check(d.field("link") == LiveLink.State.Connected())
    println("PASS R16-m2 (sequential): pause then resume handled separately reconnects once")
  }

  EngineConfig.credential = null
  println("PASS MossLiveReconnectTest: retries, rotation, budget, cold fallback, hot cap")
}
