// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.provider.Settings
import okhttp3.WebSocket
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicReference

private fun MossLiveDriver.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
private fun MossLiveDriver.set(name: String, value: Any?) = field(name).set(this, value)
private fun MossLiveDriver.get(name: String): Any? = field(name).get(this)
private fun MossLiveDriver.invoke(name: String, vararg args: Any?): Any? = try {
  javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
} catch(error: InvocationTargetException) { throw error.targetException }
private fun MossLiveDriver.drain() {
  @Suppress("UNCHECKED_CAST") val queue = get("work") as ArrayBlockingQueue<Any>
  while(true) invoke("handle", queue.poll() ?: break)
}
private val MossLiveDriver.moss get() = get("socket") as WebSocket
private fun MossLiveDriver.actions(name: String) = moss.messages.map(::JSONObject).filter { it.optString("action") == name }
private fun MossLiveDriver.frames(tag: Byte) = moss.binaries.filter { it.isNotEmpty() && it[0] == tag }
@Suppress("UNCHECKED_CAST")
private fun MossLiveDriver.failure() = (get("failure") as AtomicReference<String?>).get()
/** Runs the worker loop's media steps for [ms] of real time, as [MossLiveDriver.run] does while connected. */
private fun MossLiveDriver.pump(ms: Long, until: () -> Boolean = { false }) {
  val end = System.nanoTime() + ms * 1_000_000
  while(System.nanoTime() < end && !until()) {
    check(failure() == null) { "session failed: ${failure()}" }
    val io = get("io") as LiveAudioDevice
    io.capture(); io.play(); drain()
    Thread.sleep(5)
  }
}

private val events = mutableListOf<LiveAudioEvent>()
private fun driver(video: String? = "none"): MossLiveDriver {
  val driver = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = video))
  driver.set("sink", object : AudioDriver.Sink {
    override fun ready() {}; override fun text(text: String, final: Boolean) {}
    override fun completed() {}; override fun failed(code: String) { error(code) }; override fun released(restored: Boolean) {}
    override fun live(event: LiveAudioEvent) { events.add(event) }
  })
  driver.set("socket", WebSocket())
  driver.set("videoCodec", "h264")
  return driver
}
private fun MossLiveDriver.reply(run: String, chunks: Int, done: Boolean = true) {
  invoke("conversation", MossWireProtocol.Event.AudioStarted(run, "turn"))
  for(i in 1..chunks) {
    invoke("conversation", MossWireProtocol.Event.AudioContext(run, "turn", "chunk-$i"))
    invoke("handleAudio", ByteArray(CHUNK_BYTES) { (it % 7).toByte() })
  }
  if(done) invoke("conversation", MossWireProtocol.Event.AudioDone(run, "turn"))
}
private fun failureCode(block: () -> Unit): String? = try { block(); null } catch(error: AudioFailure) { error.code }

private fun freePort() = ServerSocket(0).use { it.localPort }
private fun board(python: String, tooling: File, port: Int, vararg extra: String): Process {
  val process = ProcessBuilder(listOf(python, "-B", "-m", "taku_live_peripheral.board", "--host", "127.0.0.1", "--port", "$port",
    "--mic", "synthetic", "--speaker", "null") + extra).directory(tooling).redirectErrorStream(true)
    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
  val deadline = System.nanoTime() + 15_000_000_000
  while(true) {
    check(process.isAlive) { "the board daemon exited at start" }
    if(runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess) return process
    check(System.nanoTime() < deadline) { "the board daemon did not listen" }
    Thread.sleep(100)
  }
}

/** 100 ms of 48 kHz PCM16, the size of one reply chunk in these cases. */
private const val CHUNK_BYTES = 9600

/**
 * MossLiveDriver with the real peripheral link against the real board daemon
 * (`tooling/live-peripheral`, hardware-free devices) over a local WebSocket. The provider socket
 * and the Android services are the fakes under ../live-driver/fakes, so this covers everything on
 * the phone side between the provider protocol and the board, and nothing of the phone's hardware.
 * Arguments: the Python interpreter that has `websockets`, `av` and `numpy`, and `tooling/live-peripheral`.
 */
