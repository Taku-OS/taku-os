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
private fun tool(id: String, item: String, action: String, text: String, args: JSONObject = JSONObject()) =
  event(JSONObject().put("kind", "Tool").put("callId", id).put("itemId", item).put("action", action).put("text", text).put("args", args.toString()))
private fun status(id: String, state: String = "running", progress: String = "Searching coffee shops", pendingKey: String? = null) =
  JSONObject().put("taskId", id).put("turnId", "turn-$id").put("state", state).apply { pendingKey?.let { put("pendingKey", it) } }
    .put("terminal", state == "completed").put("needsUser", state == "needs_user").put("progress", progress)
    .put("reply", if (state == "completed") "Found three coffee shops" else "")
private fun results() = AudioClient.latest.calls.filter { it.method == "audio.live.result" }
private class StatusFixture(profile: String = "moss-live", allowLockedRead: Boolean = false) {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val states = mutableMapOf<String, JSONObject>()
  val talk = LiveTalk(Context(), scope, delivery, {}, {}, allowLockedRead = { allowLockedRead })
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

/** The status of every tracked task at once (the summary path; a tool status without taskId names the latest task). */
private fun LiveTalk.statusAll(callId: String) {
  val method = javaClass.declaredMethods.single { it.name == "handleLiveStatusTool" }
  method.apply { isAccessible = true }.invoke(this, session(), callId, null)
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
    fresh.talk.step("observe")
    check(results().isEmpty()) { "announced while waiting for the provider's confirmation" }
    event(JSONObject().put("kind", "ToolDelivered").put("callId", "fresh-status"))
    fresh.talk.step("observe")
    check(results().isEmpty()) { "announced again after the provider confirmed the status reply" }
    println("PASS: current-connection status returns the fresh result; once the provider confirms it, it is not announced again")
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

  // A lock during a refresh must be rechecked before the result leaves Home.
  for (allowed in listOf(false, true)) {
    val locked = StatusFixture(allowLockedRead = allowed)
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
      val result = JSONObject(statusReply("locked-status")!!.params.getString("result"))
      check(result.getString("message").contains("Private result after unlocking") == allowed)
      if (!allowed) check(result.getString("code") == "UNLOCK_REQUIRED")
      println("PASS: lock during a status refresh, locked-read opt-in=$allowed")
    } finally { org.agentos.agent.home.ScreenState.isUsable = true; locked.close() }
  }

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
  // R10-M1: engine IPC "ok" only means queued. A mute/resume before the provider confirms releases the
  // held result, whether the ok came before the mute, after the resume, or the reply was refused.
  for (timing in listOf("ok-before-mute", "ok-after-resume", "refused-after-resume")) {
    val f = StatusFixture()
    try {
      f.submit("a"); f.talk.step("observe")
      f.states["t-1"] = terminalResult("Completion before provider delivery")
      tool("status-$timing", "a", "status", "")
      val reply = statusReply("status-$timing")!!
      fun ipc(ok: Boolean) = AudioClient.latest.listener.event(JSONObject().put("type", "response")
        .put("id", reply.id).put("ok", ok).put("result", JSONObject())
        .put("error", JSONObject().put("code", "SESSION_CHANGED")).toString())
      if (timing == "ok-before-mute") ipc(true)
      f.talk.setMuted(true)
      event(JSONObject().put("kind", "Mic").put("muted", true))
      f.talk.setMuted(false)
      event(JSONObject().put("kind", "Mic").put("muted", false))
      if (timing != "ok-before-mute") ipc(timing == "ok-after-resume")
      repeat(2) { f.talk.step("observe"); f.talk.step("observeBackground") }
      check(results().size == 1 && results().single().params.getString("text") == "Completion before provider delivery") {
        "$timing: completion offers ${results().size}" }
      println("PASS R10-M1: status reply with $timing, then mute/resume before provider confirmation: completion announced once")
    } finally { f.close() }
  }
  // A task whose delivery receipt is still unknown when the next request moves it to the background
  // keeps being reconciled read-only there: once accepted it is followed to its result; a request found
  // not sent ends; one still unknown stays tracked. It is never sent a second time.
  for (outcome in listOf("accepted", "notSent", "unknown")) {
    val f = StatusFixture()
    try {
      var lookup = LiveReceipt("deliveryUnknown")
      f.delivery.onSubmit = {
        if (f.delivery.submitted.size == 1) LiveReceipt("deliveryUnknown")
        else { val id = "t-${f.delivery.submitted.size}"; f.states[id] = status(id); LiveReceipt("accepted", id) }
      }
      f.delivery.onReconcile = { request -> if (request.callId == "submit-a") lookup else LiveReceipt("notSent") }
      f.submit("a"); f.talk.step("observe")
      f.submit("b"); f.talk.step("observe")
      val background = f.talk.session().field("background") as Collection<*>
      check(f.delivery.submitted.size == 2 && background.size == 1) { "A did not move to the background" }
      f.talk.step("observeBackground")
      val before = f.delivery.reconciled.count { it.callId == "submit-a" }
      lookup = when (outcome) {
        "accepted" -> LiveReceipt("accepted", "t-a")
        "notSent" -> LiveReceipt("notSent", code = "THREAD_BUSY")
        else -> LiveReceipt("deliveryUnknown")
      }
      f.states["t-a"] = status("t-a", "completed").put("reply", "Result of the first request")
      repeat(2) { f.talk.step("observeBackground") }
      check(f.delivery.submitted.size == 2) { "$outcome: an unknown delivery was sent again" }
      check(f.delivery.reconciled.count { it.callId == "submit-a" } > before) { "$outcome: the background receipt was not reconciled" }
      val announced = results().map { it.params.getString("text") }
      when (outcome) {
        "accepted" -> {
          check(announced == listOf("Result of the first request")) { "accepted: background result not announced: $announced" }
          check(f.talk.snapshot!!.tasks.any { it.taskId == "t-a" && it.state == "completed" }) { "accepted: ${f.talk.snapshot!!.tasks}" }
        }
        "notSent" -> check(background.isEmpty() && announced.isEmpty()) { "notSent: A still occupies a task slot" }
        else -> {
          check(background.size == 1 && announced.isEmpty()) { "unknown: A left tracking" }
          check(f.talk.snapshot!!.tasks.any { it.taskId == null && it.state == "deliveryUnknown" }) { "unknown: ${f.talk.snapshot!!.tasks}" }
        }
      }
      println("PASS R3-M1: a background task with an unknown receipt that is later $outcome is reconciled, never resent")
    } finally { f.close() }
  }

