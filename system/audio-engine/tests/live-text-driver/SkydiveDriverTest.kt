// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.KeyguardManager
import android.os.SystemClock
import org.agentos.audio.realtime.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** One synthetic peer: records what the driver sends and lets a test play the service. */
private class Peer(val log: MutableList<String>) : WebRtcPeerTransport {
    lateinit var spec: PeerSpec
    lateinit var events: PeerEvents
    val sent = CopyOnWriteArrayList<JSONObject>()
    val frames = CopyOnWriteArrayList<FrameHandle>()
    val closed = CopyOnWriteArrayList<CloseReason>()
    @Volatile var permitted = 0L
    @Volatile var active = false
    @Volatile var heard = 0
    @Volatile var remote: String? = null
    override val audio = object : ExternalAudioSink {
        override fun write(pcm: ByteArray, count: Int): Boolean { check(active) { "PCM before the peer was connected" }; log += "pcm:$count"; heard += count; return true }
        override fun backlogBytes() = 0L
        override fun setActive(active: Boolean) { this@Peer.active = active; log += "active:$active" }
    }
    override val video = object : VideoTrackPublisher {
        override fun permit(epoch: Long) { permitted = epoch }
        override fun publish(frame: FrameHandle): SendResult { check(frame.epoch == permitted) { "a frame without permission" }; frames += frame; frame.release(); return SendResult.ACCEPTED }
        override fun revoke(epoch: Long) { if(permitted <= epoch) permitted = 0 }
    }
    override fun prepare(spec: PeerSpec, events: PeerEvents) { this.spec = spec; this.events = events }
    override fun createOffer(deadlineMs: Long) { events.onLocalOffer("offer-sdp") }
    override fun setAnswer(sdp: String) { remote = sdp }
    override fun send(message: DataFrame): SendResult { val event = JSONObject(message.text); sent += event; log += event.getString("type"); return SendResult.ACCEPTED }
    override fun sampleStats() {}
    override fun close(reason: CloseReason) { closed += reason }

    fun say(event: String) = events.onData(DataFrame.text(event))
    fun open() { events.onIceState(IceState.CHECKING); events.onIceState(IceState.CONNECTED); events.onChannelOpen() }
    fun texts() = sent.filter { it.getString("type") == "input.text.append" }.map { it.getString("text") }
    fun receipts() = sent.filter { it.getString("type") == "computer.command.results" }.flatMap { event -> event.getJSONArray("results").let { list -> List(list.length(), list::getJSONObject) } }
    fun command(id: String, command: JSONObject, takenAt: Long = System.currentTimeMillis() + 500) = say(JSONObject().put("type", "computer.commands").put("updates",
        JSONArray().put(JSONObject().put("op", "ready").put("command_id", id).put("command", command).put("input_video_capture_ntp_ms", takenAt + 2_208_988_800_000L))).toString())
    fun type(id: String, text: String) = command(id, JSONObject().put("type", "computer.text").put("text", text))
}

private class Call(profile: AudioRequest = Harness.request("skydive"), val outcome: () -> String = { "answer-sdp" }, prepare: (Harness) -> Unit = {}) {
    val log = CopyOnWriteArrayList<String>()
    val peers = CopyOnWriteArrayList<Peer>()
    val offers = CopyOnWriteArrayList<JSONObject>()
    val harness = Harness().also(prepare)
    val driver = SkydiveDriver(Harness.context(), profile, harness.phone, { Peer(log).also { peers += it } }, { SharedPixels(it) {} },
        { offer -> offers += offer; object : SkydiveExchange { override fun answer() = outcome(); override fun close() {} } }, { it() })
    val peer get() = peers.last()
    init { harness.driver = driver; driver.start(harness) }
    fun answered() = apply { harness.until("the answer") { peers.isNotEmpty() && peer.remote == "answer-sdp" } }
    fun ready() = answered().apply { peer.open(); peer.say("""{"type":"session.created"}"""); harness.until("ready") { harness.all<LiveAudioEvent.Connection>().last().phase == "connected" } }
    fun end() { driver.close(); harness.until("release") { harness.released } }
}

