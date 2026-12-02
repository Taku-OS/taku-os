// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject
import org.json.JSONArray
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
private fun tool(id: String, item: String, action: String, text: String, args: JSONObject = JSONObject()) =
  event(JSONObject().put("kind", "Tool").put("callId", id).put("itemId", item).put("action", action).put("text", text).put("args", args.toString()))
private fun status(id: String, state: String = "running", progress: String = "Searching coffee shops", pendingKey: String? = null) =
  JSONObject().put("taskId", id).put("turnId", "turn-$id").put("state", state).apply { pendingKey?.let { put("pendingKey", it) } }
    .put("terminal", state == "completed").put("needsUser", state == "needs_user").put("progress", progress)
    .put("reply", if (state == "completed") "Found three coffee shops" else "")
private fun results() = AudioClient.latest.calls.filter { it.method == "audio.live.result" }
private class StatusFixture(profile: String = "moss-live", threadId: String? = null, history: (suspend (String, String?, String?) -> JSONObject)? = null, startLocked: Boolean = false) {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val states = mutableMapOf<String, JSONObject>()
  val talk = LiveTalk(Context(), scope, delivery, {}, {})
  init {
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
    org.agentos.agent.home.ScreenState.isUsable = !startLocked
    history?.let { delivery.onHistory = it }
    delivery.onSubmit = { val id = "t-${delivery.submitted.size}"; states[id] = status(id); LiveReceipt("accepted", id) }
    delivery.onTask = { _, _, id -> states.getValue(id) }
    talk.begin(threadId); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val call = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", profile)).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
  }
  fun submit(item: String) {
    input(item, "Find coffee shops")
    tool("submit-$item", item, "submit", "Find three nearby quiet coffee shops")
  }
  fun close() { talk.close(); scope.cancel() }
}


private suspend fun LiveTalk.processCurrent() = suspendCoroutine<Any?> { continuation ->
  val method = javaClass.declaredMethods.single { it.name == "process" && it.parameterCount == 3 }
  val s = session()
  try {
    val result = method.apply { isAccessible = true }.invoke(this, s, s.field("command")!!, continuation)
    if (result !== COROUTINE_SUSPENDED) continuation.resume(result)
  } catch (failure: java.lang.reflect.InvocationTargetException) { continuation.resumeWithException(failure.targetException) }
}

private fun ack() = event(JSONObject().put("kind", "TaskResult")
  .put("offerId", results().last().params.getString("offerId")).put("sent", true))

private fun StatusFixture.busyContract(): MutableSet<String> {
  val busy = mutableSetOf<String>()
  delivery.onSubmit = { request ->
    if (request.threadId in busy) LiveReceipt("notSent", code = "THREAD_BUSY")
    else {
      busy.add(request.threadId)
      val id = "t-${delivery.submitted.size}"
      states[id] = status(id)
      LiveReceipt("accepted", id)
    }
  }
  return busy
}

private fun statusReply(call: String) = AudioClient.latest.calls.lastOrNull {
  it.method == "audio.live.tool" && it.params.optString("callId") == call
}
private fun terminalResult(text: String = "Found three quiet coffee shops") =
  status("t-1", "completed").put("reply", text)

/**
 * Host regression for CON-373 review R9: live `status` replies follow the connection that asked,
 * deduplicate announcements only once accepted, and return a single task's whole stored result.
 */
