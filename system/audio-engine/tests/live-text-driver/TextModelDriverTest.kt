// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

private val VOICE = ByteArray(LiveSpeechTurns.BLOCK_BYTES).also { pcm ->
    for(i in 0 until LiveSpeechTurns.BLOCK) { val value = (Math.sin(i * 0.3) * 6000).toInt(); pcm[2 * i] = value.toByte(); pcm[2 * i + 1] = (value shr 8).toByte() }
}
private val SILENCE = ByteArray(LiveSpeechTurns.BLOCK_BYTES)

private class Omni(request: AudioRequest = Harness.request("qwen-omni")) {
    val client = OkHttpClient.Builder().build()
    val harness = Harness()
    val driver = QwenOmniDriver(Harness.context(), request, harness.phone, client, { byteArrayOf(1, 2, 3) })
    private var items = 0
    init { EngineConfig.credential = "test-fixture"; harness.driver = driver; driver.start(harness) }
    val socket get() = client.sockets.last().first
    fun hear(event: String) = client.sockets.last().second.onMessage(socket, event)
    fun sent() = socket.messages.map(::JSONObject)
    fun count(type: String) = sent().count { it.getString("type") == type }
    fun texts() = sent().filter { it.getString("type") == "conversation.item.create" }
        .map { it.getJSONObject("item").getJSONArray("content").getJSONObject(0).getString("text") }
    fun ready() = apply {
        val before = harness.all<LiveAudioEvent.Connection>().count { it.phase == "connected" }
        harness.until("a socket") { client.sockets.isNotEmpty() }
        hear("""{"type":"session.created"}"""); harness.until("the setup") { count("session.update") == 1 }
        hear("""{"type":"session.updated"}"""); harness.until("ready") { harness.all<LiveAudioEvent.Connection>().count { it.phase == "connected" } > before }
    }
    fun greeted() = ready().apply { harness.until("the greeting") { count("response.create") == 1 }; answer("Hi.") }
    fun answer(words: String = "", vararg calls: Pair<String, JSONObject>) {
        hear("""{"type":"response.created"}""")
        for((index, call) in calls.withIndex()) hear(JSONObject().put("type", "response.function_call_arguments.done").put("call_id", "c${items++}-$index")
            .put("name", call.first).put("arguments", call.second.toString()).toString())
        if(words.isNotEmpty()) hear(JSONObject().put("type", "response.text.done").put("text", words).toString())
        hear("""{"type":"response.done","response":{"status":"completed"}}""")
    }
    fun feed(pcm: ByteArray, blocks: Int) = harness.onWorker { repeat(blocks) { harness.listener.upload(pcm, pcm.size) } }
    /** One spoken sentence; the service then writes down [words]. */
    fun sentence(words: String?) {
        val asked = count("response.create")
        feed(VOICE, 10); feed(SILENCE, 16)
        harness.until("the question") { count("response.create") == asked + 1 }
        val item = "item${items++}"
        hear("""{"type":"input_audio_buffer.committed","item_id":"$item"}""")
        if(words != null) hear(JSONObject().put("type", "conversation.item.input_audio_transcription.completed").put("item_id", item).put("transcript", words).toString())
    }
    fun end() { driver.close(); harness.until("release") { harness.released } }
}

private class Model : LocalModel {
    val asked = CopyOnWriteArrayList<JSONObject>()
    /** What the server writes to the newest request. */
    @Volatile var lines = LinkedBlockingQueue<Any>()
    @Volatile var closed = 0
    @Volatile var checks: () -> Unit = {}
    override fun check() = checks()
    override fun ask(request: JSONObject): LocalModel.Answer {
        val lines = LinkedBlockingQueue<Any>().also { this.lines = it }
        asked += JSONObject(request.toString())
        val end = Any()
        return object : LocalModel.Answer {
            override fun read(part: (JSONObject) -> Unit) {
                while(true) when(val next = lines.take()) {
                    is JSONObject -> part(next)
                    is Exception -> throw next
                    end -> throw IOException("cancelled")
                    else -> return
                }
            }
            override fun close() { closed++; lines.put(end) }
        }
    }
    override fun close() {}
    fun words(text: String) { lines += JSONObject().put("content", text) }
    fun done() { lines += "done" }
}

