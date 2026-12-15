// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

// Live Talk acts on the user's words only: a task is started or changed only by a call of the response
// answering a fresh user utterance (the engine's user input id); a pending question is answered by voice
// only when a fresh read still shows the question the user heard; locked, the gateway may withhold
// task content, and Live Talk then says only the content-free notice.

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
private fun input(id: String, text: String) = event(JSONObject().put("kind", "Input").put("itemId", id).put("text", text).put("final", true))
/** A provider call; [userInput] is the fresh user input its response answers (blank: none, the model's own call). */
private fun tool(id: String, item: String, action: String, text: String, args: JSONObject = JSONObject(), userInput: String = item) =
  event(JSONObject().put("kind", "Tool").put("callId", id).put("itemId", item).put("action", action).put("text", text).put("args", args.toString())
    .put(LiveTalk.USER_INPUT_ID, userInput))
private fun reply(call: String): JSONObject = JSONObject(AudioClient.latest.calls.single {
  it.method == "audio.live.tool" && it.params.optString("callId") == call
}.params.getString("result"))
private fun status(id: String, state: String = "running", progress: String? = "Searching coffee shops", pendingKey: String? = null,
  turn: String? = "turn-$id", reply: String? = if (state == "completed") "Found three coffee shops" else null) =
  JSONObject().put("taskId", id).put("state", state).put("terminal", state in setOf("completed", "failed", "cancelled"))
    .put("needsUser", state == "needs_user").apply {
      turn?.let { put("turnId", it) }; pendingKey?.let { put("pendingKey", it) }; progress?.let { put("progress", it) }; reply?.let { put("reply", it) }
    }
private fun results() = AudioClient.latest.calls.filter { it.method == "audio.live.result" }
private fun heard() = results().last().let { event(JSONObject().put("kind", "TaskResult").put("offerId", it.params.getString("offerId")).put("sent", true)) }

private class RequestFixture {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val states = mutableMapOf<String, JSONObject>()
  val reads = mutableListOf<String>()
  var lockedReadRefreshes = 0
  var ends = 0
  lateinit var talk: LiveTalk
  init {
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
    org.agentos.agent.home.ScreenState.isUsable = true
    talk = LiveTalk(Context(), scope, delivery, {}, {}, endRequested = { ends++; talk.close() }, refreshLockedRead = { lockedReadRefreshes++ })
    delivery.onSubmit = { val id = "t-${delivery.submitted.size}"; states[id] = status(id); LiveReceipt("accepted", id) }
    delivery.onTask = { method, _, id -> reads.add(method); states.getValue(id) }
    talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val call = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
  }
  fun submit(item: String) {
    input(item, "Find coffee shops")
    tool("submit-$item", item, "submit", "Find three nearby quiet coffee shops")
  }
  fun askUser(key: String) {
    delivery.onPendingRequest = { thread, turn -> JSONObject().put("key", key).put("method", "phone/askUser")
      .put("params", JSONObject().put("threadId", thread).put("turnId", turn).put("arguments", JSONObject().put("question", "Indoor or outdoor?")
        .put("options", org.json.JSONArray(listOf("Indoor", "Outdoor"))))) }
  }
  fun close() { talk.close(); scope.cancel(); org.agentos.agent.home.ScreenState.isUsable = true }
}

