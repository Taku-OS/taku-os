// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.os.SystemClock
import okhttp3.OkHttpClient
import java.lang.reflect.InvocationTargetException

private fun MossLiveDriver.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun MossLiveDriver.call(name: String, vararg args: Any?): Any? = try {
  javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
} catch(error: InvocationTargetException) { throw error.cause!! }

private class Events : AudioDriver.Sink {
  override fun ready() {}; override fun text(text: String, final: Boolean) {}
  override fun completed() {}; override fun failed(code: String) {}; override fun released(restored: Boolean) {}
  override fun live(event: LiveAudioEvent) {}
}

/** Records each effect with whether the microphone was already capturing when it arrived. */
private class Cues(var audible: Boolean = true) : LiveConnectCuePolicy.Sink {
  lateinit var driver: MossLiveDriver
  val log = mutableListOf<Pair<LiveConnectCuePolicy.Effect, Boolean>>()
  override fun audible() = audible
  override fun apply(effect: LiveConnectCuePolicy.Effect) { synchronized(this) { log += effect to ((driver.field("io") as LiveAudioIo?)?.capturing == true) } }
  fun effects() = log.map { it.first }
  fun beats() = effects().count { it is LiveConnectCuePolicy.Effect.Beat }
}

private fun tick(ms: Long) { SystemClock.now += ms }
private fun MossLiveDriver.handshake() {
  val open = javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "Open" }
  call("handle", open.declaredConstructors.single().newInstance(field("connectionGeneration"), field("socket")))
  call("handleEvent", MossWireProtocol.Event.SessionAttached("provider-1"))
  call("handleEvent", MossWireProtocol.Event.MediaConfigured(48000, null, null))
  call("handleEvent", MossWireProtocol.Event.SessionUpdated(null))
}
/** Worker turns over [ms], 50 ms apart (each turn also waits up to 10 ms on the real work queue). */
private fun MossLiveDriver.wait(ms: Long) { var left = ms; while(left > 0) { tick(50); left -= 50; call("step") } }

/**
 * Connect feedback in the real MossLiveDriver worker (host fakes): dialing while connecting, silence
 * before the microphone or preroll, the reconnect drain, and no pulse into a wake capture.
 */
