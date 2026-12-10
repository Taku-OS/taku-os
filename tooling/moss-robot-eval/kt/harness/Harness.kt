// SPDX-License-Identifier: Apache-2.0
// Runs the engine's real MOSS-Live driver and robot fast path on a Mac against the real MOSS-Live
// service and the real MOZI gateway. Only the phone hardware is replaced (see ../fakes, EngineFakes.kt).
// stdin: one JSON command per line ({"op":"say","id":..,"pcm":path} | {"op":"estop"} | {"op":"close"}).
// stdout / events.jsonl: one JSON event per line. The provider key is read into memory only and never written.
package org.agentos.audio

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong

internal object Harness {
  var cameraPort = 0
  lateinit var out: File
  private var keyFile = ""
  private val t0 = System.nanoTime()
  val frames = AtomicLong()
  private val audioUp = AtomicLong(); private val videoUp = AtomicLong(); private val audioDown = AtomicLong()
  private lateinit var events: java.io.PrintWriter
  private var speaker: FileOutputStream? = null
  private var speakerRate = 0
  private val speakerIndex by lazy { java.io.PrintWriter(File(out, "model_audio_index.txt").bufferedWriter()) }

  fun mossKey(): String = File(keyFile).readText().trim()
  fun masked(): String = "•••• " + mossKey().takeLast(4)

  @Synchronized fun event(type: String, data: JSONObject = JSONObject()) {
    val line = JSONObject().put("t", (System.nanoTime() - t0) / 1_000_000L).put("type", type).put("data", data).toString()
    events.println(line); events.flush()
    println(line); System.out.flush()
  }

  /** The engine-wide client, with a tap that records every text frame both ways (binary frames are counted). */
  val client: OkHttpClient by lazy { Tap() }

  /** The engine's shared-client settings (LiveConnectHttp.sharedClient) without its Android timing hooks. */
  class Tap : OkHttpClient() {
    private val real = OkHttpClient.Builder().connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS).readTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
      .pingInterval(20, java.util.concurrent.TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
      event("ws_connect", JSONObject().put("url", request.url.toString()).put("auth", masked()))
      lateinit var wrapped: WebSocket
      val inner = real.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { event("ws_open", JSONObject().put("http", response.code)); listener.onOpen(wrapped, response) }
        override fun onMessage(webSocket: WebSocket, text: String) { inbound(text); listener.onMessage(wrapped, text) }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { audioDown.addAndGet(bytes.size.toLong()); listener.onMessage(wrapped, bytes) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { event("ws_closing", JSONObject().put("code", code).put("reason", reason)); listener.onClosing(wrapped, code, reason) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { listener.onClosed(wrapped, code, reason) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { event("ws_failure", JSONObject().put("error", t.javaClass.simpleName).put("http", response?.code ?: 0)); listener.onFailure(wrapped, t, response) }
      })
      wrapped = object : WebSocket {
        override fun request() = inner.request()
        override fun queueSize() = inner.queueSize()
        override fun send(text: String): Boolean { outbound(text); return inner.send(text) }
        override fun send(bytes: ByteString): Boolean {
          if(bytes.size > 0 && bytes[0].toInt() == 0) audioUp.addAndGet(bytes.size.toLong()) else videoUp.addAndGet(bytes.size.toLong())
          return inner.send(bytes)
        }
        override fun close(code: Int, reason: String?) = inner.close(code, reason)
        override fun cancel() = inner.cancel()
      }
      return wrapped
    }
  }

  private fun outbound(text: String) {
    val json = runCatching { JSONObject(text) }.getOrNull()
    if(json?.optString("action") == "session.update") File(out, "session_update_${System.nanoTime()}.json").writeText(json.toString(2))
    event("ws_out", JSONObject().put("frame", json ?: text))
  }
  private fun inbound(text: String) { event("ws_in", JSONObject().put("frame", runCatching { JSONObject(text) }.getOrNull() ?: text)) }

  @JvmStatic fun main(args: Array<String>) {
    val opts = args.toList().chunked(2).associate { it[0].removePrefix("--") to it[1] }
    out = File(opts.getValue("out")).apply { mkdirs() }
    keyFile = opts.getValue("key-file")
    cameraPort = opts.getValue("camera-port").toInt()
    events = java.io.PrintWriter(File(out, "events.jsonl").bufferedWriter())
    android.util.Log.sink = { level, tag, msg -> event("log", JSONObject().put("level", level).put("tag", tag).put("msg", msg)) }
    android.media.FakeMic.onUtterance = { phase, id -> event("mic_$phase", JSONObject().put("id", id)) }
    android.media.FakeSpeaker.sink = { b, o, n, rate ->
      synchronized(this) {
        if(speaker == null || speakerRate != rate) { speaker?.close(); speakerRate = rate; speaker = FileOutputStream(File(out, "model_audio_${rate}hz_s16le.pcm"), true) }
        speaker!!.write(b, o, n)
        // When each piece reached the speaker, so the archived audio can be laid on a timeline afterwards.
        speakerIndex.println("${(System.nanoTime() - t0) / 1_000_000L} $rate $n"); speakerIndex.flush()
      }
    }
    val token = File(opts.getValue("robot-token-file")).readText().trim()
    val robot = RobotMode(RobotControlBridge(client, opts.getValue("gateway"), { token }), opts["fps"]?.toInt() ?: MossWireProtocol.CAMERA_FPS)
    val driver = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = AudioProfiles.LIVE_MOSS), null, robotMode = robot)
    driver.start(object : AudioDriver.Sink {
      override fun ready() { event("ready") }
      override fun text(text: String, final: Boolean) { event("text", JSONObject().put("text", text).put("final", final)) }
      override fun completed() { event("completed") }
      override fun failed(code: String) { event("failed", JSONObject().put("code", code)) }
      override fun released(restored: Boolean) { event("released") }
      override fun live(event: LiveAudioEvent) { event("live", JSONObject().put("kind", event.javaClass.simpleName).put("event", event.toString())) }
    })
    Thread({
      while(true) {
        Thread.sleep(1000)
        event("meter", JSONObject().put("audio_up", audioUp.getAndSet(0)).put("video_up", videoUp.getAndSet(0)).put("audio_down", audioDown.getAndSet(0)).put("frames", frames.getAndSet(0)))
      }
    }, "meter").apply { isDaemon = true }.start()
    val stdin = System.`in`.bufferedReader()
    while(true) {
      val line = stdin.readLine() ?: break
      val cmd = runCatching { JSONObject(line) }.getOrNull() ?: continue
      when(cmd.optString("op")) {
        "say" -> { android.media.FakeMic.say(cmd.getString("id"), File(cmd.getString("pcm")).readBytes()); event("say_queued", JSONObject().put("id", cmd.getString("id")).put("text", cmd.optString("text"))) }
        "estop" -> { event("estop"); runCatching { driver.live(LiveAudioCommand.RobotStop("user")) }.onFailure { event("estop_error", JSONObject().put("error", it.message)) } }
        "close" -> break
      }
    }
    event("closing")
    runCatching { driver.finish() }
    Thread.sleep(1500)
    synchronized(this) { speaker?.close() }
    events.close()
    Runtime.getRuntime().halt(0)
  }
}