private class Local(val model: Model = Model()) {
    val harness = Harness()
    lateinit var words: (String, Boolean) -> Unit
    @Volatile var ears = 0
    val driver = LocalCustomDriver(Harness.context(), Harness.request("local"), harness.phone, "my-model", { model },
        { heard, _ -> words = heard; ears++; object : LiveEars { override fun hear(pcm: ByteArray, count: Int) {}; override fun close() { ears-- } } })
    init { harness.driver = driver; driver.start(harness) }
    fun greeted() = apply { harness.until("the greeting") { model.asked.size == 1 }; model.words("Hi."); model.done(); harness.until("speech") { harness.said.isNotEmpty() }
        harness.until("the end of the reply") { harness.all<LiveAudioEvent.Output>().any { it.final } } }
    fun messages() = model.asked.last().getJSONArray("messages").let { list -> List(list.length()) { list.getJSONObject(it) } }
    fun end() { driver.close(); harness.until("release") { harness.released } }
}

fun main() {
    runTests(::qwenIsReadyOnlyWhenConfigured, ::qwenAnswersSentencesOfTheUser, ::qwenKeepsTheFirstWords, ::qwenStopsWhenSpokenOver, ::qwenToolsWaitForTheWords,
        ::qwenSeesTheScreenOnDemand, ::qwenErrorsAreToldApart, ::qwenHostsAreFixed, ::manyRoundsKeepTheConversationSmall,
        ::localAnswersTurnByTurn, ::localStopsWhenSpokenOver, ::localToolsAndTheirRefusal, ::localErrorsAreToldApart, ::stepsAreReadStrictly, ::sentencesAreFound,
        ::noOtherServiceIsInvolved)
    println("PASS TextModelDriverTest: Qwen setup gate, sentences, first words, interruption, transcripts before tools, pictures on demand, error classes, bounded context; local turns, cancel, tools, errors")
}

private fun qwenIsReadyOnlyWhenConfigured() {
    Harness.reset()
    val call = Omni(); val harness = call.harness
    harness.until("a socket") { call.client.sockets.isNotEmpty() }
    call.hear("""{"type":"session.updated"}"""); harness.settle()
    check(harness.readies == 0) { "an update nobody asked for" }
    call.ready()
    val session = call.sent().first().getJSONObject("session")
    check(session.isNull("turn_detection") && session.getJSONArray("modalities").join(",") == "\"text\"" && session.getJSONArray("tools").length() == 1) { "$session" }
    check(harness.io.prepares == 1 && harness.readies == 1)
    call.end()
}

private fun qwenAnswersSentencesOfTheUser() {
    Harness.reset()
    val call = Omni().greeted(); val harness = call.harness
    harness.until("the greeting aloud") { harness.said == listOf("Hi.") }
    call.feed(SILENCE, 50); check(call.count("input_audio_buffer.append") == 0) { "silence stays on the phone" }
    call.sentence("What time is it?")
    harness.until("the words") { harness.all<LiveAudioEvent.Input>().any { it.final && it.text == "What time is it?" } }
    check(call.count("input_audio_buffer.commit") == 1 && call.count("input_audio_buffer.append") >= 20) { "with its beginning and its end" }
    call.answer("It is noon."); harness.until("the answer") { harness.said.last() == "It is noon." }
    call.sentence("")
    harness.until("the cancel") { call.count("response.create") == 3 }
    call.hear("""{"type":"response.created"}"""); harness.until("noise is not answered") { call.count("response.cancel") == 1 }
    call.hear("""{"type":"response.text.done","text":"Pardon?"}"""); call.hear("""{"type":"response.done","response":{"status":"cancelled"}}"""); harness.settle()
    check(harness.said.last() == "It is noon.")
    harness.driver.live(LiveAudioCommand.Mute(true)); harness.settle()
    call.end()
}

