package org.agentos.agent.home.steward

import android.content.Context
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.distinctUntilChanged
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * The paired computers, mirrored from the JavaScript runtime (`setComputers`) so a notification's
 * Approve once can reach the bridge while the app's JavaScript is not running. App-private
 * SharedPreferences; nothing else reads them.
 */
object StewardComputers {
  private const val PREFS = "taku-steward"
  private const val KEY = "computers"

  data class Computer(val computerId: String, val name: String, val token: String, val urls: List<String>)

  fun paired(context: Context) = kotlinx.coroutines.flow.callbackFlow {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun publish() { trySend(JSONArray(prefs.getString(KEY, "[]")).length() > 0) }
    val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == KEY) publish() }
    prefs.registerOnSharedPreferenceChangeListener(listener)
    publish()
    awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
  }.distinctUntilChanged()

  fun save(context: Context, json: String) {
    // Validate before storing: a malformed mirror must not replace the last good one.
    val current = parse(json).map { it.computerId }.toSet()
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val previous = JSONArray(prefs.getString(KEY, "[]"))
    val known = (0 until previous.length()).mapNotNull { previous.optJSONObject(it)?.optString("computerId") }.toSet()
    prefs.edit().putString(KEY, json).apply()
    val removed = known - current
    if (removed.isNotEmpty()) {
      val app = context.applicationContext
      StewardIsland.dispatch { StewardNotifications.cancelRemoved(app, removed, known) }
    }
  }

  fun find(context: Context, computerId: String): Computer? =
    parse(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]").firstOrNull { it.computerId == computerId }

  internal fun parse(json: String): List<Computer> {
    val array = JSONArray(json)
    return (0 until array.length()).mapNotNull { index ->
      val value = array.optJSONObject(index) ?: return@mapNotNull null
      // Older mirrors contained fallback candidates without pairing provenance. JS remirrors on startup.
      val origin = value.optString("pairedUrl")
      val paired = runCatching { java.net.URI(origin) }.getOrNull() ?: return@mapNotNull null
      if (paired.scheme !in setOf("https", "http") || paired.host == null || paired.userInfo != null ||
          paired.rawPath.isNotEmpty() || paired.rawQuery != null || paired.rawFragment != null) return@mapNotNull null
      val candidates = value.optJSONArray("urls") ?: JSONArray()
      val loopback = paired.host.lowercase() in setOf("localhost", "127.0.0.1", "[::1]")
      val urls = ((0 until candidates.length()).map { candidates.optString(it) }.filter {
        it == origin || (loopback && Regex("""https?://[a-zA-Z0-9.-]+\\.local(:[0-9]+)?""").matches(it))
      } + origin).distinct()
      Computer(value.optString("computerId"), value.optString("name"), value.optString("token"),
        urls)
        .takeIf { it.computerId.isNotBlank() && it.token.isNotBlank() && it.urls.isNotEmpty() }
    }
  }
}

/** The two bridge calls Approve once needs, over plain HttpURLConnection with short deadlines. */
object StewardBridge {
  class BridgeException(val code: String, message: String) : IOException(message)

  fun approveOnce(computer: StewardComputers.Computer, sessionId: String, approvalId: String) {
    var failure: Exception? = null
    for (base in computer.urls) {
      try {
        val path = "/api/sessions/" + URLEncoder.encode(sessionId, "UTF-8").replace("+", "%20")
        val (device, nonce, proof) = BridgeAuth.challenge(computer.token, computer.computerId)
        val info = try { request(base, null, "GET", "/api/info?device=$device&nonce=$nonce", null) } catch (e: Exception) {
          failure = e
          continue
        }
        if (info.optString("computerId") != computer.computerId || info.optString("proof") != proof) continue
        request(base, computer.token, "POST", "$path/approve", JSONObject().put("approvalId", approvalId).put("decision", "allow_once"))
        return
      } catch (e: BridgeException) {
        throw e
      } catch (e: IOException) {
        failure = e
      }
    }
    throw failure ?: BridgeException("UNREACHABLE", "no address answered")
  }

  private fun request(base: String, token: String?, method: String, path: String, body: JSONObject?): JSONObject {
    val connection = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
    try {
      connection.requestMethod = method
      connection.connectTimeout = 4000
      connection.readTimeout = 8000
      connection.instanceFollowRedirects = false
      if (token != null) connection.setRequestProperty("Authorization", BridgeAuth.authorization(token, method, path, body?.toString().orEmpty()))
      connection.setRequestProperty("Accept", "application/json")
      if (body != null) {
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
      }
      val status = connection.responseCode
      val text = (if (status in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
      if (status !in 200..299) {
        val code = runCatching { JSONObject(text).let { it.optJSONObject("error")?.optString("code") ?: it.optString("code") } }.getOrNull()
        throw BridgeException(code?.ifBlank { null } ?: "HTTP_$status", "the bridge answered $status")
      }
      return if (text.isBlank()) JSONObject() else JSONObject(text)
    } finally {
      connection.disconnect()
    }
  }
}
