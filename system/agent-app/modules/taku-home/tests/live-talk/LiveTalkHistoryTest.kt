// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

// CON-510: Live Talk restores the conversation's recent turns without delaying the connection, keeps
// finished tasks findable, answers `history` queries in pages, and does all of it locked or not;
// only actions on the phone still wait for unlocking.

private fun Any.historyField(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private suspend fun LiveTalk.observe() = suspendCoroutine<Any?> { continuation ->
  try {
    val method = javaClass.declaredMethods.single { it.name == "observe" && it.parameterCount == 2 }
    val result = method.apply { isAccessible = true }.invoke(this, historyField("session"), continuation)
    if (result !== COROUTINE_SUSPENDED) continuation.resume(result)
  } catch (failure: java.lang.reflect.InvocationTargetException) { continuation.resumeWithException(failure.targetException) }
}
private fun historyEvent(value: JSONObject) {
  AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
    .put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())
}
private fun input(id: String, text: String) = historyEvent(JSONObject().put("kind", "Input").put("itemId", id).put("text", text).put("final", true))
private fun tool(id: String, item: String, action: String, args: JSONObject = JSONObject(), text: String = "", userInput: String = item) =
  historyEvent(JSONObject().put("kind", "Tool").put("callId", id).put("itemId", item).put("action", action).put("text", text).put("args", args.toString())
    .put(LiveTalk.USER_INPUT_ID, userInput))
private fun reply(call: String): JSONObject = JSONObject(AudioClient.latest.calls.last {
  it.method == "audio.live.tool" && it.params.optString("callId") == call
}.params.getString("result"))
private fun contexts() = AudioClient.latest.calls.filter { it.method == "audio.live.context" }.map { it.params.getString("text") }
private fun ready() = historyEvent(JSONObject().put("kind", "Mic").put("muted", false))

private fun turn(id: String, user: String, answer: String) = JSONObject().put("id", id).put("state", "completed").put("items", JSONArray()
  .put(JSONObject().put("type", "userMessage").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", user))))
  .put(JSONObject().put("type", "commandExecution").put("id", "$id-cmd").put("command", "search restaurants"))
  .put(JSONObject().put("type", "agentMessage").put("id", "$id-a").put("text", answer)))
private fun sessionOf(thread: String, vararg turns: JSONObject) =
  JSONObject().put("thread", JSONObject().put("id", thread).put("turns", JSONArray(turns.toList()))).put("historyComplete", true)

private class HistoryFixture(val thread: String? = "chat-1", preload: Boolean = true, val provider: String = "moss-live",
  var allowLockedRead: Boolean = true) {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {}, allowLockedRead = { allowLockedRead })
  init { delivery.lockedReads = { allowLockedRead } }
  lateinit var open: JSONObject
  init {
    org.agentos.agent.home.ScreenState.isUsable = true
    delivery.onGateway = { method, args ->
      when (method) {
        "readSession" -> sessionOf(args.getString("threadId"), turn("t1", "Book dinner for two", "Booked Luigi's at 7pm"))
        else -> JSONObject()
      }
    }
    if (!preload) delivery.preloadGate = CompletableDeferred()
    talk.begin(thread)
    connect()
  }
  fun connect() {
    talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val call = client.calls.last { it.method == "audio.session.open" }
    open = call.params
    client.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", provider)).toString())
    ready()
  }
  fun close() { talk.close(); scope.cancel() }
}

