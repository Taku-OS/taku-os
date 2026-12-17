// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant
import android.content.Context
import android.os.SystemClock
import org.agentos.audio.AudioClient
import kotlinx.coroutines.*
import org.json.JSONObject

private fun live(client: AudioClient, value: JSONObject) {
  client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
    .put("kind", "Live").put("live", value)).toString())
}
private fun closed(client: AudioClient, reason: String) {
  client.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
    .put("sessionId", "engine").put("kind", "Closed").put("reason", reason)).toString())
}
private fun respond(client: AudioClient, id: String, ok: Boolean, code: String? = null, result: JSONObject = JSONObject()) {
  client.listener.event(JSONObject().put("type", "response").put("id", id).put("ok", ok).apply {
    if (ok) put("result", result) else put("error", JSONObject().put("code", code))
  }.toString())
}
/** Opens the engine session as Taku Audio would and returns the open request. */
private fun open(talk: LiveTalk, provider: String = "moss-live"): AudioClient.Call {
  talk.connect(talk.snapshot!!.sessionId)
  val client = AudioClient.latest
  client.listener.connected()
  val request = client.calls.last { it.method == "audio.session.open" }
  respond(client, request.id, true, result = JSONObject().put("sessionId", "engine").put("profileId", provider))
  live(client, JSONObject().put("kind", "Mic").put("muted", false))
  return request
}

/**
 * Host regression for LiveTalk's reconnect budget, video intent across reconnects and live-text
 * replies (CON-373 review R1). Audio Engine IPC and Android are fakes.
 */
