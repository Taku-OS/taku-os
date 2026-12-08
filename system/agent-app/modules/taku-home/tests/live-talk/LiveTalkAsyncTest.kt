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

private class AsyncFixture {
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
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
  }
  /** A `taku_agent_submit` call as the MOSS-Live driver forwards it: action submit, args.async=true. */
  fun asyncSubmit(item: String) {
    input(item, "帮我找附近安静的咖啡店")
    tool("async-$item", item, "submit", "Find three nearby quiet coffee shops", JSONObject().put("async", true))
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
  // A browser generation lasts five minutes, crosses a wait and a reconnect, then asks for a quote.
  val browser = AsyncFixture()
  try {
    val brief = "Create a 15-second Higgsfield video using 10 photos from /storage/emulated/0/DCIM/Product; slow push-in, soft side lighting, clean background, preserve shape and label."
    browser.revision("browser-call", "browser-input", brief, "provider-browser", 1)
    check(browser.delivery.submitted.single().text == brief)
    browser.states["t-1"] = status("t-1").put("state", "waiting_event").put("progress", "Waiting for job-7; do not regenerate")
    android.os.SystemClock.now += 300_000
    event(JSONObject().put("kind", "ToolCancelled").put("callId", "browser-call").put("reason", "timed out"))
    event(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    browser.talk.step("observe")
    check(browser.delivery.submitted.size == 1 && results().isEmpty()) { "A five-minute wait resubmitted or announced completion" }
    check(AudioClient.latest.calls.any { it.method == "audio.live.context" && it.params.optString("text").contains("Waiting for job-7") })
    browser.states["t-1"] = status("t-1", "needs_user").put("pendingKey", "quote-7")
      .put("continued", true).put("continuationTaskId", "t-2").put("continuationTurnId", "event-turn").put("progress", "Confirm quoted credits on screen")
    browser.talk.step("observe")
    check(results().single().params.getString("text").contains("Confirm quoted credits"))
    check(browser.talk.snapshot!!.task!!.continuationTaskId == "t-2")
    val notice = results().single()
    event(JSONObject().put("kind", "TaskResult").put("offerId", notice.params.getString("offerId")).put("sent", true))
    browser.states["t-1"] = status("t-1", "running")
    browser.talk.step("observe")
    browser.states["t-1"] = status("t-1", "completed").put("reply", "job-7 saved: Movies/Taku/product.mp4; content://media/external/video/media/7")
    browser.talk.step("observe")
    check(browser.delivery.submitted.size == 1)
    check(results().last().params.getString("text").contains("Movies/Taku/product.mp4")) { "Video receipt lost after a question: ${results().map { it.params }}; ${browser.talk.snapshot}; announcement=${browser.talk.session().field("announcement")}" }
    println("PASS browser generation: five-minute wait, reconnect, quote and gallery receipt without duplicate submit")
  } finally { browser.close() }

  for (outcome in listOf("declined", "expired")) {
    val proposal = AsyncFixture()
    try {
      proposal.asyncSubmit("a")
      event(JSONObject().put("kind", "ToolCancelled").put("callId", "async-a").put("reason", "timed out"))
      proposal.states["t-1"] = status("t-1", "needs_user").put("continued", true).put("continuationTaskId", "42")
        .put("pendingKey", "event-proposal:42").put("progress", "Review the follow-up proposal on screen in the original chat")
      proposal.talk.step("observe")
      check(results().single().params.getString("text").contains("original chat"))
      event(JSONObject().put("kind", "TaskResult").put("offerId", results().single().params.getString("offerId")).put("sent", true))
      proposal.delivery.onPendingRequest = { _, _ -> error("An unstarted event proposal has no native question turn") }
      input("answer", "yes")
      tool("proposal-confirm", "answer", "confirm", "yes")
      check(JSONObject(replies("proposal-confirm").single().params.getString("result")).getString("message").contains("on screen"))
      check(proposal.delivery.answered.isEmpty())
      proposal.states["t-1"]!!.put("progress", "Follow-up proposal is snoozed; review it in the original chat")
      proposal.talk.step("observe")
      check(results().size == 1) { "The same proposal was announced again" }
      val stopped = "Follow-up proposal $outcome; automatic waiting stopped. The existing provider job may still be running."
      proposal.states["t-1"] = status("t-1", "cancelled").put("terminal", true).put("continued", true)
        .put("continuationTaskId", "42").put("reply", stopped)
      proposal.talk.step("observe")
      check(results().last().params.getString("text") == stopped) { "Stopped follow-up was reported as cancelled generation" }
      event(JSONObject().put("kind", "TaskResult").put("offerId", results().last().params.getString("offerId")).put("sent", true))
      proposal.talk.step("observe")
      check(results().size == 2 && proposal.delivery.submitted.size == 1)
      tool("proposal-status", "answer", "status", "")
      check(JSONObject(replies("proposal-status").single().params.getString("result")).getString("message").contains(stopped))
      println("PASS event proposal: on-screen confirmation only, snooze, $outcome receipt and one generation submission")
    } finally { proposal.close() }
  }

}
