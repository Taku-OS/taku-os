// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun LiveTalk.session() = field("session")!!
private suspend fun LiveTalk.step(name: String) = suspendCoroutine<Any?> { continuation ->
  try {
    val method = javaClass.declaredMethods.single { it.name == name && it.parameterCount == 2 }
    val result = method.apply { isAccessible = true }.invoke(this, session(), continuation)
    if (result !== COROUTINE_SUSPENDED) continuation.resume(result)
  } catch (failure: java.lang.reflect.InvocationTargetException) { continuation.resumeWithException(failure.targetException) }
}
private fun event(value: JSONObject) {
  AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
    .put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())
}
private fun respond(id: String, ok: Boolean, code: String = "SESSION_CHANGED") {
  AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", id).put("ok", ok)
    .apply { if (!ok) put("error", JSONObject().put("code", code)) }.toString())
}
private fun input(id: String, text: String) = event(JSONObject().put("kind", "Input").put("itemId", id).put("text", text).put("final", true))
private fun tool(id: String, item: String, action: String, text: String, args: JSONObject = JSONObject()) =
  event(JSONObject().put("kind", "Tool").put("callId", id).put("itemId", item).put("action", action).put("text", text).put("args", args.toString()))
private fun status(id: String, state: String = "running") =
  JSONObject().put("taskId", id).put("turnId", "turn-$id").put("state", state)
    .put("terminal", state == "completed").put("needsUser", state == "needs_user").put("progress", "Searching coffee shops")
    .put("reply", if (state == "completed") "Found three quiet coffee shops: Alder, Birch and Cedar. All open until 9 pm." else "")
private fun results() = AudioClient.latest.calls.filter { it.method == "audio.live.result" }
private fun replies(call: String) = AudioClient.latest.calls.filter { it.method == "audio.live.tool" && it.params.getString("callId") == call }

private class AsyncFixture(provider: String = "moss-live") {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val states = mutableMapOf<String, JSONObject>()
  val talk = LiveTalk(Context(), scope, delivery, {}, {})
  init {
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
    org.agentos.agent.home.ScreenState.isUsable = true
    delivery.onSubmit = { val id = "t-${delivery.submitted.size}"; states[id] = status(id); LiveReceipt("accepted", id) }
    delivery.onTask = { _, _, id -> states.getValue(id) }
    talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val call = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", provider)).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
  }
  /** Pause and resume the microphone as the Audio Engine confirms it: the provider connection closes and a new one opens. */
  fun pauseResume() {
    for (muted in listOf(true, false)) {
      talk.setMuted(muted)
      respond(AudioClient.latest.calls.last { it.method == "audio.live.mute" }.id, ok = true)
      event(JSONObject().put("kind", "Mic").put("muted", muted))
    }
  }
  /** A `taku_agent_submit` call as the MOSS-Live driver forwards it: action submit, args.async=true. */
  fun asyncSubmit(item: String) {
    input(item, "帮我找附近安静的咖啡店")
    tool("async-$item", item, "submit", "Find three nearby quiet coffee shops", JSONObject().put("async", true))
  }
  /** An ordinary (receipted) submit. */
  fun submit(item: String) {
    input(item, "Find coffee shops")
    tool("submit-$item", item, "submit", "Find three nearby quiet coffee shops")
  }
  /** A call for MOSS-Live async task [task] at [revision], as the driver forwards it. */
  fun revision(call: String, item: String, text: String, task: String, revision: Int) {
    input(item, text)
    tool(call, item, "submit", text, JSONObject().put("async", true).put("asyncTask", task).put("revision", revision))
  }
  fun close() { talk.close(); scope.cancel() }
}

/**
 * Host regression for CON-518: a MOSS-Live `taku_agent_submit` (async_effect) call is answered with
 * its task's outcome instead of an immediate receipt, so the provider speaks the whole result; every
 * case where that call can no longer carry it falls back to the ordinary task announcement.
 */
