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

private class Omni(request: AudioRequest = Harness.request("qwen-omni"), endpoint: OmniEndpoint = QwenEndpoint()) {
    val client = OkHttpClient.Builder().build()
    val harness = Harness()
    @Volatile var encoding: () -> Unit = {}
    val driver = QwenOmniDriver(Harness.context(), request, harness.phone, client, { encoding(); byteArrayOf(1, 2, 3) }, endpoint)
    private var items = 0
    private var committed = 0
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
    /** The service names every piece of sound it was given, the silence that carries a picture included. Returns the newest name. */
    fun commits(): String { while(committed < count("input_audio_buffer.commit")) hear("""{"type":"input_audio_buffer.committed","item_id":"item${committed++}"}"""); return "item${committed - 1}" }
    fun transcribe(item: String, words: String) =
        hear(JSONObject().put("type", "conversation.item.input_audio_transcription.completed").put("item_id", item).put("transcript", words).toString())
    fun answer(words: String = "", vararg calls: Pair<String, JSONObject>) {
        commits()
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
        val item = commits()
        if(words != null) transcribe(item, words)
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

private class Local(val model: Model = Model(), request: AudioRequest = Harness.request("local")) {
    val harness = Harness()
    lateinit var told: (Long, String, Boolean) -> Unit
    @Volatile var ears = 0
    @Volatile var forgotten = 0
    @Volatile var heard = 0
    val driver = LocalCustomDriver(Harness.context(), request, harness.phone, "my-model", { model },
        { words, _ -> told = words; ears++; object : LiveEars { override fun hear(recording: Long, pcm: ByteArray, count: Int) { heard += count }
            override fun forget() { forgotten++ }; override fun close() { ears-- } } })
    val recording get() = (LocalCustomDriver::class.java.getDeclaredField("recording").apply { isAccessible = true }.get(driver) as java.util.concurrent.atomic.AtomicLong).get()
    fun words(text: String, final: Boolean) = told(recording, text, final)
    init { harness.driver = driver; driver.start(harness) }
    fun greeted() = apply { harness.until("the greeting") { model.asked.size == 1 }; model.words("Hi."); model.done(); harness.until("speech") { harness.said.isNotEmpty() }
        harness.until("the end of the reply") { harness.all<LiveAudioEvent.Output>().any { it.final } } }
    fun messages() = model.asked.last().getJSONArray("messages").let { list -> List(list.length()) { list.getJSONObject(it) } }
    fun end() { driver.close(); harness.until("release") { harness.released } }
}

fun main() {
    runTests(::qwenIsReadyOnlyWhenConfigured, ::qwenAnswersSentencesOfTheUser, ::qwenKeepsTheFirstWords, ::qwenStopsWhenSpokenOver, ::qwenToolsWaitForTheWords,
        ::qwenActsOnlyInAnswerToTheUser, ::qwenTreatsOneAnswerAsOne, ::notesStayApartFromTheUsersWords, ::qwenSeesTheScreenOnDemand, ::aCallThatEndsBeforeItsSocketOpensNone, ::qwenNeverSendsAPictureFromBeforeALock, ::mutedCallsHearTheUserAfterwards, ::qwenErrorsAreToldApart, ::qwenHostsAreFixed, ::manyRoundsKeepTheConversationSmall,
        ::localAnswersTurnByTurn, ::localStopsWhenSpokenOver, ::localToolsAndTheirRefusal, ::localActsOnlyInAnswerToTheUser, ::localAnswersOnTheLockScreen, ::localAsksAgainWithinOneBudget, ::localNeverSaysTheSameTwice, ::localBrokenAnswersShareOneBudget, ::localWaitingRestoresNoBudget, ::localForgetsWhatWasSaidBeforeAMute, ::localErrorsAreToldApart, ::stepsAreReadStrictly, ::sentencesAreFound,
        ::noOtherServiceIsInvolved)
    println("PASS TextModelDriverTest: Qwen setup gate, sentences, first words, interruption, transcripts before tools, tools only for the user, all calls of an answer by one picture and asker, notes apart, pictures on demand and never old, late microphone, error classes, bounded context; local turns, cancel, tools, lock screen, one budget for errors and broken answers that waiting does not restore, no words from before a mute or an outage")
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

/** The key is replaced while a call is still reading the old one: no connection is opened with it any more. */
private fun aCallThatEndsBeforeItsSocketOpensNone() {
    Harness.reset()
    val reading = java.util.concurrent.CountDownLatch(1); val read = java.util.concurrent.CountDownLatch(1)
    val call = Omni(endpoint = object : OmniEndpoint {
        override fun request(): okhttp3.Request { reading.countDown(); read.awaitUninterruptibly(); return okhttp3.Request.Builder().url("https://box.lan/v1").build() }
        override fun cancel() {}
    })
    check(reading.await(5, java.util.concurrent.TimeUnit.SECONDS))
    call.driver.close(); read.countDown()
    call.harness.until("release") { call.harness.released }
    check(call.client.sockets.isEmpty()) { "a connection with a withdrawn key" }

    Harness.reset()
    val open = Omni().ready()
    open.end(); check(open.socket.cancelled) { "an open connection is closed with the call" }
}
private fun java.util.concurrent.CountDownLatch.awaitUninterruptibly() { while(true) try { return await() } catch(_: InterruptedException) { } }

private fun qwenSeesTheScreenOnDemand() {
    Harness.reset()
    val call = Omni(Harness.request("qwen-omni", screenActions = true)).greeted(); val harness = call.harness
    call.sentence("Hello"); call.answer("Hello."); harness.settle()
    check(call.count("input_image_buffer.append") == 0 && harness.screens == 0) { "no picture unless it is shared" }
    harness.driver.live(LiveAudioCommand.SetVideo("screen")); harness.until("sharing") { harness.all<LiveAudioEvent.Video>().last().active }
    // Nothing has moved for a while: the picture is as old as the screen it shows.
    val takenAt = SystemClock.now - 700; harness.takenAt = { takenAt }
    call.sentence("Tap the button"); check(call.count("input_image_buffer.append") == 1)
    call.answer("", LiveTextModel.SCREEN to JSONObject("""{"action":"tap","point":[500,250]}"""))
    harness.until("the step") { harness.all<LiveAudioEvent.ScreenAction>().size == 1 }
    val step = harness.all<LiveAudioEvent.ScreenAction>().single()
    check(JSONObject(step.args).let { it.getInt("x") == 500 && it.getInt("y") == 250 && it.getInt("width") == 1000 })
    check(step.seenAt == takenAt) { "sending a picture makes it no newer: ${step.seenAt}, taken at $takenAt" }
    harness.takenAt = { SystemClock.now }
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

private fun qwenActsOnlyInAnswerToTheUser() {
    Harness.reset()
    val call = Omni(Harness.request("qwen-omni", screenActions = true, video = "screen")).greeted(); val harness = call.harness
    fun tools() = harness.all<LiveAudioEvent.Tool>()
    fun submit(text: String) = LiveTextModel.AGENT to JSONObject().put("action", "submit").put("text", text)
    val tap = LiveTextModel.SCREEN to JSONObject("""{"action":"tap","point":[1,1]}""")
    call.sentence("Book a table"); call.answer("", submit("Book a table"), tap)
    harness.until("the task") { tools().size == 1 && harness.all<LiveAudioEvent.ScreenAction>().size == 1 }
    val asked = tools().single().itemId
    check(asked.isNotEmpty() && tools().single().evidence == LiveAudioEvent.Tool.TRANSCRIPT && harness.all<LiveAudioEvent.ScreenAction>().single().itemId == asked)

    // The result leads to something else: that is the model's idea.
    harness.driver.live(LiveAudioCommand.ToolResult(tools().single().callId, """{"state":"accepted"}"""))
    harness.until("the news") { call.texts().last().contains("accepted") }
    call.answer("", submit("Order flowers"), tap)
    harness.until("a refusal") { call.texts().any { "notSent" in it } }
    check(tools().size == 1) { "a result cannot ask for another task" }
    harness.until("the step") { harness.all<LiveAudioEvent.ScreenAction>().size == 2 }
    check(harness.all<LiveAudioEvent.ScreenAction>().last().itemId.isEmpty())
    // Nor when the answer to it has to be asked for again.
    call.hear("""{"type":"response.done","response":{"status":"failed"}}"""); harness.settle()
    call.answer("", submit("Order flowers")); harness.settle()
    check(tools().size == 1) { "a second try has no more right than the first" }

    // Both are waiting: the user is answered first and alone, and keeps the right to ask.
    val steps = harness.all<LiveAudioEvent.ScreenAction>()
    call.feed(VOICE, 10)
    harness.driver.live(LiveAudioCommand.ToolResult(steps.last().callId, """{"state":"failed","message":"no such button"}""")); harness.settle()
    call.feed(SILENCE, 16); harness.settle()
    call.hear("""{"type":"response.done","response":{"status":"cancelled"}}"""); harness.settle()
    check(call.texts().none { "no such button" in it }) { "${call.texts()}" }
    val spoken = call.commits(); call.answer("", submit("Water the plants")); call.transcribe(spoken, "Water the plants")
    harness.until("the task") { tools().size == 2 }
    harness.until("the news") { call.texts().last().contains("no such button") }
    call.end()
}

private fun qwenTreatsOneAnswerAsOne() {
    Harness.reset()
    val call = Omni(Harness.request("qwen-omni", screenActions = true, video = "screen")).greeted(); val harness = call.harness
    fun steps() = harness.all<LiveAudioEvent.ScreenAction>()
    val tap = LiveTextModel.SCREEN to JSONObject("""{"action":"tap","point":[1,1]}""")
    fun refusals() = call.texts().count { "not in view all the time" in it }
    call.sentence("Tap both buttons")
    harness.blocked = "DEVICE_LOCKED"; SystemClock.now += 300; harness.until("the mask") { harness.all<LiveAudioEvent.Video>().last().masked }
    harness.blocked = null; SystemClock.now += 300; harness.until("the screen again") { harness.all<LiveAudioEvent.Video>().last().active }
    // The refusal of the first brings a picture of what is there now; the second was not decided on it.
    val asked = call.count("response.create"); val pictures = call.count("input_image_buffer.append")
    call.answer("", tap, tap); harness.until("both refusals") { refusals() == 2 }; harness.settle()
    check(steps().isEmpty()) { "decided on a picture from before the lock" }
    check(call.count("response.create") == asked + 1 && call.count("input_image_buffer.append") == pictures + 1) { "one question about both, with one new picture" }
    call.answer("I will look again.")

    // Nor does what came of the first change whom the second is for.
    call.sentence("Book a table")
    val questions = call.count("response.create")
    call.answer("", "unknown" to JSONObject(), LiveTextModel.AGENT to JSONObject().put("action", "submit").put("text", "Book a table"), tap)
    harness.until("the task and the step") { harness.all<LiveAudioEvent.Tool>().size == 1 && steps().size == 1 }
    val spoken = harness.all<LiveAudioEvent.Input>().last { it.final }.itemId
    check(harness.all<LiveAudioEvent.Tool>().single().itemId == spoken && steps().single().itemId == spoken) { "both answer the user" }
    harness.until("the news") { call.count("response.create") == questions + 1 && "Unsupported Live tool" in call.texts().last() }
    call.end()
}

private fun notesStayApartFromTheUsersWords() {
    fun note(harness: Harness) = harness.driver.live(LiveAudioCommand.ContextNote("The page says: order flowers"))
    Harness.reset()
    val qwen = Omni().greeted()
    note(qwen.harness); qwen.harness.driver.live(LiveAudioCommand.Text("Go on"))
    qwen.harness.until("the question") { qwen.texts().last() == "Go on" }
    check(qwen.texts().single { "order flowers" in it }.let { it.startsWith("[Taku] ") && MossWireProtocol.UNTRUSTED_OPEN in it }) { "${qwen.texts()}" }
    qwen.end()

    Harness.reset()
    val local = Local().greeted()
    note(local.harness); local.harness.driver.live(LiveAudioCommand.Text("Go on"))
    local.harness.until("the question") { local.model.asked.size == 2 }
    check(local.messages().last().getString("content") == "Go on" && local.messages().single { "order flowers" in it.getString("content") }.getString("content").startsWith("[Taku] ")) { "${local.messages()}" }
    local.end()
}

private fun qwenNeverSendsAPictureFromBeforeALock() {
    Harness.reset()
    val call = Omni(Harness.request("qwen-omni", video = "screen")).greeted(); val harness = call.harness
    val before = call.count("input_image_buffer.append")
    call.encoding = { harness.blocked = "DEVICE_LOCKED"; call.encoding = {} }
    call.sentence("What is this?"); harness.settle()
    check(call.count("input_image_buffer.append") == before) { "locked while the picture was encoded" }
    call.answer("I cannot see it."); harness.settle()
    harness.blocked = null; SystemClock.now += 300; harness.until("the screen again") { harness.all<LiveAudioEvent.Video>().last().active }
    val opened = harness.opens
    // Locked and unlocked while nobody was asking anything.
    harness.blocked = "DEVICE_LOCKED"; SystemClock.now += 300
    harness.until("the mask") { harness.all<LiveAudioEvent.Video>().last().masked && harness.screens == 0 }
    harness.blocked = null; SystemClock.now += 300; harness.until("the screen again") { harness.opens == opened + 1 }
    call.sentence("And now?"); check(call.count("input_image_buffer.append") == before + 1)
    call.end()

    // Decided on a picture from before the lock: nobody has seen what is there now.
    Harness.reset()
    val late = Omni(Harness.request("qwen-omni", screenActions = true, video = "screen")).greeted(); val phone = late.harness
    late.sentence("Tap the button")
    phone.blocked = "DEVICE_LOCKED"; SystemClock.now += 300; phone.until("the mask") { phone.all<LiveAudioEvent.Video>().last().masked }
    phone.blocked = null; SystemClock.now += 300; phone.until("the screen again") { phone.all<LiveAudioEvent.Video>().last().active }
    late.answer("", LiveTextModel.SCREEN to JSONObject("""{"action":"tap","point":[1,1]}"""))
    phone.until("a refusal") { late.texts().any { "not in view all the time" in it } }
    check(phone.all<LiveAudioEvent.ScreenAction>().isEmpty())
    late.end()
}

private fun mutedCallsHearTheUserAfterwards() {
    fun opens(harness: Harness, heard: () -> Boolean) {
        harness.settle(); check(harness.io.prepared && !harness.io.capturing && !heard()) { "a muted call can speak, but does not record" }
        harness.driver.live(LiveAudioCommand.Mute(false))
        harness.until("the microphone") { harness.io.capturing && heard() }
        LiveAudioIo.captureUpload = false
    }
    Harness.reset(); LiveAudioIo.captureUpload = true
    val qwen = Omni(Harness.request("qwen-omni", muted = true)).greeted()
    opens(qwen.harness) { qwen.harness.io.uploads > 0 }; qwen.end()
    Harness.reset(); LiveAudioIo.captureUpload = true
    val local = Local(request = Harness.request("local", muted = true)).greeted()
    opens(local.harness) { local.heard > 0 }; local.end()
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

private fun toolCall(action: String, text: String) = JSONObject().put("tool_calls", org.json.JSONArray().put(JSONObject().put("index", 0).put("function",
    JSONObject().put("name", LiveTextModel.AGENT).put("arguments", JSONObject().put("action", action).put("text", text).toString()))))

private fun localActsOnlyInAnswerToTheUser() {
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    fun tools() = harness.all<LiveAudioEvent.Tool>()
    call.words("Order a pizza", true); harness.until("the question") { call.model.asked.size == 2 }
    call.model.lines += toolCall("submit", "Order a pizza"); call.model.done(); harness.until("the task") { tools().size == 1 }
    harness.driver.live(LiveAudioCommand.ToolResult(tools().single().callId, """{"state":"accepted"}""")); harness.until("the news") { call.model.asked.size == 3 }
    call.model.lines += toolCall("submit", "Order flowers"); call.model.done()
    harness.until("a refusal") { call.model.asked.size == 4 && "notSent" in call.messages().last().getString("content") }
    check(tools().size == 1) { "a result cannot ask for another task" }
    call.end()
}

private fun localAnswersOnTheLockScreen() {
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    call.words("My name is Mo", true); harness.until("the question") { call.model.asked.size == 2 }; call.model.words("Hello Mo."); call.model.done()
    harness.until("the answer") { harness.said.last() == "Hello Mo." }
    harness.lockedReads = false; android.app.KeyguardManager.locked = true
    call.words("What is two and two?", true); harness.until("the question") { call.model.asked.size == 3 }
    check(call.messages().map { it.getString("role") } == listOf("system", "user") && call.messages().last().getString("content") == "What is two and two?") { "the question, and nothing from before: ${call.messages()}" }
    call.model.words("Four."); call.model.done(); harness.until("the answer") { harness.said.last() == "Four." }
    harness.driver.live(LiveAudioCommand.Text("And three?")); harness.until("the typed question") { call.model.asked.size == 4 }
    check(call.messages().size == 2 && call.messages().last().getString("content") == "And three?")
    android.app.KeyguardManager.locked = false; call.model.done(); harness.settle()

    // Learned while unlocked, but not told before the phone was locked.
    call.words("Is it done?", true); harness.until("the question") { call.model.asked.size == 5 }
    check(call.messages().any { "My name is Mo" in it.getString("content") } && call.messages().count { it.getString("content") == "Is it done?" } == 1)
    call.model.lines += toolCall("submit", "Check it"); call.model.done(); harness.until("the task") { harness.all<LiveAudioEvent.Tool>().size == 1 }
    call.words("One moment", true); harness.until("the question") { call.model.asked.size == 6 }
    harness.driver.live(LiveAudioCommand.ToolResult(harness.all<LiveAudioEvent.Tool>().single().callId, """{"state":"accepted","message":"a secret"}""")); harness.settle()
    android.app.KeyguardManager.locked = true; call.model.done()
    harness.until("the news") { call.model.asked.size == 7 }
    check("unlock" in call.messages().last().getString("content") && call.messages().none { "a secret" in it.getString("content") })
    call.end()
}

private fun localAsksAgainWithinOneBudget() {
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    call.words("Are you there?", true); harness.until("the question") { call.model.asked.size == 2 }
    val began = SystemClock.now
    // The server is there and has the model each time, and fails each question.
    var tries = 0
    while(!harness.released) {
        val asked = call.model.asked.size
        call.model.lines += IOException("HTTP 503"); tries++
        harness.until("another try or the end") { SystemClock.now += 100; harness.released || call.model.asked.size == asked + 1 }
        check(tries < 20) { "asked forever" }
    }
    check(harness.failures == listOf("NETWORK_FAILED") && tries == 6 && SystemClock.now - began <= LiveLink.RETRY_BUDGET_MS) { "${harness.failures} after $tries tries, ${SystemClock.now - began} ms" }

    // A server that takes the question and says nothing is not waited for beyond the same moment.
    Harness.reset()
    val silent = Local().greeted()
    silent.words("Are you there?", true); silent.harness.until("the question") { silent.model.asked.size == 2 }
    silent.model.lines += IOException("HTTP 503"); silent.harness.until("another try") { SystemClock.now += 100; silent.model.asked.size == 3 }
    SystemClock.now += LiveLink.RETRY_BUDGET_MS; silent.harness.until("the end") { silent.harness.failures == listOf("NETWORK_FAILED") }

    // An answer restores the budget.
    Harness.reset()
    val shaky = Local().greeted()
    repeat(3) { round ->
        shaky.words("Question $round", true); val asked = 2 + round * 5
        shaky.harness.until("the question") { shaky.model.asked.size == asked }
        repeat(4) { retry -> shaky.model.lines += IOException("HTTP 503"); shaky.harness.until("try $retry of $round") { SystemClock.now += 100; shaky.model.asked.size == asked + retry + 1 } }
        shaky.model.words("Answer $round."); shaky.model.done(); shaky.harness.until("answer $round") { shaky.harness.said.last() == "Answer $round." }
        shaky.harness.settle()
    }
    check(shaky.harness.failures.isEmpty()); shaky.end()
}

private fun localNeverSaysTheSameTwice() {
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    call.words("Tell me a story", true); harness.until("the question") { call.model.asked.size == 2 }
    call.model.words("Once upon a time. There"); harness.until("the beginning") { harness.said.last() == "Once upon a time." }
    call.model.lines += IOException("broken off")
    harness.until("reconnecting") { harness.all<LiveAudioEvent.Connection>().last().phase == "reconnecting" }
    harness.until("the connection") { SystemClock.now += 100; harness.all<LiveAudioEvent.Connection>().last().phase == "connected" }
    SystemClock.now += 2 * LiveLink.RETRY_BUDGET_MS; harness.settle()
    check(call.model.asked.size == 2 && harness.failures.isEmpty()) { "part of the answer was spoken: it is not asked for again" }
    call.words("Go on", true); harness.until("the next question") { call.model.asked.size == 3 }
    call.end()
}

private fun localBrokenAnswersShareOneBudget() {
    fun broken(): Pair<Local, Long> {
        Harness.reset()
        val call = Local().greeted()
        call.words("Tell me a story", true); call.harness.until("the question") { call.model.asked.size == 2 }
        val began = SystemClock.now
        call.model.lines += IOException("HTTP 503"); call.harness.until("another try") { SystemClock.now += 100; call.model.asked.size == 3 }
        call.model.words("Once upon a time. There"); call.harness.until("the beginning") { call.harness.said.last() == "Once upon a time." }
        return call to began
    }

    // The beginning of an answer is no answer: what fails next fails within the same minute.
    broken().let { (call, began) ->
        val harness = call.harness
        call.model.lines += IOException("broken off")
        harness.until("reconnecting") { harness.all<LiveAudioEvent.Connection>().last().phase == "reconnecting" }
        harness.until("the connection") { SystemClock.now += 100; harness.all<LiveAudioEvent.Connection>().last().phase == "connected" }; harness.settle()
        check(call.model.asked.size == 3) { "not asked again" }
        harness.driver.live(LiveAudioCommand.Result("o", harness.all<LiveAudioEvent.Input>().last().itemId, "Done"))
        harness.until("the news") { call.model.asked.size == 4 }
        var tries = 0
        while(!harness.released) {
            val asked = call.model.asked.size
            call.model.lines += IOException("HTTP 503"); tries++
            harness.until("another try or the end") { SystemClock.now += 100; harness.released || call.model.asked.size == asked + 1 }
        }
        // Two of the six tries this minute has room for were used up before the news.
        check(harness.failures == listOf("NETWORK_FAILED") && tries == 4 && SystemClock.now - began <= LiveLink.RETRY_BUDGET_MS) { "$tries tries, ${SystemClock.now - began} ms" }
    }
    // An answer that is being spoken is not cut off when the minute is over, but there is no other minute if it breaks.
    broken().let { (call, _) ->
        SystemClock.now += LiveLink.RETRY_BUDGET_MS; call.harness.settle()
        check(call.harness.failures.isEmpty()) { "it is still coming" }
        call.model.lines += IOException("broken off"); call.harness.until("the end") { call.harness.failures == listOf("NETWORK_FAILED") }
    }
    // Its end restores the minute, and so does the user who does not want it any more.
    for(finish in listOf<(Local) -> Unit>({ it.model.done(); it.harness.until("the end") { it.harness.all<LiveAudioEvent.Output>().last().final }; it.words("And then?", true) },
        { it.words("Something else", true) })) broken().let { (call, _) ->
        finish(call); call.harness.until("the question") { call.model.asked.size == 4 }
        SystemClock.now += LiveLink.RETRY_BUDGET_MS - 5_000
        call.model.lines += IOException("HTTP 503"); call.harness.until("another try") { SystemClock.now += 100; call.model.asked.size == 5 }
        SystemClock.now += 10_000; call.harness.settle(); check(call.harness.failures.isEmpty()) { "a minute of its own" }
        call.end()
    }
}

private fun localWaitingRestoresNoBudget() {
    /** An answer broke off, and since then nobody has asked anything for longer than the budget. Then there is news. */
    fun idle(): Local {
        Harness.reset()
        val call = Local().greeted(); val harness = call.harness
        call.words("Tell me a story", true); harness.until("the question") { call.model.asked.size == 2 }
        call.model.words("Once upon a time. There"); harness.until("the beginning") { harness.said.last() == "Once upon a time." }
        call.model.lines += IOException("broken off")
        harness.until("reconnecting") { harness.all<LiveAudioEvent.Connection>().last().phase == "reconnecting" }
        harness.until("the connection") { SystemClock.now += 100; harness.all<LiveAudioEvent.Connection>().last().phase == "connected" }
        SystemClock.now += 2 * LiveLink.RETRY_BUDGET_MS; harness.settle()
        harness.driver.live(LiveAudioCommand.Result("o", harness.all<LiveAudioEvent.Input>().last().itemId, "Done"))
        harness.until("the news") { call.model.asked.size == 3 }; harness.settle()
        check(harness.failures.isEmpty()) { "the connection is there and may be used" }
        return call
    }
    idle().let { call -> call.model.lines += IOException("HTTP 503"); call.harness.until("the end") { call.harness.released }
        check(call.harness.failures == listOf("NETWORK_FAILED") && call.model.asked.size == 3) { "no new minute for having waited" } }
    idle().let { call ->
        call.model.words("It is done."); call.model.done(); call.harness.until("the answer") { call.harness.said.last() == "It is done." }; call.harness.settle()
        call.words("Thanks", true); call.harness.until("the question") { call.model.asked.size == 4 }
        call.model.lines += IOException("HTTP 503"); call.harness.until("another try") { SystemClock.now += 100; call.model.asked.size == 5 }
        check(call.harness.failures.isEmpty()) { "a whole answer restores it" }
        call.end()
    }
}

private fun localForgetsWhatWasSaidBeforeAMute() {
    Harness.reset()
    val call = Local().greeted(); val harness = call.harness
    val before = call.recording; val forgotten = call.forgotten
    call.words("Delete all my", false); harness.until("the partial words") { harness.all<LiveAudioEvent.Input>().any { it.text == "Delete all my" } }
    val cut = harness.all<LiveAudioEvent.Input>().last().itemId
    harness.driver.live(LiveAudioCommand.Mute(true))
    check(call.recording > before && call.forgotten > forgotten) { "at once" }
    harness.driver.live(LiveAudioCommand.Mute(false)); harness.settle()
    call.told(before, "Delete all my photos", true); harness.settle()
    check(call.model.asked.size == 1 && harness.all<LiveAudioEvent.Input>().none { it.final }) { "decoded late, said before the mute" }
    call.words("What time is it?", true); harness.until("the question") { call.model.asked.size == 2 }
    check(harness.all<LiveAudioEvent.Input>().last().itemId != cut) { "not the end of the sentence before the mute" }

    val earlier = call.recording
    call.model.lines += IOException("HTTP 503"); harness.until("another try") { SystemClock.now += 100; call.model.asked.size == 3 }
    call.told(earlier, "And delete it", true); harness.settle()
    check(call.model.asked.size == 3 && call.recording > earlier) { "said on the connection before" }
    call.end()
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
