// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package org.agentos.audio
import android.content.Context
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
internal class LiveAudioIo(context: Context, failure: AtomicReference<String?>, stopped: AtomicBoolean,
  allowed: () -> Boolean, private val listener: Listener, rate: Int) : LiveAudioDevice {
  interface Listener : LiveAudioListener
  override var active = false; override var speaking = false
  override val outputs = ArrayDeque<LiveOutputTurn>()
  override val capturedFrames = 0L; override val uploadedFrames = 0L; override val playbackFrames = 0L
  override fun start() { active = true }; override fun resumeClock() {}; override fun stopNow() {}; override fun capture() {}; override fun play() {}
  override fun release(): Boolean { active = false; return true }; override fun clear() { outputs.clear() }
  override fun setSpeech(active: Boolean) { speaking = active; listener.speechChanged(active) }
  override fun stopPlayback(state: String, current: LiveOutputTurn?): Long { outputs.clear(); return 0L }
  override fun enqueue(turn: LiveOutputTurn, bytes: ByteArray, ack: PlaybackChunkAck?) { turn.pendingBytes += bytes.size }
}
internal class LiveVideoIo(context: Context, private val listener: Listener) {
  interface Listener {
    fun started(source: String); fun frame(source: String, us: Long, key: Boolean, data: ByteArray)
    fun masked(source: String, value: Boolean, reason: String); fun stopped(source: String, reason: String)
  }
  fun start(source: String, codec: String) { listener.started(source) }
  fun requestKeyframe() {}; fun stop() {}; fun release() {}
  companion object { const val CAPTURE_VIDEO_OUTPUT = "android.permission.CAPTURE_VIDEO_OUTPUT" }
}
internal object EngineConfig { class Control(value: JSONObject): AutoCloseable {
  fun execute(): JSONObject = error("No credentials or network are used by this harness")
  override fun close() {}
} }
internal object ModelResources { var ready = true; fun vadReady(root: String) = ready; fun root(context: Context) = ""; fun vadModel(root: String) = "" }
internal class StandbyVadEngine(context: Context, model: String, onWake: (ByteArray) -> Unit, onPaused: (String?) -> Unit) {
  fun start() {}; fun stop() {}
}
