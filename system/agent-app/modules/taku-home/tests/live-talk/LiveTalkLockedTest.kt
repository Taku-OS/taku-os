package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.agentos.agent.home.ScreenState
import org.json.JSONObject

fun main() {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {})
  try {
    ScreenState.isUsable = true
    talk.begin(null)
    talk.bindHandoff("fresh-thread")
    talk.connect(talk.snapshot!!.sessionId)
    val first = AudioClient.latest
    first.listener.connected()
    val request = first.calls.single { it.method == "audio.session.open" }
    check(request.params.getJSONArray("history").length() == 0)
    check(!request.params.has("video")) // Selected provider applies the existing unlocked screen default.
    talk.connect(talk.snapshot!!.sessionId)
    check(AudioClient.latest === first) // No second connection while pending.
    talk.close()
    check(talk.snapshot!!.lifecycle == "closed")
    first.listener.connected()
    check(first.calls.count { it.method == "audio.session.open" } == 1)
    check(talk.snapshot!!.lifecycle == "closed")
    println("PASS connect/stop: fresh conversation, no history, duplicate connect and late callback cannot reopen")

    ScreenState.isUsable = false
    talk.begin(null)
    talk.connect(talk.snapshot!!.sessionId)
    val locked = AudioClient.latest
    locked.listener.connected()
    val lockedRequest = locked.calls.single { it.method == "audio.session.open" }
    check(lockedRequest.params.getString("video") == "none")
    check(lockedRequest.params.getJSONArray("history").length() == 0)
    check(talk.snapshot!!.lockScreenMode)
    locked.listener.event(JSONObject().put("type", "response").put("id", lockedRequest.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "gemini-live")).toString())
    locked.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
      .put("kind", "Live").put("live", JSONObject().put("kind", "Mic").put("muted", false))).toString())
    check(talk.snapshot!!.lifecycle == "active")
    // Spec B 2.1: all providers reconnect inside the Audio Engine while locked (no foreground re-promotion needed).
    locked.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
      .put("kind", "Live").put("live", JSONObject().put("kind", "Connection").put("phase", "reconnecting"))).toString())
    check(talk.snapshot!!.lifecycle == "active" && talk.snapshot!!.connection.phase == "reconnecting" && talk.snapshot!!.lockScreenMode)
    locked.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
      .put("kind", "Live").put("live", JSONObject().put("kind", "Mic").put("muted", false))).toString())
    locked.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
      .put("kind", "Live").put("live", JSONObject().put("kind", "Connection").put("phase", "connected"))).toString())
    check(talk.snapshot!!.lifecycle == "active" && talk.snapshot!!.lockScreenMode)
    println("PASS locked engine reconnect: stays active audio-only while locked")
    ScreenState.isUsable = true
    talk.refreshLock()
    check(!talk.snapshot!!.lockScreenMode)
    talk.close()
    check(talk.snapshot!!.lifecycle == "closed")
    println("PASS locked fresh Live: no history/video, D3 state follows unlock")

    AudioClient.promotionAllowed = false
    talk.begin(null)
    talk.connect(talk.snapshot!!.sessionId)
    check(talk.snapshot!!.lifecycle == "closed" && talk.snapshot!!.error == "FOREGROUND_REQUIRED" && talk.snapshot!!.endReason == "connect_failed")
    check(AudioClient.latest.connects == 0)
    check(AudioClient.latest.calls.none { it.method == "audio.session.open" })
    println("PASS denied foreground promotion fails cleanly before an audio session is opened")
  } finally { talk.close(); scope.cancel(); AudioClient.promotionAllowed = true; ScreenState.isUsable = true }
}
