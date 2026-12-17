// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONArray
import org.json.JSONObject

private fun sendLive(client: AudioClient, value: JSONObject) {
  client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
    .put("kind", "Live").put("live", value)).toString())
}

private fun openCall(talk: LiveTalk, threadId: String? = "thread-call-1", provider: String = "moss-live") {
  talk.begin(threadId)
  talk.connect(talk.snapshot!!.sessionId)
  val client = AudioClient.latest
  client.listener.connected()
  val req = client.calls.last { it.method == "audio.session.open" }
  client.listener.event(JSONObject().put("type", "response").put("id", req.id).put("ok", true)
    .put("result", JSONObject().put("sessionId", "engine").put("profileId", provider)).toString())
  sendLive(client, JSONObject().put("kind", "Mic").put("muted", false))
}

/**
 * Host tests for Spec B 2.1 & 2.8:
 * - 10-minute idle auto-hangup default constant and reset on unmuted speech, AI speech, and running tasks
 * - Call record saved once on hangup with full transcript and duration, never on pre-connect failure
 * - LiveHistoryContext parses `liveCall` records (latest 8,000 chars) for subsequent calls
 */
fun main() = runBlocking {
  // Verify the single source of truth constant for 10-minute idle hangup.
  check(LiveTalk.IDLE_HANGUP_MS == 10 * 60 * 1000L) { "IDLE_HANGUP_MS=${LiveTalk.IDLE_HANGUP_MS}" }

  // 1. Idle auto-hangup fires after silence, writes call record once with endReason=idle_timeout.
  var fakeWall = 1_700_000_000_000L
  var screenshotsAllowed = true
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {}, idleTimeoutMs = 120L, wallClock = { fakeWall },
    assistScreenshotsEnabled = { screenshotsAllowed })
  try {
    openCall(talk, "t-idle", "grok-live")
    check(!talk.snapshot!!.capabilities.screenShare)
    sendLive(AudioClient.latest, JSONObject().put("kind", "Output").put("responseId", "r1").put("itemId", "a1")
      .put("text", "你好，有什么可以帮你？").put("final", true))
    sendLive(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u1")
      .put("text", "今天天气怎么样").put("final", true))
    fakeWall += 65_000L
    withTimeout(1_500L) { while (talk.snapshot!!.open) delay(15) }
    check(talk.snapshot!!.lifecycle == "closed" && talk.snapshot!!.endReason == "idle_timeout") { "${talk.snapshot}" }
    delivery.awaitSave()
    check(delivery.savedCalls.size == 1) { "expected 1 saved call, got ${delivery.savedCalls.size}" }
    val saved = delivery.savedCalls.single()
    check(saved.getString("threadId") == "t-idle")
    check(saved.getString("provider") == "grok-live")
    check(saved.getString("endReason") == "idle_timeout")
    check(saved.getInt("durationSec") == 65)
    val tr = saved.getJSONArray("transcript")
    check(tr.length() == 2) { "transcript=$tr" }
    check(tr.getJSONObject(0).getString("role") == "assistant" && tr.getJSONObject(0).getString("text") == "你好，有什么可以帮你？")
    check(tr.getJSONObject(1).getString("role") == "user" && tr.getJSONObject(1).getString("text") == "今天天气怎么样")
    // Calling close() again does NOT duplicate the call record.
    talk.close()
    check(delivery.savedCalls.size == 1)
    println("PASS Spec B 2.1/2.8: idle auto-hangup closes with idle_timeout and persists call record exactly once")

    // 2. Active playback or running delegated task holds off idle auto-hangup.
    delivery.savedCalls.clear()
    var taskState = JSONObject().put("taskId", "tk-1").put("turnId", "turn-1").put("state", "running")
      .put("terminal", false).put("needsUser", false).put("progress", "Working")
    delivery.onSubmit = { LiveReceipt("accepted", "tk-1") }
    delivery.onTask = { _, _, _ -> taskState }
    openCall(talk, "t-busy", "moss-live")
    check(talk.snapshot!!.capabilities.screenShare)
    sendLive(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u2").put("text", "帮我查路线").put("final", true))
    sendLive(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "c1").put("itemId", "u2")
      .put("action", "submit").put("text", "帮我查去机场的路线").put("args", "{}"))
    delay(260L)
    check(talk.snapshot!!.open && talk.snapshot!!.lifecycle == "active") { "hung up while delegated task was running!" }
    // User mutes during the call: connection and playback remain alive.
    talk.setMuted(true)
    sendLive(AudioClient.latest, JSONObject().put("kind", "Mic").put("muted", true))
    sendLive(AudioClient.latest, JSONObject().put("kind", "Playback").put("responseId", "r-muted").put("state", "speaking"))
    check(talk.snapshot!!.muted && talk.snapshot!!.playback == "speaking" && talk.snapshot!!.open)
    // Finish task and playback -> idle timer now hangs up cleanly.
    taskState = JSONObject().put("taskId", "tk-1").put("turnId", "turn-1").put("state", "completed")
      .put("terminal", true).put("needsUser", false).put("reply", "约30分钟")
    talk.close("user_hangup")
    delivery.awaitSave()
    check(delivery.savedCalls.size == 1 && delivery.savedCalls.single().getString("endReason") == "user_hangup")
    println("PASS Spec B 2.1: running task & muted AI playback stay alive; user hangup saves call record")

    // 3. Pre-connect failure does NOT save any call record.
    delivery.savedCalls.clear()
    talk.begin(null)
    talk.connect(talk.snapshot!!.sessionId)
    val failing = AudioClient.latest
    failing.listener.connected()
    val failReq = failing.calls.last { it.method == "audio.session.open" }
    failing.listener.event(JSONObject().put("type", "response").put("id", failReq.id).put("ok", false)
      .put("error", JSONObject().put("code", "MIC_PERMISSION_DENIED")).toString())
    check(talk.snapshot!!.lifecycle == "closed" && talk.snapshot!!.error == "MIC_PERMISSION_DENIED" &&
      talk.snapshot!!.endReason == "connect_failed")
    check(talk.snapshot!!.threadId == null)
    check(delivery.savedCalls.isEmpty()) { "pre-connect failure must not write a call record" }
    println("PASS Spec B 2.1: pre-connect failure closes cleanly without writing a call record")

    val attempts = mutableListOf<String>()
    delivery.onSaveCall = { record ->
      attempts.add(record.getString("callId"))
      if (attempts.size == 1) null else record
    }
    openCall(talk, null)
    sendLive(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u")
      .put("text", "hello").put("final", true))
    talk.close()
    delivery.awaitSave()
    talk.close()
    check(attempts == List(2) { talk.snapshot!!.sessionId })
    check(delivery.savedCalls.single().getString("threadId") == talk.snapshot!!.threadId)
    check(delivery.savedCalls.single().getJSONArray("transcript").getJSONObject(0).getString("text") == "hello")
    delivery.onSaveCall = { it }
    delivery.savedCalls.clear()

    // 4. LiveHistoryContext includes `liveCall` transcripts in history (same flat shape as LiveCallRepository.decorate).
    val sessionJson = JSONObject().put("thread", JSONObject().put("turns", JSONArray()
      .put(JSONObject().put("id", "live-call:c-1").put("items", JSONArray()
        .put(JSONObject()
          .put("type", "liveCall").put("id", "live-call:c-1")
          .put("callId", "c-1").put("title", "天气查询").put("durationSec", 42)
          .put("transcript", JSONArray()
            .put(JSONObject().put("role", "assistant").put("text", "你好"))
            .put(JSONObject().put("role", "user").put("text", "北京明天冷吗"))
            .put(JSONObject().put("role", "assistant").put("text", "最高18度，微风"))))))))
    val turns = LiveHistoryContext.recent(sessionJson)
    check(turns.size == 4) { "turns=$turns" }
    check(turns[0].first == "model" && turns[0].second.contains("天气查询"))
    check(turns[1].first == "model" && turns[1].second == "你好")
    check(turns[2].first == "user" && turns[2].second == "北京明天冷吗")
    check(turns[3].first == "model" && turns[3].second == "最高18度，微风")
    println("PASS Spec B 2.8: LiveHistoryContext loads prior liveCall transcripts into subsequent Live calls")

    // 5. Spec B 2.2: assist_screenshot_enabled=0 blocks screen sharing before sending audio.live.video.
    openCall(talk, "t-video-guard", "moss-live")
    check(talk.snapshot!!.capabilities.screenShare)
    screenshotsAllowed = false
    val videoCallsBefore = AudioClient.latest.calls.count { it.method == "audio.live.video" }
    val rejected = runCatching { talk.setVideo("screen") }.exceptionOrNull() as? AssistantException
    check(rejected?.code == "SCREENSHOTS_OFF") { "expected SCREENSHOTS_OFF, got $rejected" }
    check(talk.snapshot!!.video.source == "none" && !talk.snapshot!!.video.active) { "video=${talk.snapshot!!.video}" }
    check(AudioClient.latest.calls.count { it.method == "audio.live.video" } == videoCallsBefore) { "audio.live.video must not be sent when disabled" }
    screenshotsAllowed = true
    talk.setVideo("screen")
    check(talk.snapshot!!.video.source == "screen") { "expected video.source=screen once enabled, got ${talk.snapshot!!.video}" }
    talk.close("user_hangup")
    delivery.awaitSave()
    println("PASS Spec B 2.2: assist_screenshot_enabled=0 rejects screen share with SCREENSHOTS_OFF")

    // 6. Spec B 2.8: unfinalized (final=false) transcript entries must not be persisted on hangup.
    delivery.savedCalls.clear()
    openCall(talk, "t-partial", "fal-grok")
    sendLive(AudioClient.latest, JSONObject().put("kind", "Output").put("responseId", "r-final").put("itemId", "a-final")
      .put("text", "Hello there!").put("final", true))
    sendLive(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u-draft")
      .put("text", "partial user speech").put("final", false))
    sendLive(AudioClient.latest, JSONObject().put("kind", "Output").put("responseId", "r-draft").put("itemId", "a-draft")
      .put("text", "partial assistant reply").put("final", false))
    talk.close("user_hangup")
    delivery.awaitSave()
    check(delivery.savedCalls.size == 1) { "expected 1 saved call, got ${delivery.savedCalls.size}" }
    val partialSaved = delivery.savedCalls.single().getJSONArray("transcript")
    check(partialSaved.length() == 1 && partialSaved.getJSONObject(0).getString("text") == "Hello there!") {
      "unfinalized entries leaked into saved call: $partialSaved"
    }
    // Control group: once finalized (final=true), all 3 entries are persisted.
    delivery.savedCalls.clear()
    openCall(talk, "t-final-all", "fal-grok")
    sendLive(AudioClient.latest, JSONObject().put("kind", "Output").put("responseId", "r-1").put("itemId", "a-1")
      .put("text", "Hello there!").put("final", true))
    sendLive(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u-1")
      .put("text", "final user speech").put("final", true))
    sendLive(AudioClient.latest, JSONObject().put("kind", "Output").put("responseId", "r-2").put("itemId", "a-2")
      .put("text", "final assistant reply").put("final", true))
    talk.close("user_hangup")
    delivery.awaitSave()
    val allSaved = delivery.savedCalls.single().getJSONArray("transcript")
    check(allSaved.length() == 3) { "expected 3 finalized entries, got $allSaved" }
    println("PASS Spec B 2.8: only finalized transcript entries are persisted on hangup")
  } finally {
    talk.close()
    scope.cancel()
  }
}