fun main(args: Array<String>) {
  val python = File(args[0]).let { if(it.exists()) it.absolutePath else args[0] }; val tooling = File(args[1])

  check(LivePeripheralConfig.parse(null, null) == null && LivePeripheralConfig.parse("  ", "x") == null)
  check(LivePeripheralConfig.parse("ws://192.168.1.20", null) == LivePeripheralConfig("192.168.1.20", 8765, "/live", LivePeripheralConfig.DEMO_TOKEN))
  check(LivePeripheralConfig.parse("ws://board.local:9000/x", " t ") == LivePeripheralConfig("board.local", 9000, "/x", "t"))
  for((url, token) in listOf("http://192.168.1.20" to null, "wss://192.168.1.20" to null, "192.168.1.20:8765" to null,
      "ws://u:p@192.168.1.20" to null, "ws://192.168.1.20/live?x=1" to null, "ws://192.168.1.20" to "a\r\nb", "ws://192.168.1.20" to "a b"))
    check(failureCode { LivePeripheralConfig.parse(url, token) } == "PERIPHERAL_UNAVAILABLE") { "accepted $url / $token" }
  println("PASS config: unset means the phone's own devices; only ws://host[:port][/path] and a header-safe token are accepted")

  val port = freePort()
  val daemon = board(python, tooling, port, "--token", "pair", "--camera", "synthetic", "--aec")
  try {
    Settings.Global.values[LivePeripheralSettings.URL] = "ws://127.0.0.1:$port/live"
    Settings.Global.values[LivePeripheralSettings.TOKEN] = "pair"

    // Microphone: the board's blocks reach the provider as tagged-v1 audio.
    val live = driver()
    live.invoke("ready")
    check(live.get("io") is LivePeripheralAudio && live.get("connected") == true)
    live.pump(800)
    val mic = live.frames(MossWireProtocol.TAG_AUDIO)
    check(mic.size in 12..24 && mic.all { it.size == 1281 }) { "microphone frames: ${mic.size}" }
    val peak = mic.maxOf { frame -> (1 until frame.size step 2).maxOf { kotlin.math.abs(((frame[it].toInt() and 255) or (frame[it + 1].toInt() shl 8)).toShort().toInt()) } }
    check(peak == 9000) { "microphone peak $peak" }
    check(events.any { it is LiveAudioEvent.Mic && !it.muted })
    println("PASS microphone: ${mic.size} board blocks in 0.8 s forwarded to the provider unchanged (peak $peak)")

    // A whole reply: receipts follow the board's speaker, in order, then the turn completes.
    events.clear()
    val started = System.nanoTime()
    live.reply("run-a", 5)
    live.pump(3000) { live.actions("playback.completed").isNotEmpty() }
    val tookMs = (System.nanoTime() - started) / 1_000_000
    check(live.actions("playback.chunk.completed").map { it.getString("chunk_id") } == (1..5).map { "chunk-$it" }) { live.actions("playback.chunk.completed").toString() }
    live.actions("playback.completed").single().let { check(it.getString("run_id") == "run-a" && it.getString("turn_id") == "turn") }
    check(tookMs in 450..1200) { "0.5 s of audio was acknowledged after $tookMs ms" }
    check(events.filterIsInstance<LiveAudioEvent.Playback>().map { it.state } == listOf("speaking", "stopped"))
    check((live.get("io") as LiveAudioDevice).outputs.isEmpty() && live.actions("playback.stopped").isEmpty())
    println("PASS reply: 5 chunks acknowledged in order and playback.completed after $tookMs ms for 500 ms of audio")

    // Two replies queued: the second starts only after the first finished; both complete.
    live.reply("run-b", 2); live.reply("run-c", 2)
    live.pump(3000) { live.actions("playback.completed").size == 3 }
    check(live.actions("playback.completed").map { it.getString("run_id") } == listOf("run-a", "run-b", "run-c"))
    check(live.actions("playback.stopped").isEmpty() && live.actions("playback.chunk.completed").size == 9)
    println("PASS queued replies: played one after the other, none cut off")

    // Barge-in: the provider stops a reply; finished chunks are acknowledged, the rest reported as heard time.
    events.clear()
    val before = live.actions("playback.chunk.completed").size
    val spoke = System.nanoTime()
    live.reply("run-d", 12, done = false)
    live.pump(450)
    live.invoke("conversation", MossWireProtocol.Event.AudioStop("run-d", "turn", "barge_in"))
    val heardFor = (System.nanoTime() - spoke) / 1_000_000
    val acknowledged = live.actions("playback.chunk.completed").size - before
    val stop = live.actions("playback.stopped").single()
    val heard = acknowledged * 100 + stop.getLong("played_audio_ms")
    check(stop.getString("run_id") == "run-d" && stop.getLong("played_audio_ms") in 0..100 && acknowledged in 2..5) { "$acknowledged $stop" }
    check(kotlin.math.abs(heard - heardFor) <= 200) { "reported $heard ms heard after $heardFor ms" }
    check(events.filterIsInstance<LiveAudioEvent.Playback>().map { it.state } == listOf("speaking", "interrupted"))
    live.pump(400)
    check(live.actions("playback.chunk.completed").size - before == acknowledged && live.actions("playback.completed").size == 3) { "audio played after the stop" }
    live.reply("run-e", 1)
    live.pump(2000) { live.actions("playback.completed").size == 4 }
    check(live.actions("playback.completed").last().getString("run_id") == "run-e") { "no reply after a barge-in" }
    println("PASS barge-in: stopped after $heardFor ms, provider told $heard ms were heard ($acknowledged chunks + ${stop.getLong("played_audio_ms")} ms); the next reply plays")

    // Camera: `camera` is the board's; frames reach the provider as tagged-v1 camera video, key frame first.
    events.clear()
    live.live(LiveAudioCommand.SetVideo("camera"))
    live.pump(4000) { live.frames(MossWireProtocol.TAG_CAMERA).size >= 3 }
    val camera = live.frames(MossWireProtocol.TAG_CAMERA)
    check(camera.size >= 3) { "camera frames: ${camera.size}" }
    check(live.actions("video.state").last().let { it.getString("source") == "camera" && it.getBoolean("enabled") })
    check(camera[0][9] == 1.toByte() && camera[0].copyOfRange(10, 14).contentEquals(byteArrayOf(0, 0, 0, 1))) { "the first frame is not an Annex B key frame" }
    val stamps = camera.map { frame -> (0 until 8).fold(0L) { value, i -> value or ((frame[1 + i].toLong() and 0xff) shl (8 * i)) } }
    val uploaded = (live.get("io") as LiveAudioDevice).uploadedFrames
    check(stamps == stamps.sorted() && stamps.first() > 0 && stamps.last() <= uploaded) { "capture times $stamps against $uploaded uploaded samples" }
    check(events.any { it is LiveAudioEvent.Video && it.source == "camera" && it.phase == "active" } && live.get("boardVideo") == true)
    println("PASS camera: ${camera.size} H.264 frames from the board, key frame first, stamped on the microphone clock (${stamps.last()} <= $uploaded)")

    // Screen stays on the phone: switching to it stops the board's camera.
    live.live(LiveAudioCommand.SetVideo("screen"))
    live.pump(300)
    val afterSwitch = live.frames(MossWireProtocol.TAG_CAMERA).size
    live.pump(1500)
    check(live.frames(MossWireProtocol.TAG_CAMERA).size == afterSwitch && live.get("boardVideo") == false && live.get("videoWanted") == "screen")
    check(live.actions("video.state").last().let { it.getString("source") == "screen" && it.getBoolean("enabled") })
    live.live(LiveAudioCommand.SetVideo("none")); live.pump(100)
    println("PASS screen: served by the phone; the board's camera stopped ($afterSwitch frames, none after)")

    // Cold standby needs the phone's microphone, so a board session stays connected.
    live.invoke("setStandby", "cold", null)
    check(live.get("standbyState") == "active" && events.any { it is LiveAudioEvent.Standby && it.reason == "COLD_UNAVAILABLE" })
    println("PASS standby: cold standby is unavailable with a board; the session stays connected")

    // Mute closes the link (the board's devices are released); unmute would open a new one.
    live.live(LiveAudioCommand.Mute(true)); live.drain()
    check(live.get("io") == null && live.failure() == null) { "mute left the link open or failed the session" }
    println("PASS mute: the link closes and the session does not fail")

    // One hub at a time, and a lost board ends the session instead of falling back to the phone's microphone.
    Thread.sleep(300)
    val first = driver(); first.invoke("ready"); first.pump(200)
    val second = driver()
    check(failureCode { second.invoke("ready") } == "PERIPHERAL_BUSY")
    daemon.destroyForcibly().waitFor()
    val lost = System.nanoTime()
    while(first.failure() == null && System.nanoTime() - lost < 4_000_000_000) {
      runCatching { (first.get("io") as LiveAudioDevice).capture() }.onFailure { (first.get("failure") as AtomicReference<String?>).compareAndSet(null, (it as? AudioFailure)?.code) }
      Thread.sleep(10)
    }
    check(first.failure() == "PERIPHERAL_LINK_LOST") { "lost board reported ${first.failure()}" }
    println("PASS link: a second hub is refused (PERIPHERAL_BUSY); a board that goes away ends the session with PERIPHERAL_LINK_LOST after ${(System.nanoTime() - lost) / 1_000_000} ms")
  } finally { daemon.destroyForcibly() }

  // Pairing and reachability.
  val otherPort = freePort()
  val other = board(python, tooling, otherPort, "--token", "another", "--camera", "none")
  try {
    Settings.Global.values[LivePeripheralSettings.URL] = "ws://127.0.0.1:$otherPort/live"
    check(failureCode { driver().invoke("ready") } == "PERIPHERAL_REJECTED")
    // Without a camera on the board, `camera` reports unavailable and the voice session goes on.
    Settings.Global.values[LivePeripheralSettings.TOKEN] = "another"
    events.clear()
    val voice = driver(); voice.invoke("ready")
    voice.live(LiveAudioCommand.SetVideo("camera")); voice.pump(300)
    check(events.any { it is LiveAudioEvent.Video && it.reason == "CAMERA_UNAVAILABLE" } && voice.get("videoWanted") == "none")
    check(voice.frames(MossWireProtocol.TAG_AUDIO).isNotEmpty())
    (voice.get("io") as LiveAudioDevice).release()
  } finally { other.destroyForcibly() }
  Settings.Global.values[LivePeripheralSettings.URL] = "ws://127.0.0.1:${freePort()}/live"
  check(failureCode { driver().invoke("ready") } == "PERIPHERAL_UNAVAILABLE")
  Settings.Global.values[LivePeripheralSettings.URL] = "http://127.0.0.1/live"
  check(failureCode { driver().invoke("ready") } == "PERIPHERAL_UNAVAILABLE")
  println("PASS pairing: wrong token PERIPHERAL_REJECTED; no board or a bad address PERIPHERAL_UNAVAILABLE; a board without a camera keeps the voice session")
  println("PASS LivePeripheralLinkTest")
}