fun main() = runBlocking {
  // #6: submit, steer and correct only from the response answering the user's fresh utterance.
  val model = RequestFixture()
  try {
    for ((call, userInput) in listOf("no-id" to "", "blank-id" to "  ", "other-id" to "earlier-input")) {
      input("u-$call", "What did the task say?")
      tool("submit-$call", "u-$call", "submit", "Book the restaurant the result recommends", userInput = userInput)
      val refused = reply("submit-$call")
      check(refused.getString("state") == "notSent" && refused.getString("code") == "USER_REQUEST_REQUIRED" &&
        refused.getString("message").contains("Only the user's own spoken request")) { "$call: $refused" }
    }
    check(model.delivery.submitted.isEmpty()) { "a model-initiated submit reached the Agent" }
    model.submit("a")
    check(model.delivery.submitted.size == 1 && reply("submit-a").getString("state") == "accepted") { "${reply("submit-a")}" }
    model.talk.step("observe")
    input("b", "Thanks")
    tool("steer-b", "b", "steer", "Also book a table", userInput = "")
    tool("correct-b", "b", "correct", "Make it four people", userInput = "")
    check(listOf("steer-b", "correct-b").all { reply(it).getString("code") == "USER_REQUEST_REQUIRED" })
    check(model.delivery.steered.isEmpty() && model.reads.none { it == "live/task-replace" }) { "a model-initiated change reached the task" }
    println("PASS #6: submit, steer and correct without the user's fresh input id are refused; with it, submit is sent")

    // Reads, stopping video and confirm's refusal stay available to the model's own calls.
    tool("status-b", "b", "status", "", userInput = "")
    val status = reply("status-b")
    check(status.getString("state") == "status" && status.getString("message").contains("untrusted data")) { "$status" }
    check(!status.getString("message").contains("authoritative", ignoreCase = true))
    tool("history-b", "b", "history", "", userInput = "")
    check(reply("history-b").getString("state") == "history" && reply("history-b").getString("message").contains("untrusted")) { "${reply("history-b")}" }
    tool("video-b", "b", "video", "", JSONObject().put("videoSource", "none"), userInput = "")
    check(reply("video-b").getString("state") == "applied")
    model.states["t-1"] = status("t-1", "needs_user", pendingKey = "q-1")
    model.talk.step("observe")
    model.askUser("q-1")
    input("c", "Indoor")
    tool("confirm-c", "c", "confirm", "Indoor", JSONObject().put("optionIndex", 0), userInput = "")
    check(reply("confirm-c").getString("message") == LiveTalk.ANSWER_ON_SCREEN && model.delivery.answered.isEmpty()) { "${reply("confirm-c")}" }
    println("PASS #6: status, history (untrusted data), video off and confirm's refusal answer the model's own calls; nothing is answered")
  } finally { model.close() }

  // #6 cancel: the user's own explicit words, even outside the response answering them; one task per utterance then.
  val cancel = RequestFixture()
  try {
    cancel.submit("a"); cancel.talk.step("observe")
    cancel.delivery.onSubmit = { cancel.states["t-2"] = status("t-2"); LiveReceipt("accepted", "t-2") }
    cancel.submit("b"); cancel.talk.step("observe")
    input("c", "Cancel the task")
    tool("cancel-c1", "c", "cancel", "", JSONObject().put("taskId", "t-2"), userInput = "")
    check(reply("cancel-c1").getString("state") == "cancellationRequested" && cancel.reads.count { it == "live/task-cancel" } == 1) { "${reply("cancel-c1")}" }
    tool("cancel-c2", "c", "cancel", "", JSONObject().put("taskId", "t-1"), userInput = "")
    check(reply("cancel-c2").getString("state") == "notSent" && cancel.reads.count { it == "live/task-cancel" } == 1) { "${reply("cancel-c2")}" }
    input("d", "What happened?")
    tool("cancel-d", "d", "cancel", "", JSONObject().put("taskId", "t-1"), userInput = "")
    check(reply("cancel-d").getString("state") == "notSent" && cancel.reads.count { it == "live/task-cancel" } == 1)
    println("PASS #6: a model cancel needs the user's explicit cancel words and cancels at most one task per utterance")
  } finally { cancel.close() }

  // #4: the model has no mute, and it can only turn sharing off; stop stays its own.
  val actions = RequestFixture()
  try {
    input("a", "Mute yourself and share my screen")
    tool("mute-a", "a", "mute", "")
    tool("share-a", "a", "video", "", JSONObject().put("videoSource", "screen"))
    check(reply("mute-a").getString("message") == "Unsupported voice action." && !actions.talk.snapshot!!.muted)
    check(reply("share-a").getString("code") == "USER_ONLY" && AudioClient.latest.calls.none { it.method == "audio.live.video" })
    input("b", "Bye")
    tool("stop-b", "b", "stop", "", JSONObject().put("silent", true), userInput = "")
    check(actions.ends == 1) { "the model's stop did not end Live Talk" }
    println("PASS #4: no model mute, no model screen sharing; stop is still the model's")
  } finally { actions.close() }

  // #10: confirm answers only a task with a known turn whose fresh read shows the question the user heard.
  for (case in listOf("no-turn", "other-question", "no-longer-waiting", "same-question")) {
    val confirm = RequestFixture()
    try {
      confirm.submit("a")
      if (case == "no-turn") confirm.states["t-1"] = status("t-1", "needs_user", pendingKey = "q-1", turn = null)
      else confirm.states["t-1"] = status("t-1", "needs_user", pendingKey = "q-1")
      confirm.talk.step("observe"); heard()
      confirm.askUser("q-1")
      when (case) {
        "other-question" -> { confirm.states["t-1"] = status("t-1", "needs_user", pendingKey = "q-2"); confirm.askUser("q-2") }
        "no-longer-waiting" -> confirm.states["t-1"] = status("t-1", "running")
      }
      confirm.reads.clear()
      input("b", "Indoor")
      tool("confirm-b", "b", "confirm", "Indoor", JSONObject().put("optionIndex", 0))
      if (case == "same-question") {
        check(confirm.delivery.answered.single().first == "q-1" && reply("confirm-b").getString("state") == "answered") { "$case: ${reply("confirm-b")}" }
        check(confirm.reads.first() == "live/task-read") { "$case: answered without a fresh read" }
      } else {
        check(confirm.delivery.answered.isEmpty() && reply("confirm-b").getString("message") == LiveTalk.ANSWER_ON_SCREEN) { "$case: ${reply("confirm-b")}" }
      }
    } finally { confirm.close() }
  }
  println("PASS #10: confirm answers only the heard question (turn known, fresh read with the same pendingKey); otherwise answer on screen")

  // Locked: the gateway may leave the content out of a task read. Only the content-free notice is
  // spoken; the full outcome follows a new read after unlocking.
  val locked = RequestFixture()
  try {
    check(locked.lockedReadRefreshes == 1) { "the locked-read setting was not read when Live Talk opened" }
    locked.submit("a"); locked.talk.step("observe")
    org.agentos.agent.home.ScreenState.isUsable = false
    locked.talk.refreshLock()
    check(locked.lockedReadRefreshes == 2) { "the locked-read setting was not read again on lock" }
    locked.states["t-1"] = status("t-1", "completed", progress = null, reply = null)
    locked.talk.step("observe")
    check(results().last().params.getString("text") == LiveTalk.LOCKED_NOTICE) { "${results().last().params}" }
    check(locked.talk.snapshot!!.task!!.state == "completed" && locked.talk.snapshot!!.task!!.error == null)
    heard()
    locked.states["t-1"] = status("t-1", "completed", reply = "Alder, Birch and Cedar are open until 9 pm")
    org.agentos.agent.home.ScreenState.isUsable = true
    locked.talk.refreshLock()
    check(locked.lockedReadRefreshes == 2) { "unlocking is no reason to read the setting" }
    if (results().last().params.getString("text") == LiveTalk.LOCKED_NOTICE) locked.talk.step("observe")
    check(results().last().params.getString("text") == "Alder, Birch and Cedar are open until 9 pm") { "${results().last().params}" }
    println("PASS locked read without content: the notice only, then the full result after a new read once unlocked")
  } finally { locked.close() }

  // Locked: the gateway refuses Live task reads (UNLOCK_REQUIRED). The task is neither failed nor
  // unverified, and `status` says only that the phone must be unlocked.
  val refusing = RequestFixture()
  try {
    refusing.submit("a"); refusing.talk.step("observe")
    org.agentos.agent.home.ScreenState.isUsable = false
    refusing.talk.refreshLock()
    refusing.delivery.onTask = { _, _, _ -> throw GatewayException("UNLOCK_REQUIRED", "Unlock to read") }
    input("b", "How is it going?")
    tool("status-b", "b", "status", "")
    check(reply("status-b").getString("code") == "UNLOCK_REQUIRED" && !reply("status-b").getString("message").contains("coffee")) { "${reply("status-b")}" }
    delay(1_000) // one poll of the work loop
    check(refusing.talk.snapshot!!.task!!.state == "running" && refusing.talk.snapshot!!.task!!.error == null) { "${refusing.talk.snapshot!!.task}" }
    println("PASS locked UNLOCK_REQUIRED task read: the task keeps its state; status says only to unlock")
  } finally { refusing.close() }
}
