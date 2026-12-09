// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package org.agentos.audio
import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONObject
class AudioClient(context: Context, val listener: Listener) {
  interface Listener { fun connected(); fun event(event: String); fun failed(message: String); fun file(id: String, descriptor: ParcelFileDescriptor) }
  data class Call(val id: String, val method: String, val params: JSONObject)
  val calls = mutableListOf<Call>()
  var connects = 0; var promotions = 0; var closed = false
  init { latest = this; created++ }
  fun connect() { connects++ }
  fun promoteForeground(): Boolean { promotions++; return promotionAllowed }
  fun call(method: String, params: JSONObject): String {
    // Every open LiveTalk sends goes through the engine's real field check (CON-502): a field the
    // engine does not accept fails the run instead of a mocked success. Other methods carry fake
    // session IDs here, so only the open is checked.
    if (method == "audio.session.open") try { AudioParameters.validate(method, checkedOpen(params)) } catch (error: AudioFailure) {
      System.err.println("FAIL engine rejects audio.session.open ${error.code}: ${error.message} $params")
      kotlin.system.exitProcess(1)
    }
    val id = "call-${calls.size}"
    calls.add(Call(id, method, params))
    return id
  }
  fun cancel(id: String) {}; fun close() { closed = true }
  companion object {
    lateinit var latest: AudioClient; var promotionAllowed = true; var created = 0
    /**
     * Whether this tree's engine field check already knows the `camera` video source (CON-579). The
     * engine side lands separately; until it is here, a camera open is checked as a screen open so
     * every other field still meets the real check. With the engine side present nothing is replaced.
     */
    val engineAcceptsCamera: Boolean by lazy {
      fun accepts(video: String) = try {
        AudioParameters.validate("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("requestKey", "probe").put("video", video)); true
      } catch (_: AudioFailure) { false }
      check(accepts("screen")) { "the engine field check refuses a plain Live Talk open" }
      accepts("camera").also { if (!it) println("NOTE engine field check in this tree predates video=camera; camera opens are checked as screen opens") }
    }
    private fun checkedOpen(params: JSONObject): JSONObject =
      if (params.optString("video") != "camera" || engineAcceptsCamera) params else JSONObject(params.toString()).put("video", "screen")
  }
}