  // A status of several tasks shortens each result; a shortened result is not counted as reported when
  // the provider confirms the reply, and is still announced in full afterwards.
  val multi = StatusFixture()
  try {
    multi.submit("a"); multi.talk.step("observe")
    multi.submit("b"); multi.talk.step("observe")
    val first = "First task detail. ".repeat(64) + "END_ONE"
    val second = "Second task detail. ".repeat(60) + "END_TWO"
    check(first.length in 601..2400 && second.length in 601..2400)
    multi.states["t-1"] = status("t-1", "completed").put("reply", first)
    multi.states["t-2"] = status("t-2", "completed").put("reply", second)
    multi.talk.statusAll("multi-status")
    val reply = statusReply("multi-status")!!.params.getString("result")
    check(reply.contains(first.take(600)) && reply.contains(second.take(600))) { "multi-task status lost a summary: $reply" }
    check(!reply.contains("END_ONE") && !reply.contains("END_TWO") && reply.contains("shortened")) { "results were not shortened: $reply" }
    event(JSONObject().put("kind", "ToolDelivered").put("callId", "multi-status"))
    repeat(2) {
      multi.talk.step("observe"); multi.talk.step("observeBackground")
      if (results().size > it) ack()
    }
    val announced = results().map { it.params.getString("text") }
    check(announced == listOf(second, first)) { "shortened results were marked reported: ${announced.map { it.takeLast(7) }}" }
    println("PASS R3-M2: a multi-task status with long results leaves both unreported, and both are announced in full")
  } finally { multi.close() }