private fun qwenKeepsTheFirstWords() {
    Harness.reset()
    val capture = WakeCapture("q", SystemClock.now)
    repeat(20) { capture.append(VOICE, VOICE.size, true, 40) }
    WakeCaptures.offer(capture)
    val call = Omni(Harness.request("qwen-omni", wake = "q")).ready()
    call.harness.until("the words") { call.count("input_audio_buffer.append") > 0 }
    check(call.count("response.create") == 0) { "no greeting over them" }
    call.feed(SILENCE, 16); call.harness.until("the question") { call.count("response.create") == 1 }
    call.end()
}

private fun qwenStopsWhenSpokenOver() {
    Harness.reset()
    val call = Omni().greeted(); val harness = call.harness
    call.sentence("Tell me a story")
    call.hear("""{"type":"response.created"}"""); harness.settle()
    val before = harness.cancels
    call.feed(VOICE, 10)
    harness.until("the cancel") { call.count("response.cancel") == 1 }
    check(harness.cancels > before)
    call.hear("""{"type":"response.text.done","text":"Once upon"}"""); call.feed(SILENCE, 16); harness.settle()
    check(call.count("response.create") == 2) { "one answer at a time" }
    call.hear("""{"type":"response.done","response":{"status":"cancelled"}}""")
    harness.until("the next question") { call.count("response.create") == 3 }
    check("Once upon" !in harness.said)
    call.hear("""{"type":"error","error":{"message":"Cannot cancel response"}}"""); harness.settle(); check(harness.failures.isEmpty())
    call.end()
}

private fun qwenToolsWaitForTheWords() {
    Harness.reset()
    val call = Omni().greeted(); val harness = call.harness
    val submit = LiveTextModel.AGENT to JSONObject().put("action", "submit").put("text", "Book a table")
    call.sentence(null)
    call.answer("", submit); harness.settle()
    check(harness.all<LiveAudioEvent.Tool>().isEmpty()) { "not before the user's words are known" }
    call.hear("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"item0","transcript":"Book a table"}""")
    harness.until("the task") { harness.all<LiveAudioEvent.Tool>().size == 1 }
    val tool = harness.all<LiveAudioEvent.Tool>().single()
    check(tool.itemId == harness.all<LiveAudioEvent.Input>().last { it.final }.itemId)
    harness.driver.live(LiveAudioCommand.ToolResult(tool.callId, """{"state":"accepted"}"""))
    harness.until("the receipt") { call.texts().last().let { "accepted" in it && it.startsWith("[Taku]") } }
    check(call.sent().none { "function_call_output" in it.toString() }) { "the service counts those" }
    call.answer("On it."); harness.settle()
    harness.onWorker { harness.io.clear() }
    harness.driver.live(LiveAudioCommand.Result("o", tool.itemId, "Booked"))
    harness.until("the outcome") { harness.all<LiveAudioEvent.TaskResult>().any { it.sent } }
    call.answer("", submit)
    harness.until("a refusal") { call.texts().any { "notSent" in it } }
    check(harness.all<LiveAudioEvent.Tool>().size == 1) { "a task result cannot start a task" }
    call.end()
}