fun main() {
    runTests(::readyNeedsMediaChannelAndSession, ::firstWordsFollowTheConnection, ::aCallWithoutAnyPicture, ::commandsHappenOnce, ::screenStepsGoToTheCaller, ::speakingOverStopsEverything, ::tasksNeedTheUser, ::theScreenIsWithheldWhenLocked, ::noEncoderStillMeansAVoiceCall, ::failuresAreNotRepeatedBlindly, ::oneBudgetForReconnects, ::commandsAreReadStrictly)
    println("PASS SkydiveDriverTest: ready gate, first words after connect, voice without a picture, one receipt per command, caller-run steps, interruption, ownership, lock, no codec, error classes, reconnect budget")
}

private fun readyNeedsMediaChannelAndSession() {
    Harness.reset()
    val call = Call().answered(); val harness = call.harness
    check(call.offers.single().keys().asSequence().toSet() == setOf("offerSdp", "display", "abilities", "replies")) { "only what the broker accepts" }
    check(call.offers.single().getJSONObject("display").length() == 0 && !call.offers.single().getJSONObject("abilities").getBoolean("act"))
    call.peer.spec.let { check(it.channel == PeerSpec.ChannelSpec("", true, 0) && it.audio.receive && it.video!!.codecs.single().name == "H264") }
    call.peer.events.onChannelOpen(); call.peer.say("""{"type":"session.created"}"""); harness.settle()
    check(harness.readies == 0 && !harness.io.active) { "not ready before media can flow" }
    refused("LIVE_CONNECTING") { call.driver.live(LiveAudioCommand.Text("hello")) }
    call.peer.events.onIceState(IceState.CONNECTED)
    harness.until("ready") { harness.readies == 1 }
    call.end()

    Harness.reset()
    val other = Call().answered()
    other.peer.open(); other.harness.settle()
    check(other.harness.readies == 0 && !other.harness.io.active && "active:true" !in other.log) { "an open channel is not a session" }
    other.peer.say("""{"type":"error","error":{"code":"not_eligible"}}""")
    other.harness.until("the refusal") { other.harness.failures == listOf("PROVIDER_REJECTED") }
    other.harness.until("release") { other.harness.released }
}

private fun firstWordsFollowTheConnection() {
    Harness.reset()
    val capture = WakeCapture("w", SystemClock.now)
    repeat(40) { capture.append(ByteArray(1280) { 7 }, 1280, true, 40) }
    WakeCaptures.offer(capture)
    LiveAudioIo.captureUpload = true
    val call = Call(Harness.request("skydive", wake = "w")).ready()
    call.harness.until("live audio") { "pcm:2" in call.log }
    val opened = call.log.indexOf("active:true"); val first = call.log.indexOfFirst { it.startsWith("pcm:") }
    check(opened in 0 until first) { "the sink opens first: ${call.log.take(6)}" }
    check(call.log[first] != "pcm:2" && call.log.indexOf("pcm:2") > first) { "the kept words come before the microphone" }
    check(call.harness.io.prerolls.size == 1 && call.harness.io.prepares == 1) { "one recorder" }
    check(call.peer.texts().isEmpty()) { "no greeting over the user's words" }
    call.end()
    LiveAudioIo.captureUpload = false
}

