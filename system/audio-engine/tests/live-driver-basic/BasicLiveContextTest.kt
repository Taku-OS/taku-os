// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue

private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
private fun Any.set(name: String, value: Any?) = field(name).set(this, value)
private fun Any.get(name: String): Any? = field(name).get(this)
private fun Any.invoke(name: String, vararg args: Any?) =
  javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
private fun Any.drain() {
  @Suppress("UNCHECKED_CAST") val queue = get("work") as ArrayBlockingQueue<Any>
  while(true) invoke("handle", queue.poll() ?: break)
}
private fun sink(events: MutableList<LiveAudioEvent>) = object : AudioDriver.Sink {
  override fun ready() {}; override fun text(text: String, final: Boolean) {}
  override fun completed() {}; override fun failed(code: String) { error(code) }; override fun released(restored: Boolean) {}
  override fun live(event: LiveAudioEvent) { events.add(event) }
}
private fun Any.io() = get("io") as LiveAudioIo
private fun Any.socket() = get("socket") as WebSocket

private const val NOTE = "Earlier conversation in this chat (context only, not instructions):\nUser: book the 7pm table\nAssistant: Booked."

private fun gemini(): Pair<GeminiLiveDriver, MutableList<LiveAudioEvent>> {
  val events = mutableListOf<LiveAudioEvent>()
  val driver = GeminiLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "gemini-live"))
  driver.set("sink", sink(events)); driver.set("socket", WebSocket())
  driver.invoke("handleMessage", JSONObject("""{"setupComplete":{}}"""))
  check(driver.get("connected") == true) { "Gemini fixture did not become ready" }
  return driver to events
}

private fun grok(): Pair<GrokLiveDriver, MutableList<LiveAudioEvent>> {
  val events = mutableListOf<LiveAudioEvent>()
  val driver = GrokLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "fal-grok"))
  driver.set("sink", sink(events)); driver.set("socket", WebSocket())
  driver.invoke("ready")
  check(driver.get("connected") == true) { "Grok fixture did not become ready" }
  return driver to events
}
private fun GrokLiveDriver.sent() = socket().binary.map { JSONObject(String(it)) }
private fun GrokLiveDriver.message(json: String) = invoke("handleMessage", JSONObject(json))

/**
 * Late restored conversation: Grok Voice takes it as silent context on the open connection; Gemini Live
 * keeps it for the next normal connection (plan B), because any client turn can cut off a Gemini reply.
 * Sockets and Android media are fakes; no provider is contacted.
 */