private fun qwenSeesTheScreenOnDemand() {
    Harness.reset()
    val call = Omni(Harness.request("qwen-omni", screenActions = true)).greeted(); val harness = call.harness
    call.sentence("Hello"); call.answer("Hello."); harness.settle()
    check(call.count("input_image_buffer.append") == 0 && harness.screens == 0) { "no picture unless it is shared" }
    harness.driver.live(LiveAudioCommand.SetVideo("screen")); harness.until("sharing") { harness.all<LiveAudioEvent.Video>().last().active }
    call.sentence("Tap the button"); check(call.count("input_image_buffer.append") == 1)
    call.answer("", LiveTextModel.SCREEN to JSONObject("""{"action":"tap","point":[500,250]}"""))
    harness.until("the step") { harness.all<LiveAudioEvent.ScreenAction>().size == 1 }
    val step = harness.all<LiveAudioEvent.ScreenAction>().single()
    check(JSONObject(step.args).let { it.getInt("x") == 500 && it.getInt("y") == 250 && it.getInt("width") == 1000 })
    val asked = call.count("response.create")
    harness.driver.live(LiveAudioCommand.ToolResult(step.callId, """{"state":"done"}""")); harness.settle()
    check(call.count("response.create") == asked) { "the screen is still moving" }
    SystemClock.now += 700
    harness.until("the next look") { call.count("response.create") == asked + 1 && call.count("input_image_buffer.append") == 2 }
    call.answer("Done.")
    harness.blocked = "SENSITIVE_APP"
    call.sentence("And now?"); check(call.count("input_image_buffer.append") == 2) { "a protected app is not shown" }
    check(harness.failures.isEmpty())
    call.end()
}

private fun qwenErrorsAreToldApart() {
    for((http, code) in listOf(401 to "PROVIDER_AUTH_FAILED", 429 to "PROVIDER_RATE_LIMITED", 404 to "PROVIDER_REJECTED", 503 to "NETWORK_FAILED")) {
        Harness.reset()
        val call = Omni(); call.harness.until("a socket") { call.client.sockets.isNotEmpty() }
        call.client.sockets.last().let { (socket, listener) -> listener.onFailure(socket, IOException(), Response(http)) }
        call.harness.until("$http") { call.harness.released }
        check(call.harness.failures == listOf(code) && call.client.sockets.size == 1) { "$http: ${call.harness.failures}" }
    }
    Harness.reset()
    val broke = Omni().greeted(); broke.sentence("Hi")
    broke.hear("""{"type":"response.done","response":{"status":"failed","status_details":{"error":{"message":"Arrearage"}}}}""")
    broke.harness.until("no retry without money") { broke.harness.failures == listOf("PROVIDER_BILLING") }
    Harness.reset()
    val stubborn = Omni().greeted(); stubborn.sentence("Hi")
    val before = stubborn.count("response.create")
    repeat(3) { round -> stubborn.harness.until("try $round") { stubborn.harness.failures.isNotEmpty() || stubborn.count("response.create") == before + round }
        stubborn.hear("""{"type":"response.done","response":{"status":"failed"}}"""); stubborn.harness.until("the outcome of $round") { stubborn.harness.failures.isNotEmpty() || stubborn.count("response.create") == before + round + 1 } }
    check(stubborn.harness.failures == listOf("PROVIDER_REJECTED"))
    Harness.reset()
    val dropped = Omni().greeted(); val harness = dropped.harness
    dropped.sentence("Remember seven"); harness.until("the words") { harness.all<LiveAudioEvent.Input>().any { it.final } }
    dropped.client.sockets.last().let { (socket, listener) -> listener.onClosing(socket, 1000, "no user input") }
    harness.until("reconnecting") { harness.all<LiveAudioEvent.Connection>().last().phase == "reconnecting" }
    SystemClock.now += 1_001; harness.until("a second socket") { dropped.client.sockets.size == 2 }
    dropped.ready(); dropped.sentence("What was it?")
    check(dropped.texts().any { "Remember seven" in it }) { "a new connection is told what was said" }
    check(harness.readies == 1 && harness.io.prepares == 1)
    dropped.end()
}

private fun qwenHostsAreFixed() {
    check(QwenEndpoint.url(null) == "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3.8-omni-flash-realtime")
    check(QwenEndpoint.url("ws-1a2b").startsWith("wss://ws-1a2b.cn-beijing.maas.aliyuncs.com/"))
    for(bad in listOf("evil.com/", "a.b", "sk-abcdef", "UP", "-x-")) refused("PROVIDER_NOT_CONFIGURED") { QwenEndpoint.url(bad) }
}

