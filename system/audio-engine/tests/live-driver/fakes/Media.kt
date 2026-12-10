// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package org.agentos.audio
import android.content.Context
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
internal open class LiveOutputTurn(val id: String, val inputId: String?) {
  val text = StringBuilder(); var final = false; var interrupted = false; var complete = false
  var pendingBytes = 0; var startFrame = -1L
}
internal class LiveAudioIo(context: Context, failure: AtomicReference<String?>, stopped: AtomicBoolean,
  allowed: () -> Boolean, private val listener: Listener, rate: Int = 24000) {
  interface Listener {
    fun emit(event: LiveAudioEvent); fun level(level: Float, frames: Int); fun upload(bytes: ByteArray, count: Int): Boolean
    fun localSpeechStarted(); fun localSpeechMayEnd(): Boolean = true; fun speechChanged(active: Boolean) {}
    fun remember(turn: LiveOutputTurn) {}; fun chunkPlayed(ack: PlaybackChunkAck) {}; fun turnPlayed(turn: LiveOutputTurn) {}
  }
  var active = false; var speaking = false; var prepared = false; var capturing = false
  var outputRate = rate; var prepares = 0; var reconfigures = 0; var released = 0
  var routeMs: Long? = null; var recordAecMs: Long? = null; var trackMs: Long? = null
  val outputs = ArrayDeque<LiveOutputTurn>()
  val capturedFrames = 0L; val uploadedFrames = 0L; val playbackFrames = 0L
  fun prepare() { check(!prepared) { "prepared twice" }; prepared = true; active = true; prepares++; routeMs = 5; recordAecMs = 7; trackMs = 3; android.os.SystemClock.now += prepareMs }
  fun startCapture() { if(!prepared) prepare(); capturing = true }
  fun reconfigureOutputRate(rate: Int) { if(rate != outputRate) { check(!capturing) { "rate change after capture" }; outputRate = rate; reconfigures++ } }
  fun start() { if(!prepared) prepare(); startCapture() }
  /** With [captureUpload] capture hands a frame to the driver's upload, as the real recorder loop does. */
  /** Bytes the next [discardBuffered] reports; counts calls so tests see the reconnect drain. */
  var buffered = 0; var discards = 0
  fun discardBuffered(): Int { discards++; return buffered.also { buffered = 0 } }
  fun resumeClock() {}; fun stopNow() {}; fun capture() { if(captureUpload) listener.upload(byteArrayOf(1, 2), 2) }; fun play() {}
  fun release(): Boolean { active = false; prepared = false; capturing = false; released++; return true }; fun clear() { outputs.clear() }
  /** As the real one: a change is emitted as a Speech event before the driver's callback runs. */
  fun setSpeech(value: Boolean) {
    if(speaking == value) return
    speaking = value
    if(emitSpeech) listener.emit(LiveAudioEvent.Speech(value))
    listener.speechChanged(value)
  }
  fun resetVoice() {}
  /** Like the real one, a fully played chunk is acknowledged (chunkPlayed) before local playback is cleared. */
  fun stopPlayback(reason: String, turn: LiveOutputTurn?): Long {
    if(ackOnStop) listener.chunkPlayed(PlaybackChunkAck("run", "turn", "chunk"))
    outputs.clear(); return 0L
  }
  /** MossLiveDriver tests predate Speech events from the fake; the Gemini/Grok tests turn them on. */
  companion object { var captureUpload = false; var ackOnStop = false; var emitSpeech = false
    /** How long [prepare] blocks (advances the fake clock), as opening the real route and echo canceller can. */
    var prepareMs = 0L }
  fun enqueue(turn: LiveOutputTurn, data: ByteArray, ack: PlaybackChunkAck? = null) { turn.pendingBytes += data.size }
}
internal class LiveVideoIo(context: Context, val listener: Listener) {
  interface Listener {
    fun started(capture: Long, source: String); fun frame(capture: Long, source: String, us: Long, key: Boolean, data: ByteArray)
    fun masked(capture: Long, source: String, value: Boolean, reason: String); fun stopped(capture: Long, source: String, reason: String)
  }
  /** Tokens of every start, in order, so tests can replay callbacks of an earlier capture instance. */
  val captures = mutableListOf<Long>()
  var fps = 0
  init { last = this }
  enum class Output { H264, VP8, JPEG; companion object { fun encoded(codecName: String) = if(codecName == "vp8") VP8 else H264 } }
  var output: Output? = null
  @Volatile var pictureBudget = Int.MAX_VALUE
  var source = "none"
  var stops = 0
  fun start(source: String, output: Output, capture: Long, fps: Int = 0) { captures.add(capture); this.fps = fps; this.output = output; this.source = source; listener.started(capture, source) }
  fun requestKeyframe() {}; fun stop() { stops++; source = "none" }; fun release() {}
  companion object { const val CAPTURE_VIDEO_OUTPUT = "android.permission.CAPTURE_VIDEO_OUTPUT"; var hash: Long? = 0L; fun screenHash(context: Context): Long? = hash
    var last: LiveVideoIo? = null }
}
internal object EngineConfig {
  /** A fixture key lets openConnection() run; no network is used (newWebSocket is a fake). */
  var credential: String? = null
  /** When set, execute() blocks like a slow broker read until released or the operation is closed. */
  @Volatile var pending: java.util.concurrent.CountDownLatch? = null
  @Volatile var closedReads = 0
  class Control(value: JSONObject): AutoCloseable {
    @Volatile private var closed = false
    fun execute(): JSONObject {
      pending?.let { gate -> while(!closed && !gate.await(5, java.util.concurrent.TimeUnit.MILLISECONDS)) Unit }
      if(closed) { closedReads++; error("closed while reading") }
      return credential?.let { JSONObject().put("key", it) } ?: error("No credentials or network are used by this harness")
    }
    override fun close() { closed = true }
  }
}
internal object ModelResources { var ready = true; fun kwsReady(root: String) = ready; fun vadReady(root: String) = ready; fun root(context: Context) = ""; fun vadModel(root: String) = "" }
internal class StandbyVadEngine(context: Context, model: String, val onWake: (ByteArray) -> Unit, val onPaused: (String?) -> Unit, keywords: List<String>? = null) {
  var taken=false; var expired=false; var blocked: String?=null; var stopped=false
  /** Trailing quiet of the kept command; tests move it as if the user spoke or paused. */
  var quietMs=0L
  fun yieldReason(): String? = blocked
  fun handoffQuietMs(): Long = quietMs
  fun start() {}; fun stop() { stopped=true }; fun takeWakeAudio(): ByteArray { check(!taken);taken=true;if(expired)throw AudioFailure("WAKE_CAPTURE_EXPIRED","expired");return byteArrayOf(1,2,3,4) }
}
/** The real hooks need the OkHttp jar; LiveConnectHttpTest exercises them. */
internal object LiveConnectHttp { fun sharedClient() = okhttp3.OkHttpClient.Builder().build() }
