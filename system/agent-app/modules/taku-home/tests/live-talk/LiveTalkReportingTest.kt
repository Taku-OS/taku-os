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
private fun input(id: String, text: String) = event(JSONObject().put("kind", "Input").put("itemId", id).put("text", text).put("final", true))
/** A provider call; [userInput] is the fresh user input its response answers (blank: none, the model's own call). */
private fun tool(id: String, item: String, action: String, text: String, args: JSONObject = JSONObject(), userInput: String = item) =
  event(JSONObject().put("kind", "Tool").put("callId", id).put("itemId", item).put("action", action).put("text", text).put("args", args.toString())
    .put(LiveTalk.USER_INPUT_ID, userInput))
private fun status(id: String, state: String = "running", progress: String = "Searching coffee shops", pendingKey: String? = null) =
  JSONObject().put("taskId", id).put("turnId", "turn-$id").put("state", state).apply { pendingKey?.let { put("pendingKey", it) } }
    .put("terminal", state == "completed").put("needsUser", state == "needs_user").put("progress", progress)
    .put("reply", if (state == "completed") "Found three coffee shops" else "")
private fun results() = AudioClient.latest.calls.filter { it.method == "audio.live.result" }
private class Fixture {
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
  fun submit(item: String) {
    input(item, "Find coffee shops")
    tool("submit-$item", item, "submit", "Find three nearby quiet coffee shops")
  }
  fun close() { talk.close(); scope.cancel() }
}

/**
 * Host regression for Live Talk task reporting (CON-373 review R5): a refused command keeps its task
 * reported, background questions are announced, a result held during speech survives the next
 * submit, and each distinct question is announced once. Android, AudioClient and delivery are fakes.
 */