private fun manyRoundsKeepTheConversationSmall() {
    Harness.reset()
    val call = Omni().greeted(); val harness = call.harness
    repeat(12) { round ->
        call.sentence("Question $round")
        call.hear("""{"type":"conversation.item.created","item":{"id":"q$round","content":[{"type":"input_audio"}]}}""")
        call.answer("Answer $round"); harness.until("answer $round") { harness.said.last() == "Answer $round" }
        harness.onWorker { harness.io.clear() }
    }
    val deleted = call.sent().filter { it.getString("type") == "conversation.item.delete" }.map { it.getString("item_id") }
    check("q0" in deleted && "q11" !in deleted && deleted.size >= 9) { "$deleted" }
    check(call.texts().last { MossWireProtocol.UNTRUSTED_OPEN in it }.contains("Question 0")) { "what was deleted is still told" }
    call.end()
}

private fun localAnswersTurnByTurn() {
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    harness.onWorker { harness.io.clear() }
    call.words("What is", false); call.words("What is two and two?", true)
    harness.until("the question") { call.model.asked.size == 2 }
    check(call.messages().last().let { it.getString("role") == "user" && it.getString("content") == "What is two and two?" })
    check(call.messages().first().getString("role") == "system" && call.model.asked.last().getString("model") == "my-model")
    call.model.words("Four. Because"); harness.until("the first sentence") { harness.said.last() == "Four." }
    call.model.words(" 2+2=4!"); call.model.done()
    harness.until("the whole answer") { harness.all<LiveAudioEvent.Output>().last().let { it.final && it.text.endsWith("2+2=4!") } }
    harness.driver.live(LiveAudioCommand.Text("Thanks")); harness.until("the typed text") { call.model.asked.size == 3 && call.messages().last().getString("content") == "Thanks" }
    refused("UNSUPPORTED_PROFILE") { harness.driver.live(LiveAudioCommand.SetVideo("screen")) }
    call.end(); check(call.ears == 0) { "the recognizer is let go" }
}

private fun localStopsWhenSpokenOver() {
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    call.words("Tell me a story", true); harness.until("the question") { call.model.asked.size == 2 }
    val before = call.model.closed
    harness.speak(); harness.until("the cancel") { call.model.closed > before }
    call.words("Never mind", true); harness.until("the next question") { call.model.asked.size == 3 }
    check(harness.failures.isEmpty()) { "a cancelled request is not a lost connection" }
    call.end()
}

private fun localToolsAndTheirRefusal() {
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    call.words("Order a pizza", true); harness.until("the question") { call.model.asked.size == 2 }
    check(call.model.asked.last().has("tools"))
    call.model.lines += JSONObject("""{"tool_calls":[{"index":0,"function":{"name":"taku_agent","arguments":"{\"action\":\"submit\","}}]}""")
    call.model.lines += JSONObject("""{"tool_calls":[{"index":0,"function":{"arguments":"\"text\":\"Order a pizza\"}"}}]}"""); call.model.done()
    harness.until("the task") { harness.all<LiveAudioEvent.Tool>().size == 1 }
    val tool = harness.all<LiveAudioEvent.Tool>().single(); check(tool.text == "Order a pizza" && tool.itemId.isNotEmpty())
    harness.driver.live(LiveAudioCommand.ToolResult(tool.callId, """{"state":"accepted"}"""))
    harness.until("the receipt") { call.model.asked.size == 3 && "accepted" in call.messages().last().getString("content") }
    call.end()

    Harness.reset()
    val plain = Local(); plain.harness.until("the greeting") { plain.model.asked.size == 1 }
    plain.model.lines += LocalToolsRefused()
    plain.harness.until("a second try") { plain.model.asked.size == 2 }
    check(!plain.model.asked.last().has("tools") && plain.harness.failures.isEmpty())
    plain.end()
}