fun main() = runBlocking {
  // 1. A preload finished before the open goes into the engine session's history.
  HistoryFixture().run {
    try {
      val history = open.getJSONArray("history")
      check(history.length() == 2 && history.getJSONObject(0).getString("text") == "Book dinner for two" &&
        history.getJSONObject(1).getString("role") == "model" && history.getJSONObject(1).getString("text") == "Booked Luigi's at 7pm") { "$history" }
      check(contexts().none { it.startsWith("Earlier conversation") }) { "preload in the open is not sent twice: ${contexts()}" }
      println("PASS preload before open: the open's history carries the chat's recent turns, not raw tool logs")
    } finally { close() }
  }

  // 2. A slow preload never holds the connection back; it reaches the model as silent context once
  //    read, and again after an engine reconnect (a fresh provider session), locked or not.
  HistoryFixture(preload = false).run {
    try {
      check(open.getJSONArray("history").length() == 0 && talk.snapshot!!.lifecycle == "active") { "open waited for the preload: $open" }
      check(contexts().none { it.startsWith("Earlier conversation") })
      delivery.preloadGate!!.complete(Unit)
      check(contexts().single { it.startsWith("Earlier conversation") }.contains("User: Book dinner for two\nAssistant: Booked Luigi's at 7pm")) { "${contexts()}" }
      println("PASS late preload: open is not delayed; the turns arrive as silent context")

      allowLockedRead = true
      org.agentos.agent.home.ScreenState.isUsable = false
      talk.refreshLock()
      historyEvent(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
      ready()
      check(contexts().count { it.startsWith("Earlier conversation") } == 2) { "the reconnect did not restore the conversation: ${contexts()}" }
      println("PASS engine reconnect while locked: the earlier conversation is restored again")
    } finally { org.agentos.agent.home.ScreenState.isUsable = true; close() }
  }

  // 3. Engine close ends the call (`closed`, `call_interrupted`) and persists the call record; a new call reads session history.
  HistoryFixture().run {
    try {
      input("u1", "What time is dinner?")
      AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
        .put("sessionId", "engine").put("kind", "Closed").put("reason", "ENGINE_UNAVAILABLE")).toString())
      check(talk.snapshot!!.lifecycle == "closed" && talk.snapshot!!.endReason == "call_interrupted") { "${talk.snapshot}" }
      check(delivery.savedCalls.size == 1 && delivery.savedCalls.single().getString("endReason") == "call_interrupted")
      talk.begin(thread); connect()
      val texts = (0 until open.getJSONArray("history").length()).map { open.getJSONArray("history").getJSONObject(it).getString("text") }
      check(texts == listOf("Book dinner for two", "Booked Luigi's at 7pm")) { "$texts" }
      println("PASS engine close + new call: interrupted call saved once; fresh call reloads chat history")
    } finally { close() }
  }

  // 4. A reported task leaves tracking but `status` still finds it, and the next connection is told its id.
  HistoryFixture().run {
    try {
      val states = mutableMapOf<String, JSONObject>()
      delivery.onSubmit = { val id = "t-${delivery.submitted.size}"; states[id] = JSONObject().put("taskId", id).put("turnId", "turn-$id")
        .put("state", "running").put("terminal", false); LiveReceipt("accepted", id) }
      delivery.onTask = { _, _, id -> states.getValue(id) }
      input("u1", "Find coffee"); tool("s1", "u1", "submit", text = "Find coffee shops nearby")
      talk.observe()
      states["t-1"] = JSONObject().put("taskId", "t-1").put("turnId", "turn-t-1").put("state", "completed").put("terminal", true).put("reply", "Three quiet coffee shops")
      talk.observe()
      val offer = AudioClient.latest.calls.last { it.method == "audio.live.result" }.params.getString("offerId")
      historyEvent(JSONObject().put("kind", "TaskResult").put("offerId", offer).put("sent", true))
      input("u2", "Now find a bookshop"); tool("s2", "u2", "submit", text = "Find a bookshop nearby")
      talk.observe()
      check(talk.snapshot!!.tasks.none { it.taskId == "t-1" }) { "a reported task stays out of the tracked list" }
      input("u3", "What was that coffee result?"); tool("st", "u3", "status", JSONObject().put("taskId", "t-1"))
      check(reply("st").getString("message").contains("Three quiet coffee shops")) { "${reply("st")}" }
      tool("st-all", "u3", "status")
      check(reply("st-all").getString("message").contains("Earlier reported tasks") && reply("st-all").getString("message").contains("t-1")) { "${reply("st-all")}" }
      historyEvent(JSONObject().put("kind", "Connection").put("phase", "reconnecting")); ready()
      check(contexts().last().contains("t-1: completed") && contexts().last().contains("t-2: running")) { "${contexts()}" }
      println("PASS completed tasks: status finds a reported task by id; a reconnected connection learns the task ids")
    } finally { close() }
  }

  // 5. history: only this Live Talk's conversations and their tasks; the current conversation in pages,
  //    and one task's full result and steps.
  HistoryFixture().run {
    try {
      val long = (1..30).map { turn("t$it", "Question $it " + "x".repeat(300), "Answer $it") }.toTypedArray()
      val ownerOf = mapOf("66" to "chat-9", "77" to "chat-1", "55" to "chat-1", "99" to "thread-1")
      delivery.onGateway = { method, args ->
        when (method) {
          "listThreads" -> JSONObject().put("data", JSONArray().put(JSONObject().put("id", "chat-2").put("name", "Trip to Kyoto")
            .put("lastReplyText", "Itinerary ready").put("secretInternal", "x")))
          "readSession" -> when (val id = args.getString("threadId")) {
            "chat-9" -> sessionOf("chat-9", turn("turn-66", "Plan the trip", "Here is the plan"))
            "thread-1" -> sessionOf("thread-1", turn("turn-99", "Find a bookshop", "Two bookshops nearby"))
            else -> sessionOf(id, *long, turn("turn-77", "Plan the trip", "Here is the plan"))
          }
          "readTaskDetail" -> args.getString("taskId").let { id ->
            // The gateway projects the steps (`readTaskDetail live:true`); Live passes them through as given.
            JSONObject().put("taskId", id).put("state", "completed").put("threadId", ownerOf[id]).put("turnId", "turn-$id")
              .put("resultAvailable", true).put("reply", "Full report " + "y".repeat(3000) + " END")
              .put("steps", JSONArray().put(JSONObject().put("type", "mcpToolCall").put("text", "Using search restaurants")))
          }
          else -> JSONObject()
        }
      }
      input("u1", "What did we talk about in other chats?")
      for (scope in listOf("threads", "all")) {
        tool("h1-$scope", "u1", "history", JSONObject().put("scope", scope))
        check(reply("h1-$scope").getString("state") == "notSent") { "${reply("h1-$scope")}" }
      }
      tool("foreign-thread", "u1", "history", JSONObject().put("threadId", "chat-9"))
      check(reply("foreign-thread").getString("code") == "OUT_OF_SESSION") { "${reply("foreign-thread")}" }
      tool("foreign-task", "u1", "history", JSONObject().put("scope", "task").put("taskId", "66"))
      check(reply("foreign-task").getString("state") == "notSent" && reply("foreign-task").getString("code") == "OUT_OF_SESSION" &&
        !reply("foreign-task").has("page")) { "${reply("foreign-task")}" }
      check(delivery.gatewayReads.none { (method, args) -> method == "listThreads" || method == "readSession" && args.optString("threadId") == "chat-9" })
      println("PASS P2 #3: history refuses other scopes, foreign threads (before any read) and tasks of other conversations (nothing returned)")

      // A task in the Live Talk's own conversation is readable even if another turn started it.
      tool("same-thread-task", "u1", "history", JSONObject().put("scope", "task").put("taskId", "55"))
      check(reply("same-thread-task").getString("state") == "history") { "${reply("same-thread-task")}" }

      tool("h2", "u1", "history", JSONObject().put("scope", "session").put("limit", 20))
      val first = reply("h2").getJSONObject("page")
      check(first.getBoolean("hasMore") && first.getString("content").startsWith("{\"threadId\":\"chat-1\"")) { "$first" }
      check(first.getString("content").indexOf("Question 30") in 0 until first.getString("content").indexOf("Question 29")) { "newest turn first" }
      var text = first.getString("content"); var cursor = first.getString("nextCursor"); var pages = 1
      while (true) {
        tool("h2-$pages", "u1", "history", JSONObject().put("cursor", cursor))
        val page = reply("h2-$pages").getJSONObject("page"); pages++
        text += page.getString("content")
        if (!page.getBoolean("hasMore")) break
        cursor = page.getString("nextCursor")
      }
      val joined = JSONObject(text)
      check(pages > 1 && joined.getJSONArray("turns").length() == 20 && joined.getString("threadId") == "chat-1") { "pages=$pages" }
      check(!text.contains("search restaurants")) { "conversation pages carry messages, not tool logs" }
      check(AudioClient.latest.calls.filter { it.method == "audio.live.tool" }.all { it.params.getString("result").length <= 12_000 })

      delivery.onSubmit = { LiveReceipt("accepted", "77") }
      tool("own-task", "u1", "submit", text = "Plan the trip")
      input("u2", "Read the report")
      tool("h3", "u2", "history", JSONObject().put("scope", "task").put("taskId", "77"))
      var task = reply("h3").getJSONObject("page").getString("content"); var next = reply("h3").getJSONObject("page")
      var n = 0
      while (next.getBoolean("hasMore")) {
        tool("h3-${++n}", "u2", "history", JSONObject().put("cursor", next.getString("nextCursor")))
        next = reply("h3-$n").getJSONObject("page"); task += next.getString("content")
      }
      val detail = JSONObject(task)
      check(detail.getString("reply").endsWith(" END") && detail.getJSONArray("steps").toString().contains("search restaurants")) { detail.toString().take(400) }
      println("PASS history: paged conversation (newest first), and a task's full result with its steps")

      // A conversation the Live Talk created for a parallel task, and the tasks in it, are readable too.
      delivery.onSubmit = { LiveReceipt("accepted", "99") }
      input("u3", "Also find a bookshop")
      tool("parallel", "u3", "submit", text = "Find a bookshop nearby")
      check(delivery.submitted.last().threadId == "thread-1") { "${delivery.submitted.last()}" }
      tool("h6", "u3", "history", JSONObject().put("threadId", "thread-1"))
      check(reply("h6").getJSONObject("page").getString("content").contains("Two bookshops nearby")) { "${reply("h6")}" }
      tool("h7", "u3", "history", JSONObject().put("scope", "task").put("taskId", "99"))
      check(reply("h7").getString("state") == "history") { "${reply("h7")}" }
      println("PASS history: a conversation this Live Talk created for a task, and its task, are readable")

      tool("h4", "u3", "history", JSONObject().put("cursor", "unknown:0"))
      check(reply("h4").getString("code") == "HISTORY_CURSOR_EXPIRED")
      tool("h5", "u3", "history", JSONObject().put("scope", "task"))
      check(reply("h5").getString("state") == "notSent")
      println("PASS history: an expired cursor and a task query without taskId are refused clearly")
    } finally { close() }
  }

  // 6. Locked history is withheld when the user turned locked reads off. Phone actions still need unlocking.
  HistoryFixture(allowLockedRead = false).run {
    try {
      delivery.onGateway = { method, args -> if (method == "readSession") sessionOf(args.getString("threadId"), turn("t1", "Hi", "Hello")) else JSONObject() }
      org.agentos.agent.home.ScreenState.isUsable = false
      talk.refreshLock()
      input("u1", "What did I ask before?")
      tool("blocked-history", "u1", "history", JSONObject().put("scope", "session").put("threadId", "another-chat"))
      check(reply("blocked-history").getString("code") == "UNLOCK_REQUIRED" && !reply("blocked-history").has("page"))
      allowLockedRead = true
      tool("lh", "u1", "history")
      check(reply("lh").getString("state") == "history" && reply("lh").getJSONObject("page").getString("content").contains("Hello")) { "${reply("lh")}" }
      tool("ls", "u1", "submit", text = "Call mom")
      check(reply("ls").getString("code") == "UNLOCK_REQUIRED" && delivery.submitted.isEmpty())
      tool("lc", "u1", "confirm", JSONObject().put("optionIndex", 0))
      check(reply("lc").getString("code") == "UNLOCK_REQUIRED")
      println("PASS locked: history is read; submit and confirm still require unlocking")
    } finally { org.agentos.agent.home.ScreenState.isUsable = true; close() }
  }

  // 6b. Locked reads on (the default), but the gateway itself withholds Live history while locked:
  //     the model hears only the content-free unlock notice.
  HistoryFixture().run {
    try {
      delivery.onGateway = { _, _ -> throw GatewayException("UNLOCK_REQUIRED", "Unlock to read") }
      org.agentos.agent.home.ScreenState.isUsable = false
      talk.refreshLock()
      input("u1", "What did I ask before?")
      tool("gw-locked", "u1", "history")
      check(reply("gw-locked").getString("code") == "UNLOCK_REQUIRED" && !reply("gw-locked").has("page")) { "${reply("gw-locked")}" }
      check(talk.snapshot!!.open && talk.snapshot!!.error == null)
      println("PASS locked: a gateway UNLOCK_REQUIRED for history becomes the content-free unlock notice")
    } finally { org.agentos.agent.home.ScreenState.isUsable = true; close() }
  }

  // 7. A late preload is held while locked with locked reads off and sent after unlock.
  // Only MOSS-Live hears the task list; a closed session gets nothing.
  for (provider in listOf("gemini-live", "fal-grok")) {
    HistoryFixture(preload = false, provider = provider, allowLockedRead = false).run {
      try {
        val states = mutableMapOf<String, JSONObject>()
        delivery.onSubmit = { val id = "t-${delivery.submitted.size}"; states[id] = JSONObject().put("taskId", id).put("turnId", "turn-$id")
          .put("state", "running").put("terminal", false); LiveReceipt("accepted", id) }
        delivery.onTask = { _, _, id -> states.getValue(id) }
        input("u1", "Find coffee"); tool("s1", "u1", "submit", text = "Find coffee shops nearby")
        talk.observe()
        org.agentos.agent.home.ScreenState.isUsable = false
        talk.refreshLock()
        check(open.getJSONArray("history").length() == 0) { "open waited for the preload" }
        delivery.preloadGate!!.complete(Unit)
        check(contexts().none { it.startsWith("Earlier conversation") })
        org.agentos.agent.home.ScreenState.isUsable = true
        talk.refreshLock()
        check(contexts().single { it.startsWith("Earlier conversation") }.contains("User: Book dinner for two\nAssistant: Booked Luigi's at 7pm")) {
          "$provider: ${contexts()}" }
        // Spec B 2.7: all 3 providers share status/history tools, so delegated task context reaches them too.
        check(contexts().any { it.startsWith("Delegated Taku Agent tasks") }) { "$provider missing delegated task context: ${contexts()}" }
        println("PASS CON509-M2 $provider: a late preload is withheld while locked and reaches the open connection after unlock")
      } finally { org.agentos.agent.home.ScreenState.isUsable = true; close() }
    }
    HistoryFixture(preload = false, provider = provider).run {
      try {
        val before = contexts().size
        talk.close()
        delivery.preloadGate!!.complete(Unit)
        check(contexts().size == before) { "a preload that finished after close reached the engine: ${contexts()}" }
        println("PASS CON509-M2 $provider: a preload finishing after close is dropped")
      } finally { close() }
    }
  }

  // 8. R8-m3: a projection longer than the snapshot limit is never presented as complete JSON.
  run {
    val limit = LiveHistoryContext.MAX_SNAPSHOT_CHARS
    fun lastPage(context: LiveHistoryContext, first: JSONObject): JSONObject {
      var page = first
      while (page.getBoolean("hasMore")) page = context.page(page.getString("nextCursor"))
      return page
    }
    // Exactly at the limit: whole, not truncated.
    val exact = LiveHistoryContext()
    val whole = lastPage(exact, exact.start("a".repeat(limit)))
    check(!whole.getBoolean("truncated") && !whole.has("fullLength") && whole.getInt("totalLength") == limit) { "at the limit: $whole" }
    // Over the limit with an emoji across the cut: the kept text ends before the pair and says truncated.
    val over = LiveHistoryContext()
    val source = "a".repeat(limit - 1) + "😀" + "tail"
    val first = over.start(source)
    check(first.getBoolean("truncated") && first.getInt("fullLength") == source.length && first.getInt("totalLength") == limit - 1) { "over: ${first.toString().take(200)}" }
    var joined = first.getString("content"); var page = first
    while (page.getBoolean("hasMore")) { page = over.page(page.getString("nextCursor")); joined += page.getString("content") }
    check(page.getBoolean("truncated") && joined.length == limit - 1 && !Character.isHighSurrogate(joined.last())) { "kept text: ${joined.length}" }
    println("PASS R8-m3: a history at the limit is whole; one over it keeps a clean prefix and every page says truncated with the full length")
  }
  HistoryFixture().run {
    try {
      // A task result near TaskDetails' 1 MiB bound, in Chinese: its projection is over the snapshot limit.
      val body = "结果段落".repeat(300_000) + " END"
      delivery.onGateway = { method, _ ->
        if (method == "readTaskDetail") JSONObject().put("taskId", "88").put("threadId", "chat-1").put("state", "completed").put("resultAvailable", true).put("reply", body)
        else JSONObject()
      }
      delivery.onSubmit = { LiveReceipt("accepted", "88") }
      input("task-owner", "Write a big report")
      tool("own-big", "task-owner", "submit", text = "Write a big report")
      input("u1", "Read me the whole report")
      tool("big", "u1", "history", JSONObject().put("scope", "task").put("taskId", "88"))
      val first = reply("big")
      check(first.getJSONObject("page").getBoolean("truncated") && first.getString("message").contains("too large")) { first.toString().take(300) }
      val total = first.getJSONObject("page").getInt("totalLength")
      val token = first.getJSONObject("page").getString("nextCursor").substringBeforeLast(':')
      tool("big-last", "u1", "history", JSONObject().put("cursor", "$token:${total - 10}"))
      val last = reply("big-last")
      check(!last.getJSONObject("page").getBoolean("hasMore") && last.getJSONObject("page").getBoolean("truncated")) { "$last" }
      check(last.getString("code") == "HISTORY_TRUNCATED" && last.getString("message").contains("incomplete") &&
        last.getString("message") != "The history (JSON text), complete.") { "a cut history was called complete: $last" }
      check(AudioClient.latest.calls.filter { it.method == "audio.live.tool" }.all { it.params.getString("result").length <= 12_000 })
      println("PASS R8-m3: a task history over the limit is paged with truncated set, and its last page says incomplete (HISTORY_TRUNCATED), never complete")
    } finally { close() }
  }
}