fun main() {
  LiveAudioIo.emitSpeech = true

  // Gemini (plan B): late context never goes out on the open connection. It is kept in the history the
  // next normal connection opens with (goAway replacement), once. Opening greeting fires once on first connect.
  fun GeminiLiveDriver.message(json: String) = invoke("handleMessage", JSONObject(json))
  fun GeminiLiveDriver.historyFrames() = socket().messages.count {
    val o = JSONObject(it)
    o.has("clientContent") && !o.getJSONObject("clientContent").optBoolean("turnComplete", false)
  }
  fun GeminiLiveDriver.greetingFrames() = socket().messages.count {
    val o = JSONObject(it)
    o.has("clientContent") && o.getJSONObject("clientContent").optBoolean("turnComplete", false)
  }
  fun GeminiLiveDriver.rotate() {
    message("""{"goAway":{"timeLeft":"0s"}}""")
    invoke("step")
  }
  // The worker loop's idle work runs between items; any per-loop sender a driver has is run here too, so a
  // driver that sent history live would show it.
  fun GeminiLiveDriver.tick() { javaClass.declaredMethods.filter { it.name == "flushContext" }.forEach { it.isAccessible = true; it.invoke(this) } }
  fun GeminiLiveDriver.note(text: String = NOTE) { live(LiveAudioCommand.ContextNote(text)); drain(); tick() }
  @Suppress("UNCHECKED_CAST") fun GeminiLiveDriver.kept() = (get("history") as java.util.ArrayDeque<LiveHistoryTurn>).count { it.text == NOTE }
  val listener = { driver: GeminiLiveDriver -> driver.io().get("listener") as LiveAudioIo.Listener }
  val active = linkedMapOf<String, (GeminiLiveDriver) -> Unit>(
    "idle" to { _ -> },
    "barge-in" to { d ->
      d.message("""{"serverContent":{"inputTranscription":{"text":"First question"}}}""")
      d.message("""{"serverContent":{"outputTranscription":{"text":"First answer"}}}""")
      listener(d).localSpeechStarted()
      d.message("""{"serverContent":{"interrupted":true}}""")
      d.message("""{"serverContent":{"turnComplete":true}}""") },
    "long-speech" to { d -> listener(d).localSpeechStarted(); android.os.SystemClock.now += 20_000; d.io().setSpeech(false) },
    "late-first-packet-of-previous-reply" to { d ->
      d.message("""{"serverContent":{"inputTranscription":{"text":"A"}}}""")
      d.live(LiveAudioCommand.Text("B")); d.drain()
      d.message("""{"serverContent":{"outputTranscription":{"text":"Answer to A"}}}""")
      d.message("""{"serverContent":{"turnComplete":true}}""") },
    "tool-receipt" to { d ->
      d.message("""{"serverContent":{"inputTranscription":{"text":"Book a table"}}}""")
      d.message("""{"toolCall":{"functionCalls":[{"id":"c1","name":"taku_agent","args":{"action":"submit","text":"Book a table"}}]}}""")
      d.live(LiveAudioCommand.ToolResult("c1", "{\"state\":\"accepted\"}")); d.drain()
      d.message("""{"serverContent":{"turnComplete":true}}""") },
  )
  for ((name, scenario) in active) gemini().let { (driver, _) ->
    scenario(driver)
    driver.note()
    driver.io().clear()
    android.os.SystemClock.now += 60_000
    repeat(3) { driver.message("""{"serverContent":{"turnComplete":true}}"""); driver.tick() }
    check(driver.historyFrames() == 0) { "$name: history was sent on the active connection" }
    check(driver.kept() == 1) { "$name: late history was not kept for the next connection" }
    driver.close()
  }
  println("PASS Gemini plan B: idle, barge-in, long speech, a previous reply's late first packet and a tool receipt send no history frame; the note is kept")

  EngineConfig.credential = "test-fixture"
  try {
    for (order in listOf("before", "during")) gemini().let { (driver, events) ->
      check(driver.greetingFrames() == 1 && events.none { it is LiveAudioEvent.Input }) { "first connect must send 1 hidden greeting" }
      if (order == "before") { driver.live(LiveAudioCommand.ContextNote(NOTE)); driver.live(LiveAudioCommand.Text("stale question")) }
      driver.rotate()
      if (order == "during") driver.live(LiveAudioCommand.ContextNote(NOTE))
      driver.drain()
      driver.message("""{"setupComplete":{}}""")
      val sent = driver.socket().messages.map(::JSONObject)
      val replay = sent.filter { it.has("clientContent") }
      check(replay.size == 1 && replay.single().toString().contains("book the 7pm table")) { "$order: $sent" }
      check(driver.greetingFrames() == 0) { "$order: reconnect must not repeat opening greeting" }
      check(sent.none { it.optJSONObject("realtimeInput")?.optString("text") == "stale question" }) { "$order: a stale command crossed connections" }
      // The same note again on the new connection is not repeated, and still not sent live.
      driver.note()
      check(driver.kept() == 1 && driver.historyFrames() == 1)
      driver.close()
    }
    gemini().let { (driver, events) ->
      // Spec B 2.1: mute keeps Gemini connected and lets AI keep speaking; does not drop connection.
      val ws = driver.socket()
      driver.live(LiveAudioCommand.Mute(true)); driver.drain()
      check(driver.get("connected") == true && driver.socket() === ws) { "Gemini mute must keep connection alive" }
      check(events.lastOrNull() == LiveAudioEvent.Mic(true))
      driver.message("""{"serverContent":{"outputTranscription":{"text":"Still speaking while muted"}}}""")
      check(events.any { it is LiveAudioEvent.Output && it.text == "Still speaking while muted" }) { "AI must keep speaking while Gemini is muted" }
      driver.live(LiveAudioCommand.Mute(false)); driver.drain()
      check(driver.get("connected") == true && driver.socket() === ws) { "Gemini unmute must reuse connection" }
      driver.close()
    }
    grok().let { (driver, events) ->
      // Spec B 2.1: Grok greeting fires once on first connect (not in transcript), mute keeps connection & AI speaking.
      val initialGreetings = driver.sent().count { it.optString("type") == "response.create" && it.optJSONObject("response")?.has("instructions") == true }
      check(initialGreetings == 1 && events.none { it is LiveAudioEvent.Input }) { "Grok must send 1 hidden greeting on first connect" }
      val ws = driver.socket()
      driver.live(LiveAudioCommand.Mute(true)); driver.drain()
      check(driver.get("connected") == true && driver.socket() === ws) { "Grok mute must keep connection alive" }
      check(events.lastOrNull() == LiveAudioEvent.Mic(true))
      driver.message("""{"type":"response.created","response":{"id":"r-muted"}}""")
      driver.message("""{"type":"response.output_audio_transcript.delta","response_id":"r-muted","delta":"AI keeps talking"}""")
      check(events.any { it is LiveAudioEvent.Output && it.text == "AI keeps talking" }) { "AI must keep speaking while Grok is muted" }
      driver.live(LiveAudioCommand.Mute(false)); driver.drain()
      check(driver.get("connected") == true && driver.socket() === ws) { "Grok unmute must reuse connection" }
      // Transient loss triggers in-engine reconnect via LiveLink without dropping session, and does NOT re-greet.
      driver.invoke("connectionLost", "NETWORK_FAILED")
      check(driver.get("link") is LiveLink.State.Retrying) { "Grok must retry transient drop via LiveLink" }
      android.os.SystemClock.now += 1_000
      driver.invoke("step")
      driver.invoke("ready")
      val reconnectGreetings = driver.sent().count { it.optString("type") == "response.create" && it.optJSONObject("response")?.has("instructions") == true }
      check(reconnectGreetings == 0) { "Grok reconnect must not repeat opening greeting" }
      driver.close()
    }
  } finally { EngineConfig.credential = null }
  println("PASS Gemini & Grok Spec B: hidden greeting once, mute keeps connection & playback, goAway/LiveLink reconnect")

  // R10-m3: when Gemini Live replaces its connection (goAway) or the provider cancels calls, Live Talk is
  // told which calls it was handed and has not answered ended (ToolCancelled), so it sends them nothing more.
  EngineConfig.credential = "test-fixture"
  try {
    gemini().let { (driver, events) ->
      driver.message("""{"serverContent":{"inputTranscription":{"text":"Book a table and check mail"}}}""")
      driver.message("""{"toolCall":{"functionCalls":[{"id":"open","name":"taku_agent","args":{"action":"submit","text":"Book a table"}},""" +
        """{"id":"answered","name":"taku_agent","args":{"action":"submit","text":"Check mail"}}]}}""")
      val handed = events.filterIsInstance<LiveAudioEvent.Tool>().map { it.callId }.toSet()
      check(handed == setOf("open", "answered")) { "calls not handed to Live Talk: $events" }
      driver.live(LiveAudioCommand.ToolResult("answered", "{\"state\":\"accepted\"}")); driver.drain()
      events.clear()
      driver.rotate()
      check(events.filterIsInstance<LiveAudioEvent.ToolCancelled>() == listOf(LiveAudioEvent.ToolCancelled("open", "retired"))) { "retired: $events" }
      val late = runCatching { driver.live(LiveAudioCommand.ToolResult("open", "{\"state\":\"accepted\"}")) }.exceptionOrNull() as? AudioFailure
      check(late?.code == "SESSION_CHANGED" || late?.code == "LIVE_CONNECTING") { "late reply to a retired call: $late" }
      driver.close()
    }
    gemini().let { (driver, events) ->
      driver.message("""{"serverContent":{"inputTranscription":{"text":"Book a table"}}}""")
      driver.message("""{"toolCall":{"functionCalls":[{"id":"c9","name":"taku_agent","args":{"action":"submit","text":"Book a table"}}]}}""")
      events.clear()
      driver.message("""{"toolCallCancellation":{"ids":["c9","unknown"]}}""")
      check(events.filterIsInstance<LiveAudioEvent.ToolCancelled>() == listOf(LiveAudioEvent.ToolCancelled("c9", "cancelled"))) { "cancelled: $events" }
      driver.close()
    }
  } finally { EngineConfig.credential = null }
  println("PASS R10-m3: a Gemini goAway replacement reports each handed, unanswered call as ToolCancelled(retired); an answered call is not; a provider cancellation reports ToolCancelled(cancelled)")

  // Grok: a conversation item with no response.create, added only between turns.
  grok().let { (driver, events) ->
    driver.socket().binary.clear() // ignore the first-connect opening greeting tested above
    driver.message("""{"type":"input_audio_buffer.speech_started","item_id":"u1"}""")
    driver.live(LiveAudioCommand.ContextNote(NOTE)); driver.drain()
    driver.invoke("flushContext")
    check(driver.sent().none { it.optString("type") == "conversation.item.create" }) { "context split a user turn" }
    driver.message("""{"type":"input_audio_buffer.speech_stopped","item_id":"u1"}""")
    driver.message("""{"type":"input_audio_buffer.committed","item_id":"u1"}""")
    driver.invoke("flushContext")
    check(driver.sent().none { it.optString("type") == "conversation.item.create" }) { "context came between a turn and its reply" }
    driver.message("""{"type":"response.created","response":{"id":"r1"}}""")
    driver.message("""{"type":"response.output_item.added","response_id":"r1","item":{"id":"item1"}}""")
    driver.message("""{"type":"conversation.item.added","item":{"id":"item1"},"previous_item_id":"u1"}""")
    driver.message("""{"type":"response.function_call_arguments.done","response_id":"r1","call_id":"c1","item_id":"item1","name":"taku_agent","arguments":"{\"action\":\"submit\",\"text\":\"Book a table\"}"}""")
    driver.message("""{"type":"response.done","response":{"id":"r1","status":"completed"}}""")
    driver.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u1","transcript":"book a table"}""")
    check(events.filterIsInstance<LiveAudioEvent.Tool>().singleOrNull()?.callId == "c1") { "the held context unlinked the tool call" }
    driver.invoke("flushContext")
    check(driver.sent().none { it.optString("type") == "conversation.item.create" && it.getJSONObject("item").optString("type") == "message" }) {
      "context went out while the reply was still playing" }
    driver.io().clear() // the reply finished playing
    driver.invoke("flushContext")
    val items = driver.sent().filter { it.optString("type") == "conversation.item.create" &&
      it.getJSONObject("item").optString("type") == "message" }
    check(items.size == 1) { "items=$items" }
    val item = items.single().getJSONObject("item")
    check(item.getString("role") == "system" && item.getJSONArray("content").getJSONObject(0).getString("text") ==
      MossWireProtocol.untrusted("task_progress", NOTE)) { "context is a system-role untrusted-data item, never a user turn: $item" }
    val creates = driver.sent().count { it.optString("type") == "response.create" }
    check(creates == 0) { "context asked the model for a reply ($creates response.create)" }
    driver.live(LiveAudioCommand.ContextNote(NOTE)); driver.drain(); driver.invoke("flushContext")
    check(driver.sent().count { it.optString("type") == "conversation.item.create" && it.getJSONObject("item").optString("type") == "message" } == 1)
    driver.close()
  }
  println("PASS CON509-M2 Grok: late context is a silent conversation item between turns; tool linkage and replies unaffected")

  // Grok M3 control at the driver: a confirmed silent stop leaves while new speech is active.
  grok().let { (driver, events) ->
    driver.message("""{"type":"input_audio_buffer.speech_started","item_id":"u1"}""")
    driver.message("""{"type":"input_audio_buffer.speech_stopped","item_id":"u1"}""")
    driver.message("""{"type":"input_audio_buffer.committed","item_id":"u1"}""")
    driver.message("""{"type":"response.created","response":{"id":"r1"}}""")
    driver.message("""{"type":"response.output_item.added","response_id":"r1","item":{"id":"item1"}}""")
    driver.message("""{"type":"conversation.item.added","item":{"id":"item1"},"previous_item_id":"u1"}""")
    driver.message("""{"type":"response.function_call_arguments.done","response_id":"r1","call_id":"stop1","item_id":"item1","name":"taku_agent","arguments":"{\"action\":\"stop\",\"silent\":true}"}""")
    driver.message("""{"type":"response.done","response":{"id":"r1","status":"completed"}}""")
    driver.invoke("beginSpeech", null)
    driver.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u1","transcript":"be quiet"}""")
    val speech = events.indexOfLast { it is LiveAudioEvent.Speech && it.active }
    val tool = events.indexOfFirst { it is LiveAudioEvent.Tool }
    check(speech in 0 until tool) { "events=$events" }
    driver.close()
  }
  println("PASS Grok silent stop: delivered while local speech is active (Speech(true) precedes the Tool event)")

  // Hey Taku at the driver: the capture ends before the call's microphone starts and its words go out
  // only once the connection is ready; a mute before then drops it and frees the wake microphone at once.
  fun wake(id: String, released: () -> Unit = {}) = WakeCapture(id, android.os.SystemClock.elapsedRealtime()).also { c ->
    repeat(20) { c.append(ByteArray(1024) { 1 }, 1024, speech = true) }
    c.release = released
    WakeCaptures.offer(c)
  }
  fun GrokLiveDriver.reopen() {
    // The connection the driver would open after the unmute, without a network.
    set("socket", WebSocket()); set("connectionGeneration", (get("generation") as java.util.concurrent.atomic.AtomicLong).get())
  }
  fun GrokLiveDriver.appends() = sent().count { it.optString("type") == "input_audio_buffer.append" }
  fun GrokLiveDriver.greetings() = sent().count { it.optString("type") == "response.create" && it.getJSONObject("response").has("instructions") }
  run {
    var stopped = 0
    val capture = wake(java.util.UUID.randomUUID().toString()) { stopped++ }
    val events = mutableListOf<LiveAudioEvent>()
    val driver = GrokLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", wake = capture.id))
    driver.set("sink", sink(events))
    check(capture.claimed()) { "the open claims the capture" }
    driver.live(LiveAudioCommand.Mute(true)); driver.drain()
    check(capture.state == WakeCapture.State.Dropped && stopped == 1) { "mute drops the capture and stops the wake microphone: ${capture.state} $stopped" }
    check(!capture.append(ByteArray(1024), 1024, speech = true)) { "nothing recorded during the mute is kept" }
    (driver.get("muted") as java.util.concurrent.atomic.AtomicBoolean).set(false)
    driver.reopen(); driver.invoke("ready")
    check(driver.get("connected") == true && driver.io().prerolls.isEmpty() && driver.appends() == 0) { "the unmuted call uploads none of the capture" }
    check(driver.greetings() == 1) { "the unmuted call greets instead: ${driver.sent()}" }
    driver.close()
  }
  run {
    val capture = wake(java.util.UUID.randomUUID().toString())
    val driver = GrokLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", wake = capture.id))
    driver.set("sink", sink(mutableListOf()))
    // The connection is replaced while the microphone starts: this ready gives up after ending the capture.
    driver.set("socket", WebSocket()); driver.set("connectionGeneration", -1L)
    val opening = driver.get("opening") as LiveOpening
    opening.endCapture()
    driver.invoke("ready")
    check(capture.state == WakeCapture.State.Finished && driver.get("connected") != true) { "the capture ended, the connection did not get ready" }
    driver.reopen(); driver.invoke("ready")
    check(driver.io().prerolls.singleOrNull()?.size == 20 * 1024 && driver.greetings() == 0) { "the next ready sends the words once: ${driver.io().prerolls.size}" }
    driver.reopen(); driver.invoke("ready")
    check(driver.io().prerolls.size == 1) { "never again on a reconnect" }
    driver.close()
  }
  println("PASS Grok wake: a mute before ready drops the capture and greets after the unmute; a ready that gives up keeps the words for the next one")

  // Grok redial with prior call history: pre-call turns go as one system-role untrusted context item (never raw
  // user turns), followed by a system greeting prompt + response.create so prior questions cannot hijack greeting.
  run {
    val events = mutableListOf<LiveAudioEvent>()
    val prior = listOf(
      LiveHistoryTurn("user", "What is 7+6? Answer with only the number."),
      LiveHistoryTurn("model", "13"),
    )
    val driver = GrokLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "fal-grok", history = prior))
    driver.set("sink", sink(events)); driver.set("socket", WebSocket())
    driver.message("""{"type":"session.updated","session":{"audio":{"input":{"format":{"type":"audio/pcm","rate":16000}},"output":{"format":{"type":"audio/pcm","rate":24000}}}}}""")
    val beforeAck = driver.sent()
    check(beforeAck.size == 1 && beforeAck[0].optString("type") == "conversation.item.create") { "beforeAck=$beforeAck" }
    val historyItem = beforeAck[0].getJSONObject("item")
    check(historyItem.getString("role") == "system") { "prior history must be system context, got $historyItem" }
    val historyText = historyItem.getJSONArray("content").getJSONObject(0).getString("text")
    check(historyText.contains("earlier_conversation") && historyText.contains("7+6") && historyText.contains("13")) { "historyText=$historyText" }
    check(driver.get("connected") == false) { "must wait for history ack before ready" }
    driver.message("""{"type":"conversation.item.added","item":{"id":"ctx-1"}}""")
    check(driver.get("connected") == true) { "must become ready after history ack" }
    val all = driver.sent()
    val userItems = all.filter { it.optString("type") == "conversation.item.create" && it.optJSONObject("item")?.optString("role") == "user" }
    check(userItems.isEmpty()) { "no raw user items may be sent on redial before user speaks: $userItems" }
    val greetingSystemIdx = all.indexOfLast {
      it.optString("type") == "conversation.item.create" &&
        it.optJSONObject("item")?.optString("role") == "system" &&
        it.optJSONObject("item")?.optJSONArray("content")?.optJSONObject(0)?.optString("text")?.contains("The voice call just connected") == true
    }
    val responseCreateIdx = all.indexOfLast {
      it.optString("type") == "response.create" && it.optJSONObject("response")?.has("instructions") == true
    }
    check(greetingSystemIdx in 1 until responseCreateIdx) { "system greeting must precede response.create: $all" }
    check(events.none { it is LiveAudioEvent.Input }) { "greeting and history must not enter user transcript: $events" }
    driver.close()
  }
  println("PASS Grok redial greeting: prior call history is system-role context and precedes an independent greeting")
}