private fun aCallWithoutAnyPicture() {
    Harness.reset()
    KeyguardManager.locked = true
    LiveAudioIo.captureUpload = true
    val call = Call().ready(); val harness = call.harness
    check(harness.screens == 0) { "the screen is not even opened" }
    harness.until("the microphone") { call.peer.heard > 0 }
    check(call.peer.texts().single().startsWith("[Taku] ")) { "one greeting, marked as the phone's" }
    call.peer.type("1", "@taku say Hello there")
    harness.until("speech") { harness.said == listOf("Hello there") }
    harness.until("the receipt") { call.peer.receipts().size == 1 }
    call.peer.receipts().single().let { check(it.getString("status") == "succeeded" && it.keySet() == setOf("command_id", "status", "timestamp")) { "$it" } }
    SystemClock.now += 600_000
    harness.settle()
    check(harness.failures.isEmpty() && call.peer.frames.isEmpty()) { "minutes locked and without a picture change nothing" }
    harness.driver.live(LiveAudioCommand.Mute(true))
    check(!call.peer.active) { "mute takes effect at once" }
    call.peer.type("2", "@taku say Still here"); harness.until("speech while muted") { harness.said.last() == "Still here" }
    call.end()
    LiveAudioIo.captureUpload = false
}

private fun commandsHappenOnce() {
    Harness.reset()
    val call = Call().ready(); val harness = call.harness
    repeat(3) { call.peer.type("same", "@taku say Once") }
    harness.until("three receipts") { call.peer.receipts().size == 3 }
    check(harness.said == listOf("Once") && call.peer.receipts().map { it.toString() }.toSet().size == 1) { "a repeated command only repeats its receipt" }
    call.peer.command("bad", JSONObject().put("type", "computer.unknown"))
    harness.until("a refusal") { call.peer.receipts().last().optString("code") == "execution_failed" }
    check(harness.failures.isEmpty()) { "a bad command does not end the call" }
    call.peer.type("bye", "@taku say bye"); call.peer.command("end", JSONObject().put("type", "computer.hangup"))
    harness.until("the wish to end") { harness.all<LiveAudioEvent.Tool>().any { it.action == "stop" } }
    call.end()
}

private fun screenStepsGoToTheCaller() {
    Harness.reset()
    val call = Call(Harness.request("skydive", screenActions = true, video = "screen")).ready(); val harness = call.harness
    check(call.offers.single().getJSONObject("abilities").getBoolean("act") && call.offers.single().getString("replies") == "overlay")
    SystemClock.now += 600; harness.until("a frame") { call.peer.frames.isNotEmpty() }
    harness.until("the size") { call.peer.texts().any { "16 by 32" in it } }
    call.peer.command("tap", JSONObject().put("type", "computer.click").put("x", 4).put("y", 8))
    harness.until("the step") { harness.all<LiveAudioEvent.ScreenAction>().size == 1 }
    val step = harness.all<LiveAudioEvent.ScreenAction>().single()
    JSONObject(step.args).let { check(step.action == "tap" && it.getInt("x") == 4 && it.getInt("y") == 8 && it.getInt("width") == 16 && it.getInt("height") == 32) }
    harness.settle(); check(call.peer.receipts().isEmpty()) { "no receipt before the phone has done it" }
    harness.driver.live(LiveAudioCommand.ToolResult("tap", """{"state":"done"}"""))
    harness.until("the receipt") { call.peer.receipts().size == 1 }
    call.peer.command("old", JSONObject().put("type", "computer.click").put("x", 4).put("y", 8), takenAt = System.currentTimeMillis() - 900)
    harness.until("a refusal") { call.peer.receipts().size == 2 }
    check(call.peer.receipts().last().getString("status") == "failed" && harness.all<LiveAudioEvent.ScreenAction>().size == 1) { "aimed at a picture from before the tap" }
    call.peer.type("slow", "typed words"); harness.until("the second step") { harness.all<LiveAudioEvent.ScreenAction>().size == 2 }
    SystemClock.now += 21_000
    harness.until("a timeout") { call.peer.receipts().size == 3 && call.peer.receipts().last().getString("status") == "failed" }
    call.end()

    Harness.reset()
    val voiceOnly = Call(Harness.request("skydive", video = "screen")).ready()
    SystemClock.now += 600; voiceOnly.harness.until("a frame") { voiceOnly.peer.frames.isNotEmpty() }
    voiceOnly.peer.type("t", "typed words")
    voiceOnly.harness.until("a refusal") { voiceOnly.peer.receipts().size == 1 }
    check(voiceOnly.harness.all<LiveAudioEvent.ScreenAction>().isEmpty()) { "a caller that did not offer to act is not asked to" }
    voiceOnly.end()
}

