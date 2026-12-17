// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject

private fun engineEvent(client: AudioClient, data: JSONObject) =
  client.listener.event(JSONObject().put("type", "event").put("data", data.put("sessionId", "engine")).toString())
private fun liveEvent(client: AudioClient, value: JSONObject) = engineEvent(client, JSONObject().put("kind", "Live").put("live", value))
private fun openOk(client: AudioClient, timing: JSONObject) {
  val open = client.calls.last { it.method == "audio.session.open" }
  client.listener.event(JSONObject().put("type", "response").put("id", open.id).put("ok", true).put("result",
    JSONObject().put("sessionId", "engine").put("profileId", "moss-live").put("connectTiming", timing)).toString())
}
private fun engineTimings(ok: Boolean, extra: JSONObject.() -> Unit = {}) = JSONObject().put("ok", ok).put("dnsMs", 21).put("tlsMs", 80)
  .put("attachRttMs", 90).put("audioParallel", true).put("audioWaitMs", 0).put("totalEngineMs", 400).put("videoStartMs", JSONObject.NULL).apply(extra)

/** App-side connect breakdown and the one-shot prewarmed engine connection. */
fun main() {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {})
  try {
    // M4: a spare bound before connect is adopted once; promotion still happens on adoption.
    talk.begin(null)
    talk.prewarm()
    val spare = AudioClient.latest
    val created = AudioClient.created
    spare.listener.connected() // handshake completes while the conversation is created
    talk.noteConnectStage(talk.snapshot!!.sessionId, "createThreadMs", 35)
    SystemClock.now += 50
    talk.connect(talk.snapshot!!.sessionId)
    check(AudioClient.created == created && AudioClient.latest === spare) { "no second binding when a spare exists" }
    check(spare.promotions == 1 && spare.connects == 1) { "adoption still promotes the engine to the foreground" }
    check(spare.calls.count { it.method == "audio.session.open" } == 1) { "a configured spare opens at once" }
    // Honest readiness: progress before the engine is ready never shows an active session.
    liveEvent(spare, JSONObject().put("kind", "Connection").put("phase", "handshaking"))
    check(talk.snapshot!!.lifecycle == "connecting")
    openOk(spare, JSONObject().put("configCacheHit", true).put("configRefreshMs", JSONObject.NULL))
    SystemClock.now += 400
    liveEvent(spare, JSONObject().put("kind", "Mic").put("muted", false))
    liveEvent(spare, JSONObject().put("kind", "Connection").put("phase", "connected").put("timings", engineTimings(true)))
    val ok = talk.snapshot!!.connection.timings!!
    check(talk.snapshot!!.lifecycle == "active")
    check(ok.getString("entry") == "chat" && ok.getBoolean("ok") && ok.getLong("createThreadMs") == 35L && ok.getLong("preConnectMs") == 50L)
    check(ok.optLong("bindAndCapsMs", -1) == 0L && ok.optBoolean("spareClient") && ok.getBoolean("configCacheHit") && ok.isNull("configRefreshMs")) { "app stages: $ok" }
    check(ok.getLong("dnsMs") == 21L && ok.getLong("totalConnectMs") == 450L && ok.isNull("videoStartMs")) { "merged: $ok" }
    check(talk.snapshot!!.json().getJSONObject("connection").getJSONObject("timings").getString("entry") == "chat")
    check(android.util.Log.lines.any { it.startsWith("LiveTalk connectTiming ") && it.contains("entry=chat") && it.contains("ok=true") })
    // The first shared keyframe completes the same breakdown without starting a new attempt.
    liveEvent(spare, JSONObject().put("kind", "Connection").put("phase", "connected")
      .put("timings", engineTimings(true) { put("update", "video"); put("videoStartMs", 310) }))
    check(talk.snapshot!!.connection.timings!!.getLong("videoStartMs") == 310L && talk.snapshot!!.connection.timings!!.getLong("totalConnectMs") == 450L)
    talk.close()
    check(talk.snapshot!!.connection.timings!!.getString("entry") == "chat") { "kept after close for diagnosis" }
    println("PASS M4: prewarmed engine connection adopted once, promotion kept, closed sessions never reuse it")

    // A new conversation never reuses the previous connection; an unadopted spare closes with the session.
    talk.begin(null, entry = "chat")
    talk.connect(talk.snapshot!!.sessionId)
    check(AudioClient.latest !== spare && AudioClient.latest.connects == 1)
    val chatClient = AudioClient.latest
    talk.close()
    talk.begin(null); talk.prewarm()
    val unused = AudioClient.latest
    talk.close()
    check(unused.closed && unused !== chatClient)

    // B1 seen from the app: a failed connect keeps the engine stages and the failure.
    talk.begin(null, entry = "chat")
    talk.connect(talk.snapshot!!.sessionId)
    val failing = AudioClient.latest
    failing.listener.connected()
    openOk(failing, JSONObject().put("configCacheHit", false).put("configRefreshMs", 18))
    liveEvent(failing, JSONObject().put("kind", "Connection").put("phase", "failed")
      .put("timings", engineTimings(false) { put("failure", "NETWORK_FAILED"); put("tlsMs", JSONObject.NULL) }))
    engineEvent(failing, JSONObject().put("kind", "Closed").put("reason", "NETWORK_FAILED"))
    val failed = talk.snapshot!!.connection.timings!!
    check(!failed.getBoolean("ok") && failed.getString("failure") == "NETWORK_FAILED" && failed.getLong("dnsMs") == 21L && failed.isNull("tlsMs"))
    check(failed.getLong("configRefreshMs") == 18L && !failed.getBoolean("configCacheHit") && failed.getString("entry") == "chat")
    check(talk.snapshot!!.lifecycle == "closed" && talk.snapshot!!.error == "NETWORK_FAILED" && talk.snapshot!!.endReason == "connect_failed")
    talk.close()
    println("PASS B1: failed connect keeps engine stages, refresh cost and failure code in LiveTalkSnapshot")
  } finally { talk.close(); scope.cancel() }
}
