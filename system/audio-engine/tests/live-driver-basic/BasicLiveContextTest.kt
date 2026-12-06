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
 * CON509-M2: Gemini Live and Grok Voice take restored conversation that arrives after the connection is up
 * as silent context on that connection, by each provider's own protocol, never as a new user request.
 * Sockets and Android media are fakes; no provider is contacted.
 */
fun main() {
  LiveAudioIo.emitSpeech = true

  // Gemini: a non-final client turn (turnComplete=false), sent only while the model is quiet.
  gemini().let { (driver, _) ->
    driver.io().setSpeech(true)
    driver.live(LiveAudioCommand.ContextNote(NOTE)); driver.drain()
    driver.invoke("flushContext")
    check(driver.socket().messages.none { it.contains("clientContent") }) { "context interrupted the user's speech" }
    driver.io().setSpeech(false)
    driver.invoke("flushContext")
    val sent = driver.socket().messages.map(::JSONObject).filter { it.has("clientContent") }
    check(sent.size == 1) { "sent=$sent" }
    val content = sent.single().getJSONObject("clientContent")
    check(!content.getBoolean("turnComplete") && content.getJSONArray("turns").getJSONObject(0)
      .getJSONArray("parts").getJSONObject(0).getString("text") == NOTE) { "content=$content" }
    check(driver.socket().messages.none { JSONObject(it).optJSONObject("realtimeInput")?.has("text") == true }) {
      "context was sent as user input that asks for a reply" }
    // The same note again (a later ready connection of the same session) is not repeated.
    driver.live(LiveAudioCommand.ContextNote(NOTE)); driver.drain(); driver.invoke("flushContext")
    check(driver.socket().messages.count { it.contains("clientContent") } == 1)
    // It stays in the history a goAway replacement connection opens with.
    @Suppress("UNCHECKED_CAST") val history = driver.get("history") as java.util.ArrayDeque<LiveHistoryTurn>
    check(history.any { it.text == NOTE }) { "history=$history" }
    driver.close()
  }
  println("PASS CON509-M2 Gemini: late context is a non-final client turn, held while the user speaks, kept for goAway replay")

  // CON514-M1: a final transcript is not the end of the turn. Context waits for the reply's turnComplete
  // and for playback to drain, for spoken, tool-only and typed turns, and never waits forever.
  fun GeminiLiveDriver.message(json: String) = invoke("handleMessage", JSONObject(json))
  fun GeminiLiveDriver.contextFrames() = socket().messages.count { JSONObject(it).has("clientContent") }
  fun GeminiLiveDriver.note(text: String = NOTE) { live(LiveAudioCommand.ContextNote(text)); drain(); invoke("flushContext") }
  gemini().let { (driver, _) ->
    driver.message("""{"serverContent":{"inputTranscription":{"text":"What time was dinner?"}}}""")
    driver.note()
    check(driver.contextFrames() == 0) { "context interrupted a turn waiting for its first reply" }
    driver.message("""{"serverContent":{"outputTranscription":{"text":"Seven."}}}""")
    driver.invoke("flushContext")
    check(driver.contextFrames() == 0) { "context interrupted a reply in progress" }
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.invoke("flushContext")
    check(driver.contextFrames() == 0) { "context went out while the reply was still playing" }
    driver.io().clear()
    driver.invoke("flushContext"); driver.invoke("flushContext")
    check(driver.contextFrames() == 1) { "context not sent exactly once after the turn: ${driver.contextFrames()}" }
    driver.close()
  }
  gemini().let { (driver, _) ->
    // Reply before transcript, then a tool-only reply that waits for its result.
    driver.message("""{"serverContent":{"outputTranscription":{"text":"Let me check."}}}""")
    driver.message("""{"serverContent":{"inputTranscription":{"text":"Book a table"}}}""")
    driver.message("""{"toolCall":{"functionCalls":[{"id":"c1","name":"taku_agent","args":{"action":"submit","text":"Book a table"}}]}}""")
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.io().clear()
    driver.note()
    check(driver.contextFrames() == 0) { "context went out while a tool call waited for its result" }
    driver.live(LiveAudioCommand.ToolResult("c1", """{"state":"accepted"}""")); driver.drain()
    driver.invoke("flushContext")
    check(driver.contextFrames() == 1) { "context stuck after the tool turn completed" }
    driver.close()
  }
  gemini().let { (driver, _) ->
    driver.live(LiveAudioCommand.Text("What's next?")); driver.drain()
    driver.note()
    check(driver.contextFrames() == 0) { "context interrupted the reply to typed text" }
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.invoke("flushContext")
    check(driver.contextFrames() == 1)
    driver.close()
  }
  gemini().let { (driver, _) ->
    // CON515: no timeout. A turn the provider has not completed holds context however long it takes;
    // the note stays in history for the next connection, and the turn's own turnComplete releases it.
    driver.message("""{"serverContent":{"inputTranscription":{"text":"Please think it through"}}}""")
    driver.note()
    android.os.SystemClock.now += 120_000
    driver.invoke("flushContext")
    check(driver.contextFrames() == 0) { "a slow reply was interrupted by a time guess" }
    @Suppress("UNCHECKED_CAST") val history = driver.get("history") as java.util.ArrayDeque<LiveHistoryTurn>
    check(history.any { it.text == NOTE }) { "held context is not kept for the next connection" }
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.invoke("flushContext")
    check(driver.contextFrames() == 1)
    driver.close()
  }
  val listener = { driver: GeminiLiveDriver -> driver.io().get("listener") as LiveAudioIo.Listener }
  for (typed in listOf(false, true)) gemini().let { (driver, _) ->
    // CON515-M1: question A is answered, the user cuts in with B; A's cancelled reply ends with
    // interrupted + turnComplete, which must not complete B.
    driver.message("""{"serverContent":{"inputTranscription":{"text":"First question"}}}""")
    driver.message("""{"serverContent":{"outputTranscription":{"text":"First answer"}}}""")
    if (typed) { driver.live(LiveAudioCommand.Text("Actually, second question")); driver.drain() }
    else listener(driver).localSpeechStarted()
    driver.message("""{"serverContent":{"interrupted":true}}""")
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.io().setSpeech(false) // the driver marks speech on interrupted until the user's speech is over
    if (!typed) driver.message("""{"serverContent":{"inputTranscription":{"text":"Actually, second question"}}}""")
    driver.io().clear()
    driver.note()
    check(driver.contextFrames() == 0) { "typed=$typed: the cancelled reply's turnComplete released context before B's answer" }
    driver.message("""{"serverContent":{"outputTranscription":{"text":"Second answer"}}}""")
    driver.invoke("flushContext")
    check(driver.contextFrames() == 0) { "typed=$typed: context interrupted B's answer" }
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.io().clear()
    driver.invoke("flushContext"); driver.invoke("flushContext")
    check(driver.contextFrames() == 1) { "typed=$typed: context not sent exactly once after B's answer: ${driver.contextFrames()}" }
    driver.close()
  }
  gemini().let { (driver, _) ->
    // A reply cancelled before any of it arrived: its turnComplete is still not B's.
    driver.message("""{"serverContent":{"inputTranscription":{"text":"First question"}}}""")
    listener(driver).localSpeechStarted()
    driver.message("""{"serverContent":{"interrupted":true,"turnComplete":true}}""")
    driver.io().setSpeech(false)
    driver.note()
    check(driver.contextFrames() == 0) { "an empty cancelled reply completed the newer turn" }
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.invoke("flushContext")
    check(driver.contextFrames() == 1)
    driver.close()
  }
  gemini().let { (driver, _) ->
    // CON515-M2: 20 s of speech with no transcript and no pending context, then the note arrives just
    // after the user stops: held until the reply completes.
    listener(driver).localSpeechStarted()
    android.os.SystemClock.now += 20_000
    driver.invoke("flushContext")
    driver.io().setSpeech(false)
    driver.note()
    check(driver.contextFrames() == 0) { "a long question's turn was treated as over when speech stopped" }
    driver.message("""{"serverContent":{"inputTranscription":{"text":"A long question"}}}""")
    driver.message("""{"serverContent":{"outputTranscription":{"text":"An answer"}}}""")
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.io().clear()
    driver.invoke("flushContext")
    check(driver.contextFrames() == 1)
    driver.close()
  }
  gemini().let { (driver, _) ->
    // Note first, then a long question: held throughout, released after its reply.
    driver.note()
    check(driver.contextFrames() == 1) { "an idle connection should take context at once" }
    driver.live(LiveAudioCommand.ContextNote(NOTE + " (more)")); driver.drain()
    listener(driver).localSpeechStarted()
    android.os.SystemClock.now += 30_000
    driver.invoke("flushContext")
    driver.io().setSpeech(false)
    driver.invoke("flushContext")
    check(driver.contextFrames() == 1) { "context went out during or right after a long question" }
    driver.message("""{"serverContent":{"turnComplete":true}}""")
    driver.invoke("flushContext")
    check(driver.contextFrames() == 2)
    driver.close()
  }
  println("PASS CON514-M1/CON515 Gemini: context waits for its own turn's turnComplete and drained playback (spoken, reply-first, tool-only, typed, barge-in, long speech); no timeout")

  // CON514-m1: context accepted before or during a goAway replacement reaches the new connection once;
  // a mute drops it, and ordinary commands still never cross to the new connection.
  EngineConfig.credential = "test-fixture"
  try {
    for (order in listOf("before", "during")) gemini().let { (driver, _) ->
      if (order == "before") { driver.live(LiveAudioCommand.ContextNote(NOTE)); driver.live(LiveAudioCommand.Text("stale question")) }
      driver.invoke("reconnect")
      if (order == "during") driver.live(LiveAudioCommand.ContextNote(NOTE))
      driver.drain()
      driver.message("""{"setupComplete":{}}""")
      driver.invoke("flushContext")
      val sent = driver.socket().messages.map(::JSONObject)
      check(sent.count { it.toString().contains("dinner") || it.toString().contains("book the 7pm table") } == 1) { "$order: $sent" }
      check(sent.none { it.optJSONObject("realtimeInput")?.optString("text") == "stale question" }) { "$order: a stale command crossed connections" }
      driver.close()
    }
    gemini().let { (driver, _) ->
      driver.live(LiveAudioCommand.ContextNote(NOTE))
      driver.live(LiveAudioCommand.Mute(true))
      driver.drain()
      @Suppress("UNCHECKED_CAST") val history = driver.get("history") as java.util.ArrayDeque<LiveHistoryTurn>
      check(history.none { it.text == NOTE }) { "context queued before a mute survived it" }
      driver.close()
    }
  } finally { EngineConfig.credential = null }
  println("PASS CON514-m1 Gemini: context queued before or during a goAway replacement is replayed once; a mute drops it; Text does not cross")

  // Grok: a conversation item with no response.create, added only between turns.
  grok().let { (driver, events) ->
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
    check(item.getString("role") == "user" && item.getJSONArray("content").getJSONObject(0).getString("text") == NOTE) { "item=$item" }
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
}