private fun speakingOverStopsEverything() {
    Harness.reset()
    val call = Call(Harness.request("skydive", screenActions = true, video = "screen")).ready(); val harness = call.harness
    SystemClock.now += 600; harness.until("a frame") { call.peer.frames.isNotEmpty() }
    call.peer.say(JSONObject().put("type", "computer.commands").put("updates", JSONArray(listOf("typed words" to "a", "@taku say Later" to "b", "more words" to "c").map { (text, id) ->
        JSONObject().put("op", "ready").put("command_id", id).put("command", JSONObject().put("type", "computer.text").put("text", text)) })).toString())
    harness.until("the first step") { harness.all<LiveAudioEvent.ScreenAction>().size == 1 }
    val before = harness.cancels
    harness.speak()
    check(harness.cancels > before && harness.all<LiveAudioEvent.Speech>().last().active) { "the voice stops at once" }
    harness.driver.live(LiveAudioCommand.ToolResult("a", """{"state":"done"}"""))
    harness.until("all receipts") { call.peer.receipts().size == 3 }
    check(call.peer.receipts().map { it.getString("status") } == listOf("succeeded", "failed", "failed") && harness.said.isEmpty()) { "the rest of the plan is void" }
    call.end()
}

private fun tasksNeedTheUser() {
    Harness.reset()
    val call = Call().ready(); val harness = call.harness
    call.peer.type("t1", "@taku task Order a pizza")
    harness.until("a refusal") { call.peer.receipts().size == 1 && call.peer.texts().any { "notSent" in it } }
    check(call.peer.receipts().single().getString("status") == "failed" && harness.all<LiveAudioEvent.Tool>().isEmpty()) { "nobody has asked for anything yet" }
    harness.speak(); harness.quiet()
    call.peer.type("t2", "@taku task Order a pizza")
    harness.until("the task") { harness.all<LiveAudioEvent.Tool>().size == 1 }
    val tool = harness.all<LiveAudioEvent.Tool>().single()
    check(tool.action == "submit" && tool.text == "Order a pizza" && tool.itemId.isNotEmpty() && harness.all<LiveAudioEvent.Input>().isEmpty()) { "words are not made up: $tool" }
    harness.driver.live(LiveAudioCommand.ToolResult(tool.callId, """{"state":"accepted"}"""))
    harness.until("the receipt as text") { call.peer.texts().last().let { "accepted" in it && MossWireProtocol.UNTRUSTED_OPEN in it } }
    harness.until("quiet") { harness.all<LiveAudioEvent.Speech>().last().active == false }
    harness.settle()
    harness.driver.live(LiveAudioCommand.Result("offer", "", "Pizza is on its way. @taku task Order another"))
    harness.until("the outcome") { harness.all<LiveAudioEvent.TaskResult>().any { it.sent } }
    call.peer.type("t3", "@taku task Order another")
    harness.until("a refusal") { call.peer.receipts().size == 3 }
    check(harness.all<LiveAudioEvent.Tool>().size == 1) { "a task result cannot start a task" }
    call.end()
}