fun main() = runBlocking {
  // Accepted: no receipt now; the outcome answers the call; once confirmed it is never announced again.
  val done = AsyncFixture()
  try {
    done.asyncSubmit("a")
    check(done.delivery.submitted.size == 1) { "async submit not dispatched" }
    check(replies("async-a").isEmpty()) { "an accepted async call got an immediate receipt" }
    done.states["t-1"] = status("t-1", "completed")
    done.talk.step("observe")
    val reply = replies("async-a").single()
    val result = JSONObject(reply.params.getString("result"))
    check(result.getString("state") == "completed" && result.getString("message").contains("Alder, Birch and Cedar")) { "outcome: $result" }
    check(results().isEmpty()) { "outcome was also announced as commentary" }
    respond(reply.id, ok = true)
    event(JSONObject().put("kind", "ToolDelivered").put("callId", "async-a"))
    done.talk.step("observe")
    check(results().isEmpty() && replies("async-a").size == 1) { "a delivered outcome was reported again" }
    println("PASS CON-518: accepted async submit gets no receipt; its full outcome answers the call once and counts as reported on ToolDelivered")
  } finally { done.close() }

  // Dispatch fails (not delivered to the Agent): the call is answered at once so the model can say so.
  val refused = AsyncFixture()
  try {
    refused.delivery.onSubmit = { LiveReceipt("notSent", code = "RUNTIME_UNAVAILABLE") }
    refused.asyncSubmit("a")
    check(JSONObject(replies("async-a").single().params.getString("result")).getString("state") == "notSent")
    println("PASS CON-518: an async submit the Agent did not receive is answered at once")
  } finally { refused.close() }

  // Locked when asked: the Keyguard Action Gate answers the call with UNLOCK_REQUIRED, nothing is dispatched.
  val lockedAsk = AsyncFixture()
  try {
    org.agentos.agent.home.ScreenState.isUsable = false
    lockedAsk.asyncSubmit("a")
    check(lockedAsk.delivery.submitted.isEmpty())
    check(replies("async-a").single().params.getString("result").contains("UNLOCK_REQUIRED"))
    println("PASS CON-518: a locked async submit is refused with UNLOCK_REQUIRED")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; lockedAsk.close() }

  // Locked when it finishes: the call carries only the lock-screen notice; details follow after unlock.
  val lockedDone = AsyncFixture()
  try {
    lockedDone.asyncSubmit("a")
    org.agentos.agent.home.ScreenState.isUsable = false
    lockedDone.states["t-1"] = status("t-1", "completed")
    lockedDone.talk.step("observe")
    val reply = replies("async-a").single()
    val message = JSONObject(reply.params.getString("result")).getString("message")
    check(message == LiveTalk.LOCKED_NOTICE && !message.contains("Alder")) { "locked outcome leaked: $message" }
    respond(reply.id, ok = true)
    event(JSONObject().put("kind", "ToolDelivered").put("callId", "async-a"))
    lockedDone.talk.step("observe")
    check(results().isEmpty()) { "locked notice repeated" }
    org.agentos.agent.home.ScreenState.isUsable = true
    lockedDone.talk.step("observe")
    check(results().single().params.getString("text").contains("Alder")) { "details not reported after unlock" }
    println("PASS CON-518: locked at completion the call carries only the notice; the details follow after unlock")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; lockedDone.close() }

  // The engine refuses the answer (call gone): the outcome is announced the ordinary way instead.
  val dropped = AsyncFixture()
  try {
    dropped.asyncSubmit("a")
    dropped.states["t-1"] = status("t-1", "completed")
    dropped.talk.step("observe")
    respond(replies("async-a").single().id, ok = false)
    check(results().single().params.getString("text").contains("Alder")) { "refused async answer was not announced" }
    println("PASS CON-518: a refused async answer falls back to the task announcement")
  } finally { dropped.close() }

  // The provider cancelled the call (cancelled / superseded / its 120 s ran out): the task keeps running and is announced.
  val cancelled = AsyncFixture()
  try {
    cancelled.asyncSubmit("a")
    event(JSONObject().put("kind", "ToolCancelled").put("callId", "async-a").put("reason", "timed out"))
    cancelled.states["t-1"] = status("t-1", "completed")
    cancelled.talk.step("observe")
    check(replies("async-a").isEmpty() && results().single().params.getString("text").contains("Alder"))
    println("PASS CON-518: after ToolCancelled the task still runs and its outcome is announced")
  } finally { cancelled.close() }

  // Older than the provider's wait (minus margin), or across an engine reconnect: announced, not sent to the dead call.
  val late = AsyncFixture()
  try {
    late.asyncSubmit("a")
    android.os.SystemClock.now += 111_000
    late.states["t-1"] = status("t-1", "completed")
    late.talk.step("observe")
    check(replies("async-a").isEmpty() && results().size == 1) { "an expired call was answered" }
    println("PASS CON-518: a call older than 110 s is not answered; the outcome is announced")
  } finally { late.close() }
  val reconnected = AsyncFixture()
  try {
    reconnected.asyncSubmit("a")
    event(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    reconnected.states["t-1"] = status("t-1", "completed")
    reconnected.talk.step("observe")
    check(replies("async-a").isEmpty() && results().size == 1) { "a call of the old connection was answered" }
    println("PASS CON-518: after an engine reconnect the old call is not answered; the outcome is announced")
  } finally { reconnected.close() }

  // CON518-M2: the model revises its async task (same task_id, revision 2, new call): the running task is
  // steered, not dispatched again, and its outcome answers the newest call only.
  val revised = AsyncFixture()
  try {
    revised.revision("call-a", "a", "Book a table for 7 pm", "tt-1", 1)
    revised.talk.step("observe")
    event(JSONObject().put("kind", "ToolCancelled").put("callId", "call-a").put("reason", "superseded by a new revision"))
    revised.revision("call-b", "b", "Book a table for 8 pm", "tt-1", 2)
    check(revised.delivery.submitted.size == 1) { "a revision was dispatched as a new task: ${revised.delivery.submitted.map { it.text }}" }
    check(revised.delivery.steered.single().third == "Book a table for 8 pm") { "revision not steered: ${revised.delivery.steered}" }
    check(revised.delivery.sameTurnSteers == listOf(true)) { "a revision steer must stay in its turn" }
    check(replies("call-b").isEmpty()) { "an accepted revision got an immediate receipt" }
    // A replay of the older revision (new call id) is refused, never run again.
    revised.revision("call-a2", "c", "Book a table for 7 pm", "tt-1", 1)
    check(revised.delivery.submitted.size == 1 && JSONObject(replies("call-a2").single().params.getString("result")).getString("state") == "notSent")
    // The model answers the refused replay; the conversation is quiet again.
    event(JSONObject().put("kind", "ResponseDone").put("responseId", "r-c").put("itemId", "c"))
    revised.states["t-1"] = status("t-1", "completed")
    revised.talk.step("observe")
    check(replies("call-a").isEmpty() && replies("call-b").size == 1 && results().isEmpty()) { "outcome did not answer only the newest call: a=${replies("call-a").size} b=${replies("call-b").size} results=${results().size}" }
    println("PASS CON518-M2: revision 2 steers the running task (no second submit), an old revision is refused, the outcome answers the newest call")
  } finally { revised.close() }
  // CON518-R2-M2 / R3: the old turn ends between task-read and steer. A revision steers with sameTurn, so
  // the gateway refuses it (notSent, TURN_CHANGED) instead of publishing a task this request cannot own:
  // nothing new is dispatched, call B is told the change was not applied, and the old outcome is
  // announced as an ordinary update, never as call B's result.
  val moved = AsyncFixture()
  try {
    moved.revision("call-a", "a", "Find restaurants near the station", "tt-1", 1)
    moved.talk.step("observe")
    event(JSONObject().put("kind", "ToolCancelled").put("callId", "call-a").put("reason", "superseded by a new revision"))
    moved.delivery.onSteer = { _, _, _ ->
      moved.states["t-1"] = status("t-1", "completed")
      JSONObject().put("state", "notSent").put("code", "TURN_CHANGED")
    }
    moved.revision("call-b", "b", "Find restaurants near the park instead", "tt-1", 2)
    check(moved.delivery.sameTurnSteers == listOf(true)) { "the revision steer may fall back to a new task: ${moved.delivery.sameTurnSteers}" }
    check(moved.delivery.submitted.size == 1) { "a revision whose turn ended was dispatched" }
    val refusal = JSONObject(replies("call-b").single().params.getString("result"))
    check(refusal.getString("state") == "unchanged" && refusal.getString("code") == "TURN_CHANGED") { "call B: $refusal" }
    event(JSONObject().put("kind", "ResponseDone").put("responseId", "r-b").put("itemId", "b"))
    moved.talk.step("observe")
    check(replies("call-b").size == 1 && results().single().params.getString("text").contains("Alder")) { "the old outcome was lost or went to call B" }
    println("PASS CON518-R3: a revision whose turn ended is refused before any new task is published; the old outcome is announced normally")
  } finally { moved.close() }

  // A revision of a task that already finished is refused, not started as a new task; a different task_id still runs in parallel.
  val finished = AsyncFixture()
  try {
    finished.revision("call-a", "a", "Book a table for 7 pm", "tt-1", 1)
    finished.states["t-1"] = status("t-1", "completed")
    finished.talk.step("observe")
    finished.revision("call-b", "b", "Book a table for 8 pm", "tt-1", 2)
    check(finished.delivery.submitted.size == 1 && JSONObject(replies("call-b").single().params.getString("result")).getString("state") == "unchanged")
    finished.revision("call-c", "c", "Find a taxi", "tt-2", 1)
    check(finished.delivery.submitted.size == 2 && replies("call-c").isEmpty()) { "an independent async task was not dispatched" }
    println("PASS CON518-M2: a revision of a finished task is refused; a different task_id is a separate task")
  } finally { finished.close() }

  // Cold standby closed the connection: the call is gone; the outcome is announced the ordinary way.
  val cold = AsyncFixture()
  try {
    cold.asyncSubmit("a")
    event(JSONObject().put("kind", "Standby").put("state", "cold_standby").put("reason", "quiet"))
    event(JSONObject().put("kind", "Standby").put("state", "active").put("reason", "task_event"))
    cold.states["t-1"] = status("t-1", "completed")
    cold.talk.step("observe")
    check(replies("async-a").isEmpty() && results().size == 1) { "a call closed by cold standby was answered" }
    println("PASS CON-518: cold standby ends the async call; the outcome is announced")
  } finally { cold.close() }

  // R9-m2: provider calls belong to the connection they arrived on. When the engine retires it (its own
  // reconnect) while the Agent is still taking a request, the Agent work goes on, but nothing is sent to
  // the dead call and it is never bound as an async call again; the outcome is announced the ordinary way.
  fun AsyncFixture.reconnect() {
    event(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
    event(JSONObject().put("kind", "Connection").put("phase", "connecting"))
    event(JSONObject().put("kind", "Connection").put("phase", "handshaking"))
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
  }
  for (async in listOf(true, false)) {
    val slow = AsyncFixture()
    try {
      event(JSONObject().put("kind", "Connection").put("phase", "connected"))
      val gate = CompletableDeferred<Unit>()
      slow.delivery.submitGate = gate
      val generation = slow.talk.snapshot!!.generation
      input("a", "帮我找附近安静的咖啡店")
      tool("slow-a", "a", "submit", "Find three nearby quiet coffee shops", JSONObject().put("async", async))
      slow.reconnect()
      gate.complete(Unit)
      check(slow.delivery.submitted.size == 1 && slow.talk.snapshot!!.generation == generation) { "the Agent work or the conversation changed" }
      check(replies("slow-a").isEmpty()) { "async=$async: the retired call got a reply: ${replies("slow-a").map { it.params }}" }
      slow.states["t-1"] = status("t-1", "completed")
      slow.talk.step("observe")
      check(replies("slow-a").isEmpty() && results().single().params.getString("text").contains("Alder")) {
        "async=$async: the outcome went to the dead call or was lost (${results().size})" }
      println("PASS R9-m2: a ${if (async) "async" else "receipted"} submit the Agent took across an engine reconnect sends nothing to the retired call; the task runs and its outcome is announced once")
    } finally { slow.close() }
  }
  // Control: the same slow submit with the connection kept is bound and answered as before.
  val kept = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    val gate = CompletableDeferred<Unit>()
    kept.delivery.submitGate = gate
    kept.asyncSubmit("a")
    gate.complete(Unit)
    kept.states["t-1"] = status("t-1", "completed")
    kept.talk.step("observe")
    check(replies("async-a").size == 1 && results().isEmpty()) { "a slow submit on a live connection lost its async answer" }
    println("PASS R9-m2 control: a slow async submit on the same connection still answers its call")
  } finally { kept.close() }

  // A revision that steers the running task across a reconnect: the turn takes the change, neither the
  // old nor the new call is answered, and the outcome is announced.
  val steered = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    steered.revision("call-a", "a", "Book a table for 7 pm", "tt-1", 1)
    steered.talk.step("observe")
    val gate = CompletableDeferred<Unit>()
    steered.delivery.onSteer = { _, _, _ -> gate.await(); JSONObject().put("state", "accepted") }
    steered.revision("call-b", "b", "Book a table for 8 pm", "tt-1", 2)
    steered.reconnect()
    gate.complete(Unit)
    check(steered.delivery.steered.size == 1 && steered.delivery.submitted.size == 1) { "the steer did not reach the running turn" }
    steered.states["t-1"] = status("t-1", "completed")
    steered.talk.step("observe")
    check(replies("call-a").isEmpty() && replies("call-b").isEmpty()) { "a retired call was answered" }
    check(results().single().params.getString("text").contains("Alder")) { "the steered outcome was not announced" }
    // A receipted steer across a reconnect is not answered either.
    val receipted = AsyncFixture()
    try {
      event(JSONObject().put("kind", "Connection").put("phase", "connected"))
      receipted.submit("a")
      receipted.talk.step("observe")
      val held = CompletableDeferred<Unit>()
      receipted.delivery.onSteer = { _, _, _ -> held.await(); JSONObject().put("state", "accepted") }
      input("b", "Make it near the park")
      tool("steer-b", "b", "steer", "Make it near the park")
      receipted.reconnect()
      held.complete(Unit)
      check(receipted.delivery.steered.size == 1 && replies("steer-b").isEmpty()) { "the retired steer call got a receipt" }
    } finally { receipted.close() }
    println("PASS R9-m2: a steer the Agent took across an engine reconnect is applied; no retired call (async or receipted) is answered; the outcome is announced")
  } finally { steered.close() }

  // A spoken answer to the task's question, delivered across a reconnect: answered, but not replied to.
  val answer = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    answer.submit("a")
    answer.talk.step("observe")
    answer.states["t-1"] = status("t-1", "needs_user").put("pendingKey", "question-1")
    answer.talk.step("observe")
    results().lastOrNull()?.let { event(JSONObject().put("kind", "TaskResult").put("offerId", it.params.getString("offerId")).put("sent", true)) }
    answer.delivery.onPendingRequest = { thread, turn -> JSONObject().put("key", "question-1").put("method", "phone/askUser")
      .put("params", JSONObject().put("threadId", thread).put("turnId", turn).put("arguments", JSONObject().put("question", "Indoor or outdoor?")
        .put("options", org.json.JSONArray(listOf("Indoor", "Outdoor"))))) }
    val gate = CompletableDeferred<Unit>()
    answer.delivery.answerGate = gate
    input("b", "Indoor")
    tool("confirm-b", "b", "confirm", "Indoor", JSONObject().put("optionIndex", 0))
    answer.reconnect()
    gate.complete(Unit)
    check(answer.delivery.answered.single().first == "question-1") { "the answer did not reach the task" }
    check(replies("confirm-b").isEmpty()) { "the retired confirm call got a reply" }
    println("PASS R9-m2: a confirm answered across an engine reconnect reaches the task; the retired call gets no reply")
  } finally { answer.close() }

  // Video: the reply waits for the engine's Video event; a reconnect meanwhile ends the call.
  val video = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    input("v1", "Share my screen")
    tool("video-1", "v1", "video", "", JSONObject().put("videoSource", "screen"))
    event(JSONObject().put("kind", "Video").put("source", "screen").put("active", true).put("masked", false).put("reason", "").put("phase", "active"))
    delay(300)
    check(replies("video-1").size == 1) { "control: the video call was not answered" }
    // Sharing stopped by the user; the model then asks for the screen again and the engine reconnects
    // before the new share is up.
    event(JSONObject().put("kind", "Video").put("source", "none").put("active", false).put("masked", false).put("reason", "").put("phase", "off"))
    input("v2", "Share it again")
    tool("video-2", "v2", "video", "", JSONObject().put("videoSource", "screen"))
    check(replies("video-2").isEmpty()) { "answered before the video settled" }
    video.reconnect()
    event(JSONObject().put("kind", "Video").put("source", "screen").put("active", true).put("masked", false).put("reason", "").put("phase", "active"))
    delay(300)
    check(replies("video-2").isEmpty()) { "the retired video call was answered" }
    println("PASS R9-m2: a video call still settling when the engine reconnects is not answered on the new connection (control answered)")
  } finally { video.close() }

  // Standby: a refusal arriving after the call's connection was retired answers nothing.
  val standby = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    fun standbyCall(call: String, item: String): String {
      input(item, "Go to standby")
      tool(call, item, "standby", "", JSONObject().put("standbyMode", "hot"))
      return AudioClient.latest.calls.last { it.method == "audio.live.standby" }.also { check(it.params.getString("callId") == call) }.id
    }
    respond(standbyCall("sb-1", "s1"), ok = false, code = "LIVE_CONNECTING")
    check(JSONObject(replies("sb-1").single().params.getString("result")).getString("code") == "LIVE_CONNECTING") { "control: refusal not answered" }
    val id = standbyCall("sb-2", "s2")
    standby.reconnect()
    respond(id, ok = false, code = "LIVE_CONNECTING")
    check(replies("sb-2").isEmpty()) { "a refusal for a retired standby call was answered" }
    println("PASS R9-m2: a standby refusal for a call of a retired connection answers nothing (control answered)")
  } finally { standby.close() }

  // R10-m1: a mute closes the provider connection and an unmute opens a new one; a full release and
  // reconnect replaces it too. Calls of the old connection end with it, exactly as for an engine reconnect.
  fun standbyCall(call: String, item: String): String {
    input(item, "Go to standby")
    tool(call, item, "standby", "", JSONObject().put("standbyMode", "hot"))
    return AudioClient.latest.calls.last { it.method == "audio.live.standby" }.also { check(it.params.getString("callId") == call) }.id
  }
  val pausedVideo = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    input("v1", "Share my screen")
    tool("video-1", "v1", "video", "", JSONObject().put("videoSource", "screen"))
    check(replies("video-1").isEmpty()) { "answered before the video settled" }
    pausedVideo.pauseResume()
    check(pausedVideo.talk.snapshot!!.lifecycle == "active" && !pausedVideo.talk.snapshot!!.muted) { "not resumed" }
    event(JSONObject().put("kind", "Video").put("source", "screen").put("active", true).put("masked", false).put("reason", "").put("phase", "active"))
    delay(300)
    check(replies("video-1").isEmpty()) { "a video call of the connection closed by the mute was answered on the new one" }
    // Control: a video call made after the resume is answered on its own connection.
    event(JSONObject().put("kind", "Video").put("source", "none").put("active", false).put("masked", false).put("reason", "").put("phase", "off"))
    input("v2", "Share it again")
    tool("video-2", "v2", "video", "", JSONObject().put("videoSource", "screen"))
    event(JSONObject().put("kind", "Video").put("source", "screen").put("active", true).put("masked", false).put("reason", "").put("phase", "active"))
    delay(300)
    check(replies("video-2").size == 1) { "control: a video call after the resume was not answered" }
    println("PASS R10-m1: a video call still settling across a pause/resume is not answered on the new connection (control answered)")
  } finally { pausedVideo.close() }
  val pausedStandby = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    val id = standbyCall("sb-1", "s1")
    pausedStandby.pauseResume()
    respond(id, ok = false, code = "LIVE_CONNECTING")
    check(replies("sb-1").isEmpty()) { "a standby refusal for the call of a connection closed by the mute was answered" }
    respond(standbyCall("sb-2", "s2"), ok = false, code = "LIVE_CONNECTING")
    check(JSONObject(replies("sb-2").single().params.getString("result")).getString("code") == "LIVE_CONNECTING") { "control: refusal not answered" }
    println("PASS R10-m1: a standby refusal for a call from before a pause/resume answers nothing (control answered)")
  } finally { pausedStandby.close() }
  val rebuilt = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    input("v1", "Share my screen")
    tool("video-1", "v1", "video", "", JSONObject().put("videoSource", "screen"))
    val old = AudioClient.latest
    old.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
      .put("sessionId", "engine").put("kind", "Closed").put("reason", "NETWORK_FAILED")).toString())
    check(rebuilt.talk.snapshot!!.lifecycle == "disconnected") { "engine close: ${rebuilt.talk.snapshot!!.lifecycle}" }
    // The user reconnects: a new engine session and provider connection.
    rebuilt.talk.begin(null)
    rebuilt.talk.connect(rebuilt.talk.snapshot!!.sessionId)
    AudioClient.latest.listener.connected()
    AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", AudioClient.latest.calls.last { it.method == "audio.session.open" }.id)
      .put("ok", true).put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
    check(AudioClient.latest !== old && rebuilt.talk.snapshot!!.lifecycle == "active") { "not rebuilt: same=${AudioClient.latest === old} ${rebuilt.talk.snapshot}" }
    event(JSONObject().put("kind", "Video").put("source", "screen").put("active", true).put("masked", false).put("reason", "").put("phase", "active"))
    delay(300)
    check(replies("video-1").isEmpty() && old.calls.none { it.method == "audio.live.tool" }) { "a call of the released connection was answered" }
    println("PASS R10-m1: after a full release and reconnect a call of the old connection gets no reply")
  } finally { rebuilt.close() }

  // R10-m2: the provider cancels an async call while the Agent gateway is still taking it. The task runs,
  // but the cancelled call is never bound and gets nothing; the outcome is announced the ordinary way.
  val cancelledEarly = AsyncFixture()
  try {
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    val gate = CompletableDeferred<Unit>()
    cancelledEarly.delivery.submitGate = gate
    cancelledEarly.asyncSubmit("a")
    event(JSONObject().put("kind", "ToolCancelled").put("callId", "async-a").put("reason", "cancelled"))
    gate.complete(Unit)
    check(cancelledEarly.delivery.submitted.size == 1) { "the task did not start" }
    cancelledEarly.states["t-1"] = status("t-1", "completed")
    cancelledEarly.talk.step("observe")
    check(replies("async-a").isEmpty()) { "the cancelled call was bound and answered: ${replies("async-a").map { it.params }}" }
    check(results().single().params.getString("text").contains("Alder")) { "the outcome was not announced once (${results().size})" }
    // Control: another async call on the same connection, not cancelled, is still bound and answered.
    event(JSONObject().put("kind", "TaskResult").put("offerId", results().single().params.getString("offerId")).put("sent", true))
    event(JSONObject().put("kind", "ResponseDone").put("responseId", "r-a").put("itemId", "a"))
    cancelledEarly.asyncSubmit("b")
    cancelledEarly.states["t-2"] = status("t-2", "completed")
    cancelledEarly.talk.step("observe")
    check(replies("async-b").size == 1) { "control: a live async call lost its answer: submitted=${cancelledEarly.delivery.submitted.size} results=${results().size} ${cancelledEarly.states.keys}" }
    println("PASS R10-m2: an async call cancelled while the Agent took it is never bound or answered; the task runs and is announced once (control answered)")
  } finally { cancelledEarly.close() }

  // R10-m3: Gemini Live replaces its connection (goAway) or the provider cancels a call: the engine reports
  // ToolCancelled for it, and a receipt the Agent gateway was still preparing is not sent to it.
  val gemini = AsyncFixture("gemini-live")
  try {
    val gate = CompletableDeferred<Unit>()
    gemini.delivery.submitGate = gate
    gemini.submit("a")
    event(JSONObject().put("kind", "ToolCancelled").put("callId", "submit-a").put("reason", "retired"))
    gate.complete(Unit)
    check(gemini.delivery.submitted.size == 1 && replies("submit-a").isEmpty()) { "a retired Gemini call got a receipt: ${replies("submit-a").map { it.params }}" }
    gemini.delivery.submitGate = null
    gemini.submit("b")
    check(replies("submit-b").size == 1) { "control: a call of the new Gemini connection got no receipt" }
    println("PASS R10-m3: a Gemini call retired with its connection gets no receipt; the task runs; a call on the new connection is answered")
  } finally { gemini.close() }
}