fun main() {
  EngineConfig.credential = "fixture-key"
  val http: OkHttpClient = LiveConnectHttp.sharedClient()
  fun driver(cues: Cues, capture: StandbyVadEngine? = null): MossLiveDriver {
    val d = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = "none"), capture, http, cues)
    d.javaClass.getDeclaredField("sink").apply { isAccessible = true }.set(d, Events())
    cues.driver = d
    return d
  }

  // Slow manual start: pulses after the delay, silence strictly before capture starts, one connected tick.
  Cues().let { cues ->
    val live = driver(cues)
    live.call("openConnection", false)
    live.wait(300)
    check(cues.beats() == 0) { "nothing within the start cue's delay" }
    live.wait(2_700)
    check(cues.beats() == 3) { "${cues.effects()}" }
    live.handshake()
    val silence = cues.log.indexOfFirst { it.first is LiveConnectCuePolicy.Effect.Silence }
    check(silence > 0 && cues.log[silence].second == false) { "silenced before the microphone started: ${cues.log}" }
    check((cues.log[silence].first as LiveConnectCuePolicy.Effect.Silence).reason == "stopBeforeCapture")
    check(cues.effects().last() == LiveConnectCuePolicy.Effect.ConnectedTick && (live.field("io") as LiveAudioIo).capturing)
    val before = cues.log.size
    live.wait(5_000)
    check(cues.log.size == before) { "no pulse while connected" }
  }
  println("PASS slow start: dialing every 1.3 s after 350 ms; silence before capture; one connected tick")

  // Fast start: ready within the delay plays no pulse; only the stopBeforeCapture silence.
  Cues().let { cues ->
    val live = driver(cues)
    live.call("openConnection", false)
    live.wait(200)
    live.handshake()
    check(cues.beats() == 0 && LiveConnectCuePolicy.Effect.ConnectedTick !in cues.effects()) { "${cues.effects()}" }
  }
  println("PASS fast start: no dialing pulse and no connected tick")

  // Reconnect: the recorder keeps running, so what it buffered while the pulse played is dropped first.
  Cues().let { cues ->
    val live = driver(cues)
    live.call("openConnection", false); live.handshake()
    val io = live.field("io") as LiveAudioIo
    live.call("socketEnded", live.field("connectionGeneration"), "NETWORK_FAILED")
    live.call("iterate")
    check(live.field("connected") == false)
    live.wait(2_000)
    check(cues.beats() >= 1) { "reconnecting dials: ${cues.effects()}" }
    // LiveLink waits out its backoff, then reconnects on a worker turn.
    var turns = 0
    while(live.field("socket") == null && turns++ < 400) live.wait(50)
    io.buffered = 6_400
    live.handshake()
    check(io.discards == 1 && io.buffered == 0) { "buffered pulse audio drained before upload" }
    check(live.field("connected") == true && cues.effects().last() == LiveConnectCuePolicy.Effect.ConnectedTick)
  }
  println("PASS reconnect: dials while reconnecting; the recorder's buffered audio is dropped before upload")

  // Hey Taku, slow connect: while the user keeps talking the wake capture keeps their words and no pulse
  // plays; at the first pause the command becomes the preroll, the microphone is released, and dialing starts.
  Cues().let { cues ->
    val capture = StandbyVadEngine(Context(), "", {}, {})
    val live = driver(cues, capture)
    live.call("openConnection", false)
    check(live.field("io") == null) { "the wake capture owns the microphone during connect" }
    live.wait(3_000)
    check(cues.beats() == 0 && !capture.taken) { "no pulse over the user's command: ${cues.effects()}" }
    capture.quietMs = LiveConnectCuePolicy.WAKE_QUIET_MS
    live.wait(50)
    check(capture.taken && live.field("standbyVad") == null) { "the command was claimed before the first pulse" }
    check((live.field("preroll") as ByteArray).size == 4)
    val io = live.field("io") as LiveAudioIo
    check(io.prepared && io.capturing) { "the echo-cancelled Live recorder takes over at the handover" }
    check(cues.log.single().let { it.first == LiveConnectCuePolicy.Effect.Beat(1) && it.second }) { "the first pulse plays only once the Live recorder runs: ${cues.log}" }
    // The user goes on after the pause: the Live recorder keeps it until the provider is ready.
    LiveAudioIo.captureUpload = true
    try { live.wait(1_300) } finally { LiveAudioIo.captureUpload = false }
    check(cues.beats() == 2)
    val held = (live.field("heldSpeech") as java.io.ByteArrayOutputStream).size()
    check(held > 0) { "speech after the pause is held" }
    live.handshake()
    check(io.discards == 0) { "held speech is never discarded as pulse audio" }
    check(live.field("preroll") == null && live.field("heldSpeech") == null && live.field("connected") == true)
    val sent = (live.field("socket") as okhttp3.WebSocket).binary.flatMap { it.drop(1) }
    check(sent.take(4) == listOf<Byte>(1, 2, 3, 4) && sent.size == 4 + held && sent.drop(4).chunked(2).all { it == listOf<Byte>(1, 2) }) {
      "the command, then everything said after the pause, in order: $sent" }
    check(cues.effects().last() == LiveConnectCuePolicy.Effect.ConnectedTick)
  }
  // A pause in silent/vibrate/DND mode hands nothing over: the capture keeps listening until ready.
  Cues(audible = false).let { cues ->
    val capture = StandbyVadEngine(Context(), "", {}, {}).also { it.quietMs = 5_000 }
    val live = driver(cues, capture)
    live.call("openConnection", false)
    live.wait(3_000)
    check(!capture.taken && live.field("io") == null && cues.beats() == 0)
    live.handshake()
    check(capture.taken)
  }
  // A fast wake connect never hands over early either.
  Cues().let { cues ->
    val capture = StandbyVadEngine(Context(), "", {}, {}).also { it.quietMs = 5_000 }
    val live = driver(cues, capture)
    live.call("openConnection", false)
    live.wait(300)
    check(!capture.taken)
    live.handshake()
    check(capture.taken && cues.beats() == 0)
  }
  println("PASS wake handoff: no pulse over the user's words; dialing after the first pause, command kept as preroll")

  // Silent / vibrate / DND: nothing audible, nothing to tick for.
  Cues(audible = false).let { cues ->
    val live = driver(cues)
    live.call("openConnection", false)
    live.wait(4_000)
    live.handshake()
    check(cues.beats() == 0 && LiveConnectCuePolicy.Effect.ConnectedTick !in cues.effects())
  }
  println("PASS quiet ringer: no dialing pulse")

  // A slow credential read no longer stalls the rhythm: the worker keeps dialing while the broker answers.
  fun pending(cues: Cues, during: (MossLiveDriver, java.util.concurrent.CountDownLatch) -> Unit) {
    val gate = java.util.concurrent.CountDownLatch(1)
    EngineConfig.pending = gate
    val live = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = "none"), null, http, cues)
    cues.driver = live
    try {
      live.start(Events())
      val deadline = System.nanoTime() + 2_000_000_000L
      while(live.field("credential") == null && System.nanoTime() < deadline) Thread.sleep(5)
      check(live.field("credential") != null) { "the worker is waiting for the credential" }
      during(live, gate)
    } finally {
      EngineConfig.pending = null; gate.countDown(); live.close()
      (live.field("worker") as Thread).join(3_000)
      check(!(live.field("worker") as Thread).isAlive) { "worker ended" }
    }
  }
  fun waitFor(what: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + 2_000_000_000L
    while(!condition() && System.nanoTime() < deadline) Thread.sleep(5)
    check(condition()) { what }
  }
  Cues().let { cues ->
    pending(cues) { live, gate ->
      tick(2_000)
      waitFor("a pulse while the broker has not answered: ${cues.effects()}") { synchronized(cues) { cues.beats() } >= 1 }
      check(live.field("socket") == null && live.field("credential") != null)
      gate.countDown()
      waitFor("the connection proceeds once the key arrives") { live.field("socket") != null }
    }
  }
  println("PASS slow credential: dialing keeps its rhythm while the broker read is pending")
  Cues().let { cues ->
    pending(cues) { live, _ ->
      val closed = EngineConfig.closedReads
      live.live(LiveAudioCommand.Mute(true))
      waitFor("mute ends the wait and silences") { synchronized(cues) { cues.effects().any { it is LiveConnectCuePolicy.Effect.Silence && it.reason == "muted" } } }
      waitFor("the pending read is closed") { EngineConfig.closedReads == closed + 1 }
      val beats = synchronized(cues) { cues.beats() }
      tick(5_000); Thread.sleep(100)
      check(synchronized(cues) { cues.beats() } == beats && live.field("socket") == null) { "nothing dials or connects while muted" }
    }
  }
  Cues().let { cues ->
    pending(cues) { live, _ ->
      tick(2_000)
      waitFor("dialing") { synchronized(cues) { cues.beats() } >= 1 }
      live.close()
      (live.field("worker") as Thread).join(3_000)
      val last = synchronized(cues) { cues.effects().last() }
      check(last is LiveConnectCuePolicy.Effect.Silence && last.reason == "released") { "$last" }
    }
  }
  // A failure while waiting (here the wake audio expired at the handover) still closes the pending read.
  Cues().let { cues ->
    val gate = java.util.concurrent.CountDownLatch(1)
    EngineConfig.pending = gate
    val capture = StandbyVadEngine(Context(), "", {}, {}).also { it.quietMs = 5_000; it.expired = true }
    val live = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = "none"), capture, http, cues)
    cues.driver = live
    val closed = EngineConfig.closedReads
    try {
      live.start(Events())
      waitFor("the worker is waiting for the credential") { live.field("credential") != null }
      tick(400)
      val worker = live.field("worker") as Thread
      worker.join(3_000)
      check(!worker.isAlive) { "the handover failure ended the session" }
      waitFor("the pending read was closed, not left to its timeout") { EngineConfig.closedReads == closed + 1 }
      check(synchronized(cues) { cues.effects().last() }.let { it is LiveConnectCuePolicy.Effect.Silence })
    } finally { EngineConfig.pending = null; gate.countDown(); live.close() }
  }
  println("PASS slow credential: mute, close or a failure during the read ends the wait, closes the read, silences")

  // Closing while dialing releases the player when the worker ends.
  Cues().let { cues ->
    val live = driver(cues)
    live.call("openConnection", false)
    live.wait(2_000)
    check(cues.beats() == 2)
    live.close()
    live.call("run")
    val last = cues.effects().last() as LiveConnectCuePolicy.Effect.Silence
    check(last.reason == "released" && last.beats == 2) { "$last" }
    check(cues.effects().count { it is LiveConnectCuePolicy.Effect.Silence } == 1)
  }
  println("PASS close: the dialing pulse stops and the player is released with the lease")
}