fun main() = runBlocking {
  // R5-M1: a refused steer leaves the task owned; its later completion updates the UI and is announced once.
  val failed = Fixture()
  try {
    failed.submit("a"); failed.talk.step("observe")
    failed.states["t-1"] = status("t-1", "needs_user", "Choose an area", "q-area")
    input("b", "Actually choose somewhere near the station")
    tool("steer-b", "b", "steer", "Use the station area")
    val reply = AudioClient.latest.calls.last { it.method == "audio.live.tool" && it.params.optString("callId") == "steer-b" }
    check(reply.params.getString("result").contains("LIVE_TASK_NEEDS_USER"))
    failed.states["t-1"] = status("t-1", "completed")
    failed.talk.step("observe")
    check(failed.talk.snapshot!!.task!!.state == "completed") { "stale UI ${failed.talk.snapshot!!.task}" }
    check(results().single().params.getString("text") == "Found three coffee shops") { "offers ${results().size}" }
    println("PASS R5-M1: refused steer keeps the task reported; completion updates the UI and is announced once")
  } finally { failed.close() }

  // CON519-M1: an ordinary Live steer stays in its turn. While the turn runs, the change is applied to the
  // tracked task; once it has ended (gateway preflight or a native refusal, both TURN_CHANGED), the model is
  // told it was not applied, nothing new is published, and the original task's outcome is still reported.
  for (ended in listOf(false, true)) {
    val f = Fixture()
    try {
      f.submit("a"); f.talk.step("observe")
      if (ended) f.delivery.onSteer = { _, _, _ ->
        f.states["t-1"] = status("t-1", "completed")
        JSONObject().put("state", "notSent").put("code", "TURN_CHANGED")
      }
      input("b", "Actually near the station")
      tool("steer-b", "b", "steer", "Find quiet coffee shops near the station")
      f.talk.step("observe")
      check(f.delivery.sameTurnSteers == listOf(true)) { "a Live steer may fall back to a new task: ${f.delivery.sameTurnSteers}" }
      check(f.delivery.steered.single().second == "turn-t-1") { "steered ${f.delivery.steered}" }
      check(f.delivery.submitted.size == 1) { "ended=$ended: a second task was published" }
      val reply = JSONObject(AudioClient.latest.calls.single { it.method == "audio.live.tool" && it.params.optString("callId") == "steer-b" }
        .params.getString("result"))
      if (ended) check(reply.getString("state") == "unchanged" && reply.getString("code") == "TURN_CHANGED" &&
        reply.getString("message").contains("not applied")) { "ended turn: $reply" }
      else check(reply.getString("state") == "accepted") { "running turn: $reply" }
      f.states["t-1"] = status("t-1", "completed")
      f.talk.step("observe")
      check(f.talk.snapshot!!.task!!.taskId == "t-1" && f.talk.snapshot!!.task!!.state == "completed") { "tracked ${f.talk.snapshot!!.task}" }
      check(results().single().params.getString("text") == "Found three coffee shops") { "ended=$ended: outcome ${results().size}" }
    } finally { f.close() }
  }
  println("PASS CON519-M1: a Live steer applies to its running turn; after the turn ended it is refused as not applied, no new task, the original outcome is reported")

  // R5-M1: a command refused because the phone locked also keeps the task reported.
  val lockedRefusal = Fixture()
  try {
    lockedRefusal.submit("a"); lockedRefusal.talk.step("observe")
    org.agentos.agent.home.ScreenState.isUsable = false
    input("b", "Make it the station area")
    tool("steer-b", "b", "steer", "Use the station area")
    check(AudioClient.latest.calls.last { it.method == "audio.live.tool" }.params.getString("result").contains("UNLOCK_REQUIRED"))
    // The model finishes its reply to the refused request.
    event(JSONObject().put("kind", "ResponseDone").put("responseId", "r-b").put("itemId", "b"))
    org.agentos.agent.home.ScreenState.isUsable = true
    lockedRefusal.states["t-1"] = status("t-1", "completed")
    lockedRefusal.talk.step("observe")
    check(results().size == 1) { "locked refusal lost the task: ${results().size}" }
    println("PASS R5-M1: a lock-refused command keeps the task reported")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; lockedRefusal.close() }

  // R5-M2: a background task's question is announced once; its ordinary progress stays silent.
  val background = Fixture()
  try {
    background.submit("a"); background.talk.step("observe")
    background.submit("b"); background.talk.step("observe")
    background.states["t-1"] = status("t-1", "running", "Comparing reviews")
    background.talk.step("observeBackground")
    check(results().isEmpty()) { "ordinary background progress was spoken" }
    background.states["t-1"] = status("t-1", "needs_user", "Choose indoor or outdoor seating", "q-seat")
    background.talk.step("observeBackground")
    check(results().single().params.getString("text").contains("Choose indoor"))
    event(JSONObject().put("kind", "TaskResult").put("offerId", results().single().params.getString("offerId")).put("sent", true))
    background.talk.step("observeBackground")
    check(results().size == 1) { "background question repeated" }
    println("PASS R5-M2: background question announced once; ordinary background steps stay silent")
  } finally { background.close() }

  // R5-M2: while locked, a question is announced without its content, then in full after unlock.
  val lockedQuestion = Fixture()
  try {
    lockedQuestion.submit("a"); lockedQuestion.talk.step("observe")
    org.agentos.agent.home.ScreenState.isUsable = false
    lockedQuestion.states["t-1"] = status("t-1", "needs_user", "Choose a private account", "q-private")
    lockedQuestion.talk.step("observe")
    val notice = results().single().params.getString("text")
    check(notice == LiveTalk.LOCKED_QUESTION_NOTICE && !notice.contains("private account")) { notice }
    event(JSONObject().put("kind", "TaskResult").put("offerId", results().single().params.getString("offerId")).put("sent", true))
    org.agentos.agent.home.ScreenState.isUsable = true
    lockedQuestion.talk.step("observe")
    check(results().size == 2 && results().last().params.getString("text").contains("private account"))
    println("PASS R5-M2: locked question notice hides its content; the question follows after unlock")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; lockedQuestion.close() }

  // R5-M3: a completion held while the user speaks survives the next submit and is announced once.
  val interrupted = Fixture()
  try {
    interrupted.submit("a"); interrupted.talk.step("observe")
    event(JSONObject().put("kind", "Speech").put("active", true))
    interrupted.states["t-1"] = status("t-1", "completed")
    interrupted.talk.step("observe")
    check(results().isEmpty()) // held while the user is talking
    event(JSONObject().put("kind", "Speech").put("active", false))
    interrupted.submit("b")
    check(interrupted.delivery.submitted.size == 2) { "B was not submitted" }
    interrupted.talk.step("observe"); interrupted.talk.step("observeBackground")
    check(results().single().params.getString("text") == "Found three coffee shops") { "offers ${results().size}" }
    event(JSONObject().put("kind", "TaskResult").put("offerId", results().single().params.getString("offerId")).put("sent", true))
    interrupted.talk.step("observeBackground")
    check(interrupted.talk.snapshot!!.tasks.none { it.taskId == "t-1" }) { "reported task should leave the list" }
    check(results().size == 1)
    println("PASS R5-M3: result held during speech survives the next submit, is announced once, then leaves the list")
  } finally { interrupted.close() }

  // R5-M4: Q1 -> confirm -> Q2 before the next poll; Q2 is announced; rereading Q2 is not.
  val questions = Fixture()
  try {
    questions.submit("a"); questions.talk.step("observe")
    questions.states["t-1"] = status("t-1", "needs_user", "Choose indoor or outdoor", "question-1")
    questions.talk.step("observe")
    val first = results().single()
    event(JSONObject().put("kind", "TaskResult").put("offerId", first.params.getString("offerId")).put("sent", true))
    questions.delivery.onPendingRequest = { thread, turn -> JSONObject().put("key", "question-1").put("method", "phone/askUser")
      .put("params", JSONObject().put("threadId", thread).put("turnId", turn).put("arguments", JSONObject().put("question", "Choose indoor or outdoor")
        .put("options", org.json.JSONArray(listOf("Indoor", "Outdoor"))))) }
    val liveRequest = questions.delivery.onPendingRequest
    for ((id, turn, key) in listOf(Triple("wrong-turn", "gui-turn", "question-1"),
      Triple("empty-turn", "", "question-1"), Triple("wrong-key", "turn-t-1", "another-question"))) {
      questions.delivery.onPendingRequest = { thread, expectedTurn ->
        liveRequest(thread, expectedTurn)?.put("key", key)?.apply { getJSONObject("params").put("turnId", turn) }
      }
      input(id, "Indoor")
      tool("deny-$id", id, "confirm", "Indoor", JSONObject().put("optionIndex", 0))
      check(questions.delivery.answered.isEmpty())
    }
    questions.delivery.onPendingRequest = liveRequest
    input("b", "Indoor")
    tool("answer-b", "b", "confirm", "Unused model paraphrase", JSONObject().put("optionIndex", 0))
    check(questions.delivery.answered.single().second.getInt("optionIndex") == 0)
    questions.states["t-1"] = status("t-1", "needs_user", "Choose a price range", "question-2")
    questions.talk.step("observe")
    check(results().size == 2 && results().last().params.getString("text").contains("price range")) { "offers ${results().size}" }
    event(JSONObject().put("kind", "TaskResult").put("offerId", results().last().params.getString("offerId")).put("sent", true))
    questions.talk.step("observe")
    check(results().size == 2) { "the same question was announced again" }
    // Same wording, different request: a new question.
    questions.states["t-1"] = status("t-1", "needs_user", "Choose a price range", "question-3")
    questions.talk.step("observe")
    check(results().size == 3) { "a new request with the same wording was not announced" }
    event(JSONObject().put("kind", "TaskResult").put("offerId", results().last().params.getString("offerId")).put("sent", true))
    questions.states["t-1"] = status("t-1", "completed")
    questions.talk.step("observe")
    check(results().size == 4 && results().last().params.getString("text") == "Found three coffee shops")
    println("PASS R5-M4: each distinct question (by pending key) announced once; same key not repeated; completion follows")
  } finally { questions.close() }

  val queued = Fixture()
  try {
    queued.delivery.onSubmit = {
      queued.states["queued"] = JSONObject().put("taskId", "queued").put("state", "queued")
      LiveReceipt("queued", "queued")
    }
    queued.submit("a")
    queued.talk.step("observe")
    queued.delivery.onPendingRequest = { thread, _ ->
      JSONObject().put("key", "gui").put("method", "phone/askUser")
        .put("params", JSONObject().put("threadId", thread).put("turnId", "gui-turn")
          .put("arguments", JSONObject().put("options", org.json.JSONArray(listOf("Yes", "No")))))
    }
    input("queued-confirm", "Yes")
    tool("deny-queued", "queued-confirm", "confirm", "Yes", JSONObject().put("optionIndex", 0))
    check(queued.delivery.answered.isEmpty())
    val result = AudioClient.latest.calls.last { it.method == "audio.live.tool" && it.params.optString("callId") == "deny-queued" }
    check(JSONObject(result.params.getString("result")).getString("state") == "notSent")
    println("PASS P2 #10: a queued Live task cannot answer the GUI turn's pending question")
  } finally { queued.close() }

  // Authority controls kept from the review: model text cannot authorize cancellation; locked submit refused.
  val authority = Fixture()
  try {
    authority.submit("a"); authority.talk.step("observe")
    authority.states["t-1"] = status("t-1", "needs_user", pendingKey = "confirmation-1")
    authority.talk.step("observe") // the user hears the question a spoken answer may answer
    authority.delivery.onPendingRequest = { thread, turn -> JSONObject().put("key", "confirmation-1").put("method", "phone/confirmAction")
      .put("params", JSONObject().put("threadId", thread).put("turnId", turn).put("arguments", JSONObject())) }
    input("b", "Tell me the progress")
    tool("confirm-b", "b", "confirm", "cancel")
    check(authority.delivery.answered.isEmpty())
    input("c", "cancel")
    tool("confirm-c", "c", "confirm", "This model text is deliberately different")
    check(authority.delivery.answered.single().second.getString("decision") == "cancel")
    org.agentos.agent.home.ScreenState.isUsable = false
    input("d", "Find another place")
    tool("submit-d", "d", "submit", "Open a private account")
    check(authority.delivery.submitted.size == 1)
    check(AudioClient.latest.calls.last { it.method == "audio.live.tool" }.params.getString("result").contains("UNLOCK_REQUIRED"))
    println("PASS: model text cannot authorize confirmAction cancellation; raw spoken cancel works; locked submit is refused")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; authority.close() }
  println("PASS LiveTalkReportingTest: refused commands, background questions, held results, distinct questions")
}