private fun localErrorsAreToldApart() {
    for((problem, code) in listOf(IOException() to "NETWORK_FAILED", AudioFailure("PROVIDER_REJECTED", "") to "PROVIDER_REJECTED", org.json.JSONException("") to "PROVIDER_PROTOCOL_ERROR")) {
        Harness.reset()
        val call = Local(Model().also { it.checks = { throw problem } })
        call.harness.until(code) { call.harness.released }
        check(call.harness.failures == listOf(code) && call.harness.io.prepares == 0) { "${call.harness.failures}" }
    }
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    call.words("Are you there?", true); harness.until("the question") { call.model.asked.size == 2 }
    call.model.lines += IOException()
    harness.until("reconnecting") { harness.all<LiveAudioEvent.Connection>().last().phase == "reconnecting" }
    SystemClock.now += 1_001
    harness.until("the question again") { call.model.asked.size == 3 && call.messages().last().getString("content") == "Are you there?" }
    check(harness.readies == 1 && call.ears == 1)
    call.end()
}

private fun stepsAreReadStrictly() {
    fun step(json: String) = LiveTextModel.step(JSONObject(json))
    check(step("""{"action":"double_tap","point":[1000,0]}""").args.let { it.getInt("x") == 999 && it.getInt("count") == 2 })
    check(step("""{"action":"box","area":[0,0,100,100],"text":"here"}""").let { it.draws && it.args.getJSONArray("points").length() == 5 })
    check(step("""{"action":"press_key","text":"Back"}""").action == "back")
    for(bad in listOf("""{"action":"tap"}""", """{"action":"tap","point":[1]}""", """{"action":"tap","point":[1001,1]}""", """{"action":"swipe","point":[1,1],"to":[1,1]}""",
        """{"action":"type_text"}""", """{"action":"press_key","text":"power"}""", """{"action":"reboot"}""", """{}"""))
        check(runCatching { step(bad) }.exceptionOrNull() is IllegalArgumentException) { bad }
}

private fun sentencesAreFound() {
    val heard = mutableListOf<String>()
    val turns = LiveSpeechTurns(object : LiveSpeechTurns.Listener {
        override fun started() { heard += "started" }
        override fun audio(pcm: ByteArray) { heard += "audio" }
        override fun ended() { heard += "ended" }
    })
    fun feed(pcm: ByteArray, blocks: Int) = repeat(blocks) { turns.feed(pcm, 500); turns.feed(pcm.copyOfRange(500, pcm.size), pcm.size - 500) }
    feed(SILENCE, 100); feed(VOICE, 2); feed(SILENCE, 20); check(heard.isEmpty()) { "a knock is not a voice" }
    feed(VOICE, 10); check(heard.first() == "started" && heard.size == 1 + 10 + 8) { "with what came before: ${heard.size}" }
    feed(SILENCE, 10); check("ended" !in heard) { "a pause for thought" }
    feed(VOICE, 1); feed(SILENCE, 16); check(heard.last() == "ended" && !turns.talking)
    heard.clear(); turns.begin(); feed(VOICE, 1); turns.reset(); check(heard == listOf("started", "audio") && !turns.talking)
}

/** These drivers were compiled into this program next to the transport's interfaces; neither may name them. */
private fun noOtherServiceIsInvolved() {
    for(type in listOf(QwenOmniDriver::class.java, LocalCustomDriver::class.java)) {
        val bytes = type.getResourceAsStream(type.simpleName + ".class")!!.readBytes().toString(Charsets.ISO_8859_1)
        check("realtime/" !in bytes && "Skydive" !in bytes) { "${type.simpleName} reaches for WebRTC or ChatGPT" }
    }
    check("Credential" !in LocalCustomDriver::class.java.getResourceAsStream("LocalCustomDriver.class")!!.readBytes().toString(Charsets.ISO_8859_1))
}