fun main() = runBlocking {
  // Control: the normal, connected status query carries a newly completed result.
  val fresh = StatusFixture()
  try {
    fresh.submit("a"); fresh.talk.step("observe")
    fresh.states["t-1"] = terminalResult()
    tool("fresh-status", "a", "status", "")
    val freshReply = statusReply("fresh-status")!!
    check(freshReply.params.getString("result").contains("three quiet coffee shops"))
    fresh.talk.step("observe")
    check(results().isEmpty()) { "announced while the status reply was unconfirmed" }
    AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", freshReply.id).put("ok", true).put("result", JSONObject()).toString())
    event(JSONObject().put("kind", "PrivateToolResult").put("callId", "fresh-status").put("sent", true))
    fresh.talk.step("observe")
    check(results().isEmpty()) { "announced again after the status reply was accepted" }
    println("PASS: current-connection status returns the fresh result; once accepted it is not announced again")
  } finally { fresh.close() }

  // Suspends only the explicit query. Periodic observation remains an independent read.
  val resumed = StatusFixture()
  try {
    resumed.submit("a"); resumed.talk.step("observe")
    val pending = CompletableDeferred<JSONObject>()
    var nextRead = true
    resumed.delivery.onTask = { _, _, id ->
      if (nextRead) { nextRead = false; pending.await() } else resumed.states.getValue(id)
    }
    val beforeGeneration = resumed.talk.snapshot!!.generation
    tool("old-status", "a", "status", "")
    check(statusReply("old-status") == null)
    resumed.talk.setMuted(true)
    event(JSONObject().put("kind", "Mic").put("muted", true))
    resumed.talk.setMuted(false)
    event(JSONObject().put("kind", "Mic").put("muted", false))
    check(resumed.talk.snapshot!!.generation > beforeGeneration)
    resumed.states["t-1"] = terminalResult("Result that nobody heard")
    pending.complete(resumed.states.getValue("t-1"))
    check(statusReply("old-status") == null) { "a status reply was sent for a call the reconnect ended" }
    repeat(2) { resumed.talk.step("observe"); resumed.talk.step("observeBackground") }
    check(resumed.talk.snapshot!!.task!!.state == "completed")
    check(results().single().params.getString("text") == "Result that nobody heard") { "completion not announced: ${results().size}" }
    println("PASS R9-M1: a status query across mute/resume sends nothing for the ended call; the completion is announced")
  } finally { resumed.close() }

  // Control: lock during the await does not send or consume the private result.
  val locked = StatusFixture()
  try {
    locked.submit("a"); locked.talk.step("observe")
    val pending = CompletableDeferred<JSONObject>()
    var nextRead = true
    locked.delivery.onTask = { _, _, id -> if(nextRead) { nextRead=false; pending.await() } else locked.states.getValue(id) }
    tool("locked-status", "a", "status", "")
    org.agentos.agent.home.ScreenState.isUsable = false
    locked.talk.refreshLock()
    locked.states["t-1"] = terminalResult("Private result after unlocking")
    pending.complete(locked.states.getValue("t-1"))
    check(!statusReply("locked-status")!!.params.getString("result").contains("Private result"))
    org.agentos.agent.home.ScreenState.isUsable = true
    locked.talk.refreshLock(); locked.talk.step("observe")
    check(results().last().params.getString("text") == "Private result after unlocking")
    println("PASS: a lock during status refresh returns only the generic status; unlock still offers the private result")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; locked.close() }

  // Control: close while refreshing must not publish a reply into a closed conversation.
  val closed = StatusFixture()
  try {
    closed.submit("a"); closed.talk.step("observe")
    val pending = CompletableDeferred<JSONObject>()
    closed.delivery.onTask = { _, _, _ -> pending.await() }
    tool("closed-status", "a", "status", "")
    closed.talk.close()
    pending.complete(terminalResult())
    check(statusReply("closed-status") == null && results().isEmpty())
    println("PASS: close during status refresh suppresses the old reply")
  } finally { closed.close() }

  val longResult = StatusFixture()
  try {
    longResult.submit("a"); longResult.talk.step("observe")
    val body = "Verified research detail. ".repeat(80) + " FINAL_CONCLUSION_42"
    check(body.length in 2001..2400)
    longResult.states["t-1"] = terminalResult(body)
    tool("long-status", "a", "status", "")
    val reply = statusReply("long-status")!!.params.getString("result")
    check(reply.contains("FINAL_CONCLUSION_42")) { "single-task status lost the end of the stored result" }
    println("PASS R9-M3: a ${body.length}-character result is returned whole by a single-task status")
  } finally { longResult.close() }

  // R9-M1: a status reply the engine refuses leaves its result to be announced.
  val refused = StatusFixture()
  try {
    refused.submit("a"); refused.talk.step("observe")
    refused.states["t-1"] = terminalResult("Refused reply result")
    tool("refused-status", "a", "status", "")
    val reply = statusReply("refused-status")!!
    AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", reply.id).put("ok", false)
      .put("error", JSONObject().put("code", "SESSION_CHANGED")).toString())
    refused.talk.step("observe")
    check(results().single().params.getString("text") == "Refused reply result") { "refused status swallowed the result" }
    println("PASS R9-M1: a refused status reply keeps its result unreported, and it is announced")
  } finally { refused.close() }
  // Real history projection is tested separately from the suspendable delivery fixture.
  val authorityCalls = mutableListOf<String>()
  val exact = LiveHistoryContext.read("task", null, "100") { method, args ->
    authorityCalls.add(method)
    when (method) {
      "readTaskDetail" -> JSONObject().put("taskId", args.getString("taskId")).put("threadId", "owner-thread").put("turnId", "old-turn")
      else -> {
        check(args.getString("threadId") == "owner-thread")
        JSONObject("""{"thread":{"id":"owner-thread","turns":[{"id":"old-turn","items":[{"type":"commandExecution","output":"complete steps"}]},{"id":"new-turn","items":[{"output":"other task"}]}]}}""")
      }
    }
  }
  check(authorityCalls == listOf("readTaskDetail", "readSession"))
  check(exact.getBoolean("stepsAvailable") && exact.getJSONObject("turn").getString("id") == "old-turn" && !exact.toString().contains("other task"))
  val gone = LiveHistoryContext.read("task", null, "100") { method, _ ->
    if (method == "readTaskDetail") JSONObject().put("threadId", "owner-thread").put("turnId", "old-turn")
    else JSONObject("""{"thread":{"id":"different-thread","turns":[{"id":"old-turn"}]}}""")
  }
  check(!gone.getBoolean("stepsAvailable") && !gone.has("turn"))
  println("PASS: authoritative task history binds execution steps to exact task thread and turn")

  val turns = JSONArray()
  for (i in 0 until 200) turns.put(JSONObject().put("id", "turn-$i").put("status", "completed")
    .put("items", JSONArray().put(JSONObject().put("type", "commandExecution").put("output", "logs".repeat(5000)))
      .put(JSONObject().put("type", "userMessage").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "question-$i"))))))
  val snapshot = LiveHistoryContext()
  val longThread = JSONObject().put("thread", JSONObject().put("id", "long-thread").put("turns", turns))
  val newest = snapshot.start(LiveHistoryContext.queryText("session", longThread))
  check(newest.getString("content").contains("question-199") && !newest.getString("content").contains("logs"))
  val taskFirst = snapshot.start(LiveHistoryContext.queryText("task", JSONObject()
    .put("turn", JSONObject().put("items", "huge steps".repeat(500))).put("reply", "REPORT_START").put("state", "completed")))
  check(taskFirst.getString("content").contains("REPORT_START"))
  check(snapshot.page(newest.getString("cursor"), newest.getInt("nextOffset")).getInt("totalLength") == newest.getInt("totalLength"))
  println("PASS: newest readable turns precede raw steps, task report precedes execution detail, overlapping cursors survive")

  // History uses fixed snapshots and paginates the entire authoritative JSON, including Unicode.
  val historyBody = ("Long detail \\ \" 😃\n").repeat(500) + "END_OF_REPORT"
  val historyJson = JSONObject().put("taskId", "100").put("reply", historyBody)
  val reads = mutableListOf<Triple<String, String?, String?>>()
  val historical = StatusFixture(threadId = "thread-origin", history = { kind, thread, task ->
    reads.add(Triple(kind, thread, task))
    if (kind == "session") JSONObject("""{"thread":{"turns":[{"items":[{"type":"userMessage","content":[{"type":"text","text":"Earlier user message"}]},{"type":"agentMessage","text":"Earlier agent result"}]}]}}""")
    else historyJson
  })
  try {
    check(AudioClient.latest.calls.any { it.method == "audio.session.open" && it.params.getJSONArray("history").toString().contains("Earlier user message") })
    input("history-input", "Read a prior task")
    tool("history-first", "history-input", "history", "", JSONObject().put("scope", "task").put("taskId", "100"))
    var page = JSONObject(statusReply("history-first")!!.params.getString("result")).getJSONObject("page")
    val complete = StringBuilder(page.getString("content"))
    var n = 0
    while (page.getBoolean("hasMore")) {
      val nextCall = "history-page-${++n}"
      tool(nextCall, "history-input", "history", "", JSONObject().put("cursor", page.getString("cursor")).put("offset", page.getInt("nextOffset")))
      val reply = statusReply(nextCall)!!.params.getString("result")
      check(reply.length <= 12000)
      page = JSONObject(reply).getJSONObject("page")
      complete.append(page.getString("content"))
    }
    check(JSONObject(complete.toString()).getString("reply") == historyBody)
    check(reads.count { it.first == "task" } == 1)
    tool("history-threads", "history-input", "history", "", JSONObject().put("scope", "threads"))
    tool("history-other", "history-input", "history", "", JSONObject().put("scope", "session").put("threadId", "thread-other"))
    check(reads.any { it.first == "threads" } && reads.any { it.first == "session" && it.second == "thread-other" })

    val wait = CompletableDeferred<JSONObject>()
    historical.delivery.onHistory = { _, _, _ -> wait.await() }
    tool("history-lock-race", "history-input", "history", "", JSONObject().put("scope", "task").put("taskId", "100"))
    org.agentos.agent.home.ScreenState.isUsable = false
    historical.talk.refreshLock()
    wait.complete(historyJson)
    check(JSONObject(statusReply("history-lock-race")!!.params.getString("result")).getString("code") == "UNLOCK_REQUIRED")
    tool("history-locked", "history-input", "history", "", JSONObject().put("scope", "threads"))
    check(JSONObject(statusReply("history-locked")!!.params.getString("result")).getString("code") == "UNLOCK_REQUIRED")
    org.agentos.agent.home.ScreenState.isUsable = true
    historical.talk.refreshLock()
    val waiting = CompletableDeferred<JSONObject>()
    historical.delivery.onHistory = { _, _, _ -> waiting.await() }
    tool("history-stale", "history-input", "history", "", JSONObject().put("scope", "task").put("taskId", "100"))
    historical.talk.setMuted(true)
    event(JSONObject().put("kind", "Mic").put("muted", true))
    historical.talk.setMuted(false)
    event(JSONObject().put("kind", "Mic").put("muted", false))
    waiting.complete(historyJson)
    check(statusReply("history-stale") == null)
    println("PASS: historical preload, stable Unicode pagination, cross-thread reads and lock/reconnect races")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; historical.close() }

  var lockedReads = 0
  val lockedStart = StatusFixture(threadId = "thread-private", history = { _, _, _ ->
    lockedReads++
    JSONObject("""{"thread":{"turns":[{"items":[{"type":"agentMessage","text":"Private earlier result"}]}]}}""")
  }, startLocked = true)
  try {
    check(lockedReads == 0)
    check(AudioClient.latest.calls.single { it.method == "audio.session.open" }.params.getJSONArray("history").length() == 0)
    check(AudioClient.latest.calls.none { it.method == "audio.live.context" && it.params.toString().contains("Private earlier result") })
    org.agentos.agent.home.ScreenState.isUsable = true
    lockedStart.talk.refreshLock()
    check(lockedReads == 1 && AudioClient.latest.calls.any { it.method == "audio.live.context" && it.params.toString().contains("Private earlier result") })
    println("PASS: opening while locked does not read or upload private history; unlocking loads it")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; lockedStart.close() }

  val lockReplay = StatusFixture(history = { _, _, _ -> JSONObject().put("reply", "Secret report") })
  try {
    input("public-before-lock", "Remember the public conversation")
    input("private-before-lock", "Read my secret report")
    tool("private-before-lock-tool", "private-before-lock", "history", "", JSONObject().put("scope", "task").put("taskId", "100"))
    check(statusReply("private-before-lock-tool")!!.params.getString("result").contains("privateData"))
    input("private-follow-up", "Private follow-up")
    val turns = lockReplay.talk.session().field("history") as Collection<*>
    check(turns.contains(Triple("user", "Remember the public conversation", false)))
    check(turns.contains(Triple("user", "Private follow-up", true)))
    org.agentos.agent.home.ScreenState.isUsable = false
    lockReplay.talk.refreshLock()
    event(JSONObject().put("kind", "Standby").put("state", "cold_standby"))
    event(JSONObject().put("kind", "Mic").put("muted", false).put("privateContext", false).put("privateHistoryOmitted", true))
    input("public-after-lock", "Continue the public conversation")
    check(turns.contains(Triple("user", "Continue the public conversation", false)))
    check(AudioClient.latest.calls.none { it.method == "audio.live.context" && it.params.toString().contains("Private follow-up") })
    org.agentos.agent.home.ScreenState.isUsable = true
    lockReplay.talk.refreshLock()
    check(AudioClient.latest.calls.any { it.method == "audio.live.context" && it.params.toString().contains("Private follow-up") })
    check(AudioClient.latest.calls.none { it.method == "audio.live.context" && it.params.toString().contains("Remember the public conversation") })
    val count = AudioClient.latest.calls.count { it.method == "audio.live.context" && it.params.toString().contains("Private follow-up") }
    org.agentos.agent.home.ScreenState.isUsable = false
    lockReplay.talk.refreshLock()
    org.agentos.agent.home.ScreenState.isUsable = true
    lockReplay.talk.refreshLock()
    check(AudioClient.latest.calls.count { it.method == "audio.live.context" && it.params.toString().contains("Private follow-up") } == count)
    println("PASS: private Live history restored once after unlock; public turns remain separately replayable")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; lockReplay.close() }

  val replacementHistory = StatusFixture(history = { _, _, _ -> JSONObject().put("reply", "Secret task detail") })
  try {
    input("replacement-public", "A public previous question")
    input("replacement-private", "Read the private report")
    tool("replacement-tool", "replacement-private", "history", "", JSONObject().put("scope", "task").put("taskId", "12"))
    input("replacement-followup", "A private previous question")
    org.agentos.agent.home.ScreenState.isUsable = false
    replacementHistory.talk.refreshLock()
    replacementHistory.talk.failHandoff("PROVIDER_REJECTED")
    replacementHistory.talk.begin(null)
    replacementHistory.talk.connect(replacementHistory.talk.snapshot!!.sessionId)
    AudioClient.latest.listener.connected()
    val restored = AudioClient.latest.calls.single { it.method == "audio.session.open" }.params.getJSONArray("history")
    check(restored.length() == 1 && restored.getJSONObject(0).getString("text") == "A public previous question")
    check(!restored.getJSONObject(0).getBoolean("privateData"))
    println("PASS: locked replacement opens with public Live turns only")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; replacementHistory.close() }

  val withheld = StatusFixture()
  try {
    withheld.submit("withheld-a"); withheld.talk.step("observe")
    withheld.states["t-1"] = terminalResult("Withheld private status result")
    tool("withheld-status", "withheld-a", "status", "")
    val reply = statusReply("withheld-status")!!
    AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", reply.id).put("ok", true).put("result", JSONObject()).toString())
    org.agentos.agent.home.ScreenState.isUsable = false; withheld.talk.refreshLock()
    event(JSONObject().put("kind", "PrivateToolResult").put("callId", "withheld-status").put("sent", false))
    check(results().last().params.getString("text") == LiveTalk.LOCKED_NOTICE)
    ack()
    org.agentos.agent.home.ScreenState.isUsable = true; withheld.talk.refreshLock(); withheld.talk.step("observe")
    check(results().last().params.getString("text") == "Withheld private status result")
    println("PASS: IPC acceptance without private provider delivery never marks result reported")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; withheld.close() }

  val archived = StatusFixture()
  try {
    archived.submit("archive-a"); archived.talk.step("observe")
    archived.states["t-1"] = terminalResult("First completed task")
    tool("archive-status", "archive-a", "status", "")
    val reply = statusReply("archive-status")!!
    AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", reply.id).put("ok", true).put("result", JSONObject()).toString())
    event(JSONObject().put("kind", "PrivateToolResult").put("callId", "archive-status").put("sent", true))
    archived.submit("archive-b"); archived.talk.step("observe")
    tool("archive-old", "archive-b", "status", "", JSONObject().put("taskId", "t-1"))
    check(statusReply("archive-old")!!.params.getString("result").contains("First completed task"))
    event(JSONObject().put("kind", "Standby").put("state", "cold_standby"))
    event(JSONObject().put("kind", "Mic").put("muted", false))
    check(AudioClient.latest.calls.last { it.method == "audio.live.context" }.params.optString("text").contains("t-1: completed"))
    println("PASS: completed task archived for scoped status and restored after cold wake")
  } finally { archived.close() }

  println("PASS LiveTalkStatusTest: status replies follow the connection, count as reported only when accepted, and carry whole results")
}