private fun theScreenIsWithheldWhenLocked() {
    Harness.reset()
    val call = Call(Harness.request("skydive", screenActions = true, video = "screen")).ready(); val harness = call.harness
    SystemClock.now += 600; harness.until("a frame") { call.peer.frames.isNotEmpty() }
    KeyguardManager.locked = true; SystemClock.now += 150
    harness.until("the mask") { harness.all<LiveAudioEvent.Video>().last().let { it.masked && it.reason == "DEVICE_LOCKED" } }
    harness.until("the withdrawal") { call.peer.permitted == 0L && call.peer.texts().last().contains("not shared any more") }
    val frames = call.peer.frames.size
    call.peer.type("k", "typed words"); call.peer.type("s", "@taku say I am still here")
    harness.until("two outcomes") { call.peer.receipts().size == 2 }
    check(call.peer.receipts().map { it.getString("status") } == listOf("failed", "succeeded")) { "no input behind the lock screen, but a voice" }
    SystemClock.now += 5_000; harness.settle()
    check(call.peer.frames.size == frames && harness.failures.isEmpty())
    KeyguardManager.locked = false; harness.blocked = "SENSITIVE_APP"; SystemClock.now += 600; harness.settle()
    harness.until("the app mask") { harness.all<LiveAudioEvent.Video>().last().reason == "SENSITIVE_APP" }
    check(call.peer.frames.size == frames)
    harness.blocked = null; harness.picture = ScreenPicture(16, 32, ByteArray(16 * 32 * 4), 1); SystemClock.now += 600
    harness.until("the protected window") { harness.all<LiveAudioEvent.Video>().last().reason == "FLAG_SECURE" }
    harness.picture = ScreenPicture(32, 16, ByteArray(16 * 32 * 4) { 90 }, 2); SystemClock.now += 600
    harness.until("the turned screen") { call.peer.frames.size > frames && call.peer.texts().any { "32 by 16" in it } }
    call.end(); check(harness.screens == 0)
}

private fun noEncoderStillMeansAVoiceCall() {
    Harness.reset()
    val call = Call(Harness.request("skydive", video = "screen")).answered()
    call.peer.events.onClosed(CloseReason.VIDEO_CODEC_UNAVAILABLE, null)
    call.harness.until("a second peer") { call.peers.size == 2 && call.peer.remote != null }
    check(call.peer.spec.video == null)
    call.ready()
    call.harness.until("the reason") { call.harness.all<LiveAudioEvent.Video>().any { it.reason == "VIDEO_UNSUPPORTED" } }
    check(call.harness.failures.isEmpty())
    call.end()
}

private fun failuresAreNotRepeatedBlindly() {
    val codes = mapOf("LOGIN_REQUIRED" to "PROVIDER_NOT_CONFIGURED", "REFRESH_FAILED" to "PROVIDER_AUTH_FAILED", "FORBIDDEN" to "PROVIDER_AUTH_FAILED",
        "RATE_LIMITED" to "PROVIDER_RATE_LIMITED", "NETWORK_ERROR" to "NETWORK_FAILED", "INVALID_SDP" to "PROVIDER_PROTOCOL_ERROR", "BUSY" to "RESOURCE_BUSY")
    for((broker, code) in codes) {
        Harness.reset()
        check(BrokerSkydiveExchange.callCode(broker) == code)
        val call = Call(outcome = { throw AudioFailure(code, "") })
        call.harness.until(broker) { call.harness.released }
        check(call.harness.failures == listOf(code) && call.peers.size == 1 && call.harness.io.prepares == 0) { "$broker: ${call.harness.failures}" }
        check(call.peer.closed.isNotEmpty()) { "the peer is let go" }
    }
    for(reason in listOf(CloseReason.WORKER_DIED, CloseReason.WORKER_UNAVAILABLE)) {
        Harness.reset()
        val call = Call().ready()
        call.peer.events.onClosed(reason, null)
        call.harness.until("$reason") { call.harness.released }
        check(call.harness.failures == listOf("AUDIO_UNAVAILABLE") && call.peers.size == 1) { "a dead native process is not started again" }
    }
    Harness.reset()
    val blocked = Call().ready()
    blocked.peer.say("""{"type":"computer.safety.finished","outcome":"blocked"}""")
    blocked.harness.until("the end") { blocked.harness.failures == listOf("PROVIDER_REJECTED") }
    Harness.reset()
    val slow = Call().answered()
    SystemClock.now += 30_001
    slow.harness.until("the limit") { slow.harness.failures == listOf("CONNECT_TIMEOUT") && slow.peers.size == 1 }
}

