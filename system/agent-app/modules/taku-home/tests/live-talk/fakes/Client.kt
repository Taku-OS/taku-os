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
  var connectCalls = 0
  fun connect() { connects++; connectCalls++ }
  fun promoteForeground(camera: Boolean = false): Boolean { promotions++; return promotionAllowed }
  fun call(method: String, params: JSONObject): String {
    // Every open LiveTalk sends goes through the engine's real field check (CON-502): a field the
    // engine does not accept fails the run instead of a mocked success. Other methods carry fake
    // session IDs here, so only the open is checked.
    if (method == "audio.session.open") try { AudioParameters.validate(method, params) } catch (error: AudioFailure) {
      System.err.println("FAIL engine rejects audio.session.open ${error.code}: ${error.message} $params")
      kotlin.system.exitProcess(1)
    }
    val id = "call-${calls.size}"
    calls.add(Call(id, method, params))
    return id
  }
  fun cancel(id: String) {}; fun close() { closed = true }
  companion object { lateinit var latest: AudioClient; var promotionAllowed = true; var created = 0 }
}
