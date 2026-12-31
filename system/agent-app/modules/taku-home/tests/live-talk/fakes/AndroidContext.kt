// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package android.content
open class Context {
  fun <T> getSystemService(type: Class<T>): T = type.getDeclaredConstructor().newInstance()
  fun checkSelfPermission(name: String): Int = 0
  val contentResolver = ContentResolver()
}
/** Answers Taku Audio's settings read with [settings]; null stands for a phone where it cannot be reached. */
class ContentResolver {
  fun call(uri: android.net.Uri, method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {
    check(uri.value == "content://org.agentos.audio.open-access" && method == "settings") { "$uri $method" }
    return settings?.let { android.os.Bundle(mapOf("result" to org.json.JSONObject().put("ok", true).put("result", it).toString())) }
  }
  companion object { @Volatile var settings: org.json.JSONObject? = null }
}