  // Results that fit their per-task share but fall past the reply's overall limit are not reported either.
  val many = StatusFixture()
  try {
    val ids = (1..6).map { "t-$it" }
    ids.forEachIndexed { index, _ -> many.submit("m$index"); many.talk.step("observe") }
    check(many.delivery.submitted.size == 6)
    val bodies = ids.associateWith { id -> "x".repeat(580) + "END_$id" }
    for (id in ids) many.states[id] = status(id, "completed").put("reply", bodies.getValue(id))
    many.talk.statusAll("many-status")
    val reply = statusReply("many-status")!!.params.getString("result")
    val whole = ids.filter { reply.contains("END_$it") }
    check(whole.isNotEmpty() && whole.size < ids.size) { "fixture does not reach the overall limit: $whole" }
    event(JSONObject().put("kind", "ToolDelivered").put("callId", "many-status"))
    repeat(ids.size) {
      many.talk.step("observe"); many.talk.step("observeBackground")
      if (results().size > it) ack()
    }
    val announced = results().map { it.params.getString("text").substringAfter("END_") }.sorted()
    check(announced == (ids - whole.toSet()).sorted()) { "announced $announced; whole in reply $whole" }
    println("PASS R3-M2: results cut by the status reply's overall limit (${ids.size - whole.size} of ${ids.size}) stay unreported and are announced")
  } finally { many.close() }

  // R8-m2: the engine retires the provider connection (its own reconnect, or cold standby) after it accepted
  // a status reply but before the provider confirmed it. The call died with the connection, so the held
  // result is released at once, not after the 10 s confirmation window, and announced exactly once.
  for (retire in listOf("reconnect", "cold standby")) {
    val retired = StatusFixture()
    try {
      retired.submit("a"); retired.talk.step("observe")
      retired.states["t-1"] = terminalResult("Result held by a dead call")
      tool("retired-status", "a", "status", "")
      val reply = statusReply("retired-status")!!
      check(reply.params.getString("result").contains("Result held by a dead call"))
      AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", reply.id).put("ok", true).put("result", JSONObject()).toString())
      retired.talk.step("observe")
      check(results().isEmpty()) { "$retire: announced while the reply was still unconfirmed" }
      if (retire == "reconnect") {
        event(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
        check(results().isEmpty()) { "$retire: announced into a connection being rebuilt" }
        event(JSONObject().put("kind", "Connection").put("phase", "connected"))
      } else {
        event(JSONObject().put("kind", "Standby").put("state", "cold_standby").put("reason", "quiet"))
        event(JSONObject().put("kind", "Standby").put("state", "active").put("reason", "manual"))
        retired.talk.step("observe")
      }
      check(results().singleOrNull()?.params?.getString("text") == "Result held by a dead call") {
        "$retire: the released result was not announced right away: ${results().size}" }
      // A late confirmation of the dead call never counts, and nothing is announced twice.
      event(JSONObject().put("kind", "ToolDelivered").put("callId", "retired-status"))
      ack()
      repeat(2) { retired.talk.step("observe"); retired.talk.step("observeBackground") }
      check(results().size == 1 && retired.talk.snapshot!!.task!!.state == "completed") { "$retire: announced ${results().size} times" }
      println("PASS R8-m2 ($retire): a status result the dead connection never confirmed is announced at once after it is retired, exactly once")
    } finally { retired.close() }
  }

  // R8-m2: a status refresh still reading when the engine reconnects replies to nothing; the result is
  // announced the ordinary way instead. Neither the task nor the conversation's generation changes.
  val inFlight = StatusFixture()
  try {
    inFlight.submit("a"); inFlight.talk.step("observe")
    val pending = CompletableDeferred<JSONObject>()
    var nextRead = true
    inFlight.delivery.onTask = { _, _, id -> if (nextRead) { nextRead = false; pending.await() } else inFlight.states.getValue(id) }
    val generation = inFlight.talk.snapshot!!.generation
    tool("inflight-status", "a", "status", "")
    event(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
    event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    check(inFlight.talk.snapshot!!.generation == generation) { "an engine reconnect is not a new Live Talk generation" }
    inFlight.states["t-1"] = terminalResult("Result after the reconnect")
    pending.complete(inFlight.states.getValue("t-1"))
    check(statusReply("inflight-status") == null) { "a status reply was sent for a call of the retired connection" }
    repeat(2) { inFlight.talk.step("observe"); inFlight.talk.step("observeBackground") }
    check(results().single().params.getString("text") == "Result after the reconnect") { "result not announced: ${results().size}" }
    println("PASS R8-m2: a status refresh across an engine reconnect sends nothing to the old call; the result is announced once")
  } finally { inFlight.close() }

  println("PASS LiveTalkStatusTest: status replies follow the connection, count as reported only when accepted, and carry whole results")
}