fun main() {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {})

  // CON-477: MOSS-Live reconnects inside the Audio Engine. Live Talk shows its `reconnecting` phase
  // while staying active, and an engine close (its retries used up) is final: no second retry layer.
  talk.begin(null)
  open(talk)
  live(AudioClient.latest, JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
  check(talk.snapshot!!.lifecycle == "active" && talk.snapshot!!.connection.phase == "reconnecting" && talk.snapshot!!.connection.attempt == 0)
  live(AudioClient.latest, JSONObject().put("kind", "Connection").put("phase", "connected").put("rttMs", 80))
  check(talk.snapshot!!.connection.phase == "connected")
  val mossClient = AudioClient.latest
  closed(mossClient, "NETWORK_FAILED")
  check(talk.snapshot!!.lifecycle == "disconnected" && talk.snapshot!!.error == "NETWORK_FAILED" && talk.snapshot!!.connection.phase == "disconnected")
  runBlocking { delay(1_700) }
  check(AudioClient.latest === mossClient) { "Live Talk must not reopen a MOSS-Live session the engine closed" }
  println("PASS CON-477: MOSS-Live engine reconnecting is shown as-is; an engine close is not retried again")

  // M2: providers without engine-side reconnect: quick handshake-then-drop cycles share one budget
  // and end in an actionable terminal state.
  talk.begin(null)
  open(talk, "gemini-live")
  val attempts = mutableListOf<Int>()
  while (true) {
    closed(AudioClient.latest, "NETWORK_FAILED")
    if (talk.snapshot!!.lifecycle != "connecting") break
    attempts.add(talk.snapshot!!.connection.attempt)
    check(talk.snapshot!!.connection.phase == "reconnecting")
    open(talk, "gemini-live")
    check(talk.snapshot!!.connection.phase == "connected")
  }
  check(attempts == listOf(1, 2, 3)) { "attempts $attempts" }
  check(talk.snapshot!!.lifecycle == "disconnected" && talk.snapshot!!.error == "NETWORK_FAILED")
  println("PASS M2: handshake-then-drop cycles => attempts=$attempts, then disconnected/NETWORK_FAILED")
  // A user's reconnect restores the budget; a connection stable for 60 s restores it too.
  talk.begin(null)
  open(talk, "gemini-live")
  closed(AudioClient.latest, "NETWORK_FAILED"); check(talk.snapshot!!.connection.attempt == 1)
  open(talk, "gemini-live")
  closed(AudioClient.latest, "NETWORK_FAILED"); check(talk.snapshot!!.connection.attempt == 2)
  open(talk, "gemini-live")
  SystemClock.now += 61_000L
  closed(AudioClient.latest, "NETWORK_FAILED"); check(talk.snapshot!!.connection.attempt == 1) { "stable reset ${talk.snapshot!!.connection}" }
  open(talk, "gemini-live")
  closed(AudioClient.latest, "PROVIDER_BILLING"); check(talk.snapshot!!.lifecycle == "failed" && talk.snapshot!!.connection.attempt == 1)
  println("PASS M2: manual reconnect and a 60 s stable connection restore the budget; billing never retries")

  // M3: sharing starts off; only the user's screen choice is resumed by a replacement engine session.
  talk.begin(null)
  val first = open(talk)
  check(!first.params.has("video")) { "a new conversation requested video: ${first.params}" }
  talk.setVideo("none")
  closed(AudioClient.latest, "NETWORK_FAILED")
  talk.begin(null) // MOSS-Live: the user reconnects after the engine gave up
  val again = open(talk)
  check(!again.params.has("video")) { again.params.toString() }
  fun intent(): Any? = talk.javaClass.getDeclaredField("session").apply { isAccessible = true }.get(talk)!!
    .let { session -> session.javaClass.getDeclaredField("videoIntent").apply { isAccessible = true }.get(session) }
  talk.setVideo("screen")
  check(intent() == "screen")
  // Refused (assistant screenshots off): nothing later in this call opens with it.
  respond(AudioClient.latest, AudioClient.latest.calls.last { it.method == "audio.live.video" }.id, false, "SCREENSHOTS_OFF")
  check(intent() == null && talk.snapshot!!.video.reason == "SCREENSHOTS_OFF") { "a refused share is still wanted" }
  // Ended by the engine (turned off, muted or failed): the same.
  talk.setVideo("screen")
  live(AudioClient.latest, JSONObject().put("kind", "Video").put("source", "none").put("active", false).put("reason", "SCREENSHOTS_OFF").put("phase", "error"))
  check(intent() == null) { "a share the engine ended is still wanted" }
  // A reconnect or a mask keeps it.
  talk.setVideo("screen")
  live(AudioClient.latest, JSONObject().put("kind", "Video").put("source", "screen").put("active", false).put("masked", true).put("reason", "RECONNECTING").put("phase", "masked"))
  check(intent() == "screen")
  // The call ends; the user's Reconnect is a new call, which starts without sharing.
  closed(AudioClient.latest, "PROVIDER_DISCONNECTED")
  talk.begin(null)
  check(!open(talk).params.has("video")) { "a reconnect after the call ended came back sharing" }
  talk.close()
  talk.begin(null)
  check(!open(talk).params.has("video")) { "a new Live Talk inherited the last one's sharing" }
  println("PASS M3 / CR#2: sharing starts off; a refused or ended share, and a new call after a failed one, never reopen with it")

  // m1: 12,000-character bound, the engine's actual reply, and LIVE_CONNECTING while reconnecting.
  suspend fun attempt(text: String): String = try { talk.sendText(text); "ok" } catch (e: AssistantException) { e.code }
  fun sendAndReply(text: String, ok: Boolean, code: String? = null): String {
    var outcome = "pending"
    val before = AudioClient.latest.calls.size
    scope.launch { outcome = attempt(text) }
    if (outcome != "pending") return outcome
    val request = AudioClient.latest.calls.drop(before).single { it.method == "audio.live.text" }
    respond(AudioClient.latest, request.id, ok, code)
    return outcome
  }
  check(sendAndReply("x".repeat(12_001), true) == "INVALID_ARGUMENT")
  check(sendAndReply("x".repeat(16_000), true) == "INVALID_ARGUMENT")
  check(sendAndReply("x".repeat(12_000), true) == "ok")
  check(sendAndReply("hello", false, "INVALID_PARAMS") == "INVALID_PARAMS")
  check(sendAndReply("hello", false, "LIVE_CONNECTING") == "LIVE_CONNECTING")
  var pending = "pending"
  scope.launch { pending = attempt("bye") }
  talk.close()
  check(pending == "SESSION_CHANGED") { pending }
  println("PASS m1: 12,000 accepted / 12,001 and 16,000 refused; engine INVALID_PARAMS and LIVE_CONNECTING reach the caller; close fails pending text")

  // Real-world delegation, live progress perception, vibrate-mode reporting, steer/confirm version sync, and empty-reply fallback.
  val del = LiveTalkDelivery()
  val dScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val liveTalk = LiveTalk(Context(), dScope, del, {}, {})
  try {
    // 1. Live AI owns delegated text (not overwritten by raw ASR) + live progress reaches context & status + vibrate mode announces completion.
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
    android.app.NotificationManager.currentFilter = android.app.NotificationManager.INTERRUPTION_FILTER_ALL
    org.agentos.agent.home.ScreenState.isUsable = true
    var taskStatus = JSONObject().put("taskId", "t-1").put("turnId", "turn-1").put("state", "running")
      .put("terminal", false).put("needsUser", false).put("progress", "Opening 小红书")
    del.onSubmit = { LiveReceipt("accepted", "t-1") }
    del.onTask = { _, _, _ -> taskStatus }

    liveTalk.begin(null)
    open(liveTalk)
    live(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u1").put("text", "嗯那个帮我打开一下").put("final", true))
    live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "c-sub").put("itemId", "u1").put(LiveTalk.USER_INPUT_ID, "u1").put("action", "submit")
      .put("text", "打开小红书应用并进入首页").put("args", "{}"))
    check(del.submitted.last().text == "打开小红书应用并进入首页") { "expected synthesized text, got ${del.submitted.last().text}" }

    // Wait one observe tick so live progress is observed and sent as silent context.
    runBlocking { delay(1000) }
    check(liveTalk.snapshot!!.task?.progress == "Opening 小红书") { "snapshot progress=${liveTalk.snapshot!!.task?.progress}" }
    val ctx1 = AudioClient.latest.calls.filter { it.method == "audio.live.context" }
    check(ctx1.any { it.params.getString("text").contains("Opening 小红书") }) { "progress context missing: $ctx1" }

    // Asking status refreshes live/task-read on demand and reports the live step progress directly from the tool.
    taskStatus = JSONObject().put("taskId", "t-1").put("turnId", "turn-1").put("state", "running")
      .put("terminal", false).put("needsUser", false).put("progress", "Tapping on the screen — searching coffee")
    live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "c-st").put("itemId", "u1").put(LiveTalk.USER_INPUT_ID, "u1").put("action", "status").put("text", "").put("args", "{}"))
    val stReply = AudioClient.latest.calls.last { it.method == "audio.live.tool" && it.params.getString("callId") == "c-st" }
    val stMsg = JSONObject(stReply.params.getString("result")).getString("message")
    check(stMsg.contains("Tapping on the screen — searching coffee")) { "status missing fresh progress: $stMsg" }
    // Unknown explicit taskId returns notSent.
    live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "c-st-bad").put("itemId", "u1").put(LiveTalk.USER_INPUT_ID, "u1").put("action", "status").put("text", "").put("args", """{"taskId":"unknown-id"}"""))
    val badStReply = AudioClient.latest.calls.last { it.method == "audio.live.tool" && it.params.getString("callId") == "c-st-bad" }
    check(JSONObject(badStReply.params.getString("result")).getString("state") == "notSent") { "unknown taskId should return notSent: $badStReply" }

    // Mid-task steer uses Live AI's structured text AND keeps task version active for later completion announcement.
    live(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u2").put("text", "顺便搜一下咖啡").put("final", true))
    live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "c-steer").put("itemId", "u2").put(LiveTalk.USER_INPUT_ID, "u2").put("action", "steer")
      .put("text", "在小红书里搜索附近高评价精品咖啡店").put("args", "{}"))
    check(del.steered.last().third == "在小红书里搜索附近高评价精品咖啡店") { "steer text=${del.steered.last()}" }

    // The phone is in VIBRATE mode; a blank reply must STILL announce the fallback completion.
    taskStatus = JSONObject().put("taskId", "t-1").put("turnId", "turn-1").put("state", "completed")
      .put("terminal", true).put("needsUser", false).put("reply", "")
    runBlocking { delay(1050) }
    val resultCall = AudioClient.latest.calls.lastOrNull { it.method == "audio.live.result" }
    check(resultCall != null && resultCall.params.getString("text").contains("completed", ignoreCase = true)) {
      "vibrate+steer+empty-reply failed to announce: $resultCall"
    }
    live(AudioClient.latest, JSONObject().put("kind", "TaskResult").put("offerId", resultCall.params.getString("offerId")).put("sent", true))
    println("PASS LiveTalk delegation/progress/report: synthesized submit+steer text, live progress context+status, steer version sync, vibrate-mode empty-reply announcement")

    // 2. Locked (even in Do Not Disturb) the call goes on: only a notice without the result is spoken until unlocked.
    liveTalk.close()
    del.submitted.clear()
    del.onSubmit = { LiveReceipt("accepted", "t-2") }
    taskStatus = JSONObject().put("taskId", "t-2").put("turnId", "turn-2").put("state", "completed")
      .put("terminal", true).put("needsUser", false).put("reply", "已打开小红书")
    liveTalk.begin(null)
    open(liveTalk)
    live(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u3").put("text", "打开小红书").put("final", true))
    // Blank tool text falls back to confirmed spoken transcript.
    live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "c-sub2").put("itemId", "u3").put(LiveTalk.USER_INPUT_ID, "u3").put("action", "submit")
      .put("text", "").put("args", "{}"))
    check(del.submitted.last().text == "打开小红书") { "blank tool text fallback failed: ${del.submitted.last().text}" }
    org.agentos.agent.home.ScreenState.isUsable = false
    android.app.NotificationManager.currentFilter = android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY
    runBlocking { delay(1050) }
    val notice = AudioClient.latest.calls.lastOrNull { it.method == "audio.live.result" }
    check(notice != null && !notice.params.getString("text").contains("已打开小红书")) { "locked: a notice without the result: $notice" }
    live(AudioClient.latest, JSONObject().put("kind", "TaskResult").put("offerId", notice.params.getString("offerId")).put("sent", true))
    // Unlocking announces the held result.
    org.agentos.agent.home.ScreenState.isUsable = true
    liveTalk.refreshLock()
    val afterUnlock = AudioClient.latest.calls.lastOrNull { it.method == "audio.live.result" }
    check(afterUnlock != null && afterUnlock.params.getString("text") == "已打开小红书") { "unlock did not announce held result: $afterUnlock" }
    println("PASS LiveTalk locked gate: locked+DND speaks only a notice; unlock announces held result; blank tool text falls back to ASR")

    // 3. Direct status query returns full terminal result (>200 chars) and prevents duplicate commentary announcement.
    liveTalk.close()
    del.submitted.clear()
    val longReply = "Summary: " + "详情数据".repeat(120) + " END_MARKER"
    del.onSubmit = { LiveReceipt("accepted", "t-3") }
    taskStatus = JSONObject().put("taskId", "t-3").put("turnId", "turn-3").put("state", "running")
      .put("terminal", false).put("needsUser", false).put("progress", "Fetching weather")
    liveTalk.begin(null)
    open(liveTalk)
    live(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u4").put("text", "查一下详情").put("final", true))
    live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "c-sub3").put("itemId", "u4").put(LiveTalk.USER_INPUT_ID, "u4").put("action", "submit")
      .put("text", "查询天气详情").put("args", "{}"))
    taskStatus = JSONObject().put("taskId", "t-3").put("turnId", "turn-3").put("state", "completed")
      .put("terminal", true).put("needsUser", false).put("reply", longReply)
    live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "c-st3").put("itemId", "u4").put(LiveTalk.USER_INPUT_ID, "u4").put("action", "status")
      .put("text", "").put("args", "{}"))
    val st3 = AudioClient.latest.calls.last { it.method == "audio.live.tool" && it.params.getString("callId") == "c-st3" }
    val st3Msg = JSONObject(st3.params.getString("result")).getString("message")
    check(st3Msg.contains("END_MARKER")) { "status truncated full result: len=${st3Msg.length}" }
    runBlocking { delay(1050) }
    check(AudioClient.latest.calls.none { it.method == "audio.live.result" }) { "status-delivered terminal result should not trigger duplicate announcement" }
    println("PASS LiveTalk status tool: live refresh returns full result (>200 chars) and deduplicates commentary")
  } finally {
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_NORMAL
    android.app.NotificationManager.currentFilter = android.app.NotificationManager.INTERRUPTION_FILTER_ALL
    org.agentos.agent.home.ScreenState.isUsable = true
    liveTalk.close()
    dScope.cancel()
  }

  scope.cancel()
  println("PASS LiveTalkTest: retry budget, video intent on reconnect, live-text replies, delegation, live progress, completion announcements")
}