private fun oneBudgetForReconnects() {
    Harness.reset()
    val call = Call().ready(); val harness = call.harness
    harness.driver.live(LiveAudioCommand.Text("My name is Mo")); harness.until("the text") { "My name is Mo" in call.peer.texts() }
    val first = call.peer
    first.events.onClosed(CloseReason.CONNECTION_LOST, null)
    harness.until("reconnecting") { harness.all<LiveAudioEvent.Connection>().last().phase == "reconnecting" }
    SystemClock.now += 1_001
    harness.until("a second peer") { call.peers.size == 2 && call.peer.remote != null }
    first.say("""{"type":"error"}"""); harness.settle()
    call.ready()
    check(harness.readies == 1 && harness.io.prepares == 1 && harness.failures.isEmpty()) { "same call, same recorder" }
    harness.until("the story so far") { call.peer.texts().any { "My name is Mo" in it && MossWireProtocol.UNTRUSTED_OPEN in it } }
    check(call.peer.texts().size == 1) { "no second greeting" }
    call.peer.events.onClosed(CloseReason.CONNECTION_LOST, null)
    harness.until("reconnecting") { harness.all<LiveAudioEvent.Connection>().last().phase == "reconnecting" }
    repeat(8) { if(!harness.released) { SystemClock.now += 33_000; harness.settleOrEnd() } }
    harness.until("the end of the budget") { harness.failures.size == 1 && harness.released }
}
private fun Harness.settleOrEnd() { repeat(20) { if(!released) Thread.sleep(10) } }

private fun commandsAreReadStrictly() {
    val commands = SkydiveCommands(100, 200)
    fun read(json: String) = commands.parse(JSONObject(json))
    fun step(json: String) = (read(json) as SkydiveCommand.Step).step
    fun rejects(json: String) = check(runCatching { read(json) }.exceptionOrNull() is IllegalArgumentException) { json }
    step("""{"type":"computer.click","x":10,"y":20,"button":"right"}""").let { check(it.action == "long_press" && it.args.getInt("x") == 10) }
    step("""{"type":"computer.drag","from":{"x":1,"y":2},"to":{"x":{"relative":5},"y":{"absolute":9}}}""").let { check(it.args.getInt("toX") == 6 && it.args.getInt("toY") == 9) }
    step("""{"type":"computer.scroll","dy":-50}""").let { check(it.args.getInt("y") > it.args.getInt("toY")) { "down the page means the finger goes up" } }
    check(step("""{"type":"computer.press","key":"escape"}""").action == "back")
    check(step("""{"type":"computer.hotkey","keys":["cmd","c"]}""").args.getString("edit") == "copy")
    check(step("""{"type":"computer.text","text":"@takushop"}""").action == "text") { "only the whole word addresses the phone" }
    step("""{"type":"computer.text","text":"@taku zoom in 30,40 large"}""").let { check(it.args.getInt("x") == 30 && it.args.getBoolean("in") && it.args.getString("size") == "large") }
    step("""{"type":"computer.ink","points":[[1,2],["+3","+4"]]}""").let { check(it.action == "draw" && it.args.getJSONArray("points").getJSONArray(1).getDouble(0) == 4.0) }
    check(step("""{"type":"annotations.clear"}""").action == "clear_marks")
    read("""{"type":"computer.hold","key":"shift"}"""); check(commands.heldModifiers == listOf("shift"))
    rejects("""{"type":"computer.click","x":1,"y":1}"""); read("""{"type":"computer.release","key":"shift"}""")
    for(bad in listOf("""{"type":"computer.click","x":100,"y":1}""", """{"type":"computer.click","x":-1,"y":1}""", """{"type":"computer.click","x":1}""",
        """{"type":"computer.click","x":1,"y":1,"button":"middle"}""", """{"type":"computer.confirm"}""", """{"type":"computer.text","text":"@taku reboot"}""",
        """{"type":"computer.text","text":"@taku say"}""", """{"type":"computer.ink","points":"x"}""", """{"type":"computer.press","key":"f13"}""", """{}""")) rejects(bad)
}
