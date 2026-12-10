// SPDX-License-Identifier: Apache-2.0
// Eval-harness stand-ins for the engine pieces that need a phone: the camera (frames arrive already
// encoded from the harness's stage camera, exactly as MediaCodec would hand them over), the credential
// broker (the local MOSS key file) and the standby models (unused in robot mode).
package org.agentos.audio

import android.content.Context
import org.json.JSONObject
import java.io.DataInputStream
import java.net.Socket

internal class LiveVideoIo(context: Context, val listener: Listener) {
  interface Listener {
    fun started(capture: Long, source: String); fun frame(capture: Long, source: String, us: Long, key: Boolean, data: ByteArray)
    fun masked(capture: Long, source: String, value: Boolean, reason: String); fun stopped(capture: Long, source: String, reason: String)
  }
  enum class Output { H264, VP8, JPEG; companion object { fun encoded(codecName: String) = if(codecName == "vp8") VP8 else H264 } }
  @Volatile var pictureBudget = Int.MAX_VALUE
  @Volatile private var socket: Socket? = null
  @Volatile private var generation = 0L
  fun start(source: String, output: Output, capture: Long, fps: Int = MossWireProtocol.CAMERA_FPS) {
    stop()
    val mine = ++generation
    Harness.event("video_start", JSONObject().put("source", source).put("output", output.name).put("fps", fps))
    listener.started(capture, source)
    if(source != "camera") return
    Thread({
      try {
        val s = Socket("127.0.0.1", Harness.cameraPort); socket = s
        s.getOutputStream().apply { write("F$fps\n".toByteArray()); flush() }
        val input = DataInputStream(s.getInputStream().buffered())
        while(mine == generation) {
          val len = input.readInt(); val key = input.readByte().toInt() == 1
          val data = ByteArray(len); input.readFully(data)
          if(mine != generation) break
          Harness.frames.incrementAndGet()
          listener.frame(capture, source, System.nanoTime() / 1000, key, data)
        }
      } catch(e: Exception) { if(mine == generation) Harness.event("video_error", JSONObject().put("error", e.javaClass.simpleName)) }
    }, "fake-camera").apply { isDaemon = true }.start()
  }
  fun requestKeyframe() { runCatching { socket?.getOutputStream()?.apply { write("K\n".toByteArray()); flush() } } }
  fun stop() { generation++; runCatching { socket?.close() }; socket = null }
  fun release() = stop()
  companion object { const val CAPTURE_VIDEO_OUTPUT = "android.permission.CAPTURE_VIDEO_OUTPUT"; fun screenHash(context: Context): Long? = 0L }
}

internal object EngineConfig {
  class Control(value: JSONObject) : AutoCloseable {
    fun execute(): JSONObject = JSONObject().put("key", Harness.mossKey())
    override fun close() {}
  }
}
internal object ModelResources { fun kwsReady(root: String) = false; fun vadReady(root: String) = false; fun root(context: Context) = ""; fun vadModel(root: String) = "" }
internal class StandbyVadEngine(context: Context, model: String, val onWake: (ByteArray) -> Unit, val onPaused: (String?) -> Unit, keywords: List<String>? = null) {
  fun yieldReason(): String? = null
  fun handoffQuietMs(): Long = 0
  fun start() {}; fun stop() {}; fun takeWakeAudio(): ByteArray = ByteArray(0)
}
internal object LiveConnectHttp { fun sharedClient(): okhttp3.OkHttpClient = Harness.client }
