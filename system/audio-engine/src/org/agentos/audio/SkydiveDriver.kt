// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.util.Log
import org.agentos.audio.realtime.CloseReason
import org.agentos.audio.realtime.DataFrame
import org.agentos.audio.realtime.FrameHandle
import org.agentos.audio.realtime.IceState
import org.agentos.audio.realtime.PeerEvents
import org.agentos.audio.realtime.PeerSpec
import org.agentos.audio.realtime.PeerStats
import org.agentos.audio.realtime.SendResult
import org.agentos.audio.realtime.VideoTrackPublisher
import org.agentos.audio.realtime.WebRtcPeerTransport
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID

/** Pixels in memory another process can read, and how to let go of them. */
internal class SharedPixels(val memory: Any, val release: () -> Unit)

/**
 * Skydive over WebRTC: the microphone and, while shared, the screen go out as media; everything else is
 * JSON on one data channel. The model never answers in sound. It types `@taku say …`, and the phone
 * speaks. Nor does it say what it heard, so a spoken request has no words here ([transcribes]).
 *
 * The call needs no picture. Without one the model is told that it sees nothing, and commands for the
 * screen are refused one by one while the conversation goes on.
 */
internal class SkydiveDriver(
    context: Context,
    request: AudioRequest,
    phone: LivePhone,
    private val peer: () -> WebRtcPeerTransport,
    private val shareMemory: (ByteArray) -> SharedPixels,
    private val exchange: (JSONObject) -> SkydiveExchange = ::BrokerSkydiveExchange,
    private val background: (() -> Unit) -> Unit = { Thread(it, "audio-skydive-offer").start() },
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val awakeNs: () -> Long = System::nanoTime,
) : LiveConversationDriver(context, request, "skydive", phone, CONNECT_TIMEOUT_MS) {
    /** One delivery of commands. Its receipts go back together, once every command has an outcome. */
    private class Batch(val updates: ArrayDeque<JSONObject>) { val receipts = JSONArray(); var broken = false; var overtaken = false }

    @Volatile private var transport: WebRtcPeerTransport? = null
    @Volatile private var pending: SkydiveExchange? = null
    /** False once the device turned out to have no encoder for the service's codec: the call is then voice only. */
    private var videoPossible = true
    private var iceConnected = false
    private var channelOpen = false
    private var created = false

    private var commands = SkydiveCommands(1, 1)
    private val batches = ArrayDeque<Batch>()
    private val receipts = object : LinkedHashMap<String, JSONObject>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>) = size > MAX_RECEIPTS
    }
    /** The command the phone is carrying out, by its id. */
    private var acting: String? = null
    private var waitUntil = 0L
    private var checking = false
    /** Wall time of the last thing that changed the screen, or of the moment it came into view. */
    private var screenChangedAt = 0L
    /** WebRTC reads the clock once when it starts and counts on from there; this is that reading. */
    private var clockApart = 0L
    private val startedUs = awakeNs() / 1000
    private var firstFrameAt = 0L

    private var epoch = 0L
    private var frameId = 0L
    private var lastFrameAt = 0L
    private var lastCheckAt = 0L
    /** What the model sees; null while it sees nothing. */
    private var lastPicture: ScreenPicture? = null
    private var lastPixels = ByteArray(0)
    /** The size the model was told, or null while it was told that it sees nothing. */
    private var shownSize: Pair<Int, Int>? = null

    override val transcribes = false
    override val answering get() = batches.isNotEmpty()

    override fun connect() {
        iceConnected = false; channelOpen = false; created = false
        batches.clear(); receipts.clear(); acting = null; waitUntil = 0; checking = false
        epoch = 0; lastPicture = null
        val picture = if(videoPossible) screen.picture() else null
        shownSize = picture?.let { it.width to it.height }
        commands = SkydiveCommands(picture?.width ?: 1, picture?.height ?: 1)
        screenChangedAt = wallMs()
        clockApart = wallMs() - awakeNs() / 1_000_000
        val opened = peer()
        transport = opened
        opened.prepare(PeerSpec(
            audio = PeerSpec.AudioSpec(sampleRate = 16_000, receive = true),
            video = if(videoPossible) PeerSpec.VideoSpec(listOf(PeerSpec.Codec("H264", mapOf("packetization-mode" to "1")))) else null,
            channel = PeerSpec.ChannelSpec("", ordered = true, negotiatedId = 0)), Events(connection, opened))
        opened.createOffer(OFFER_MS)
    }

    /** Hands every callback of one peer to the worker; those of a peer already replaced find nothing to do. */
    private inner class Events(private val owner: Long, private val from: WebRtcPeerTransport) : PeerEvents {
        private fun on(bytes: Int = 0, action: () -> Unit) = post(owner, bytes) { if(transport === from) action() }
        override fun onLocalOffer(sdp: String) = on { offer(owner, from, sdp) }
        override fun onIceState(state: IceState) = on { if(state == IceState.CONNECTED) { iceConnected = true; readyWhenComplete() } }
        override fun onChannelOpen() = on { channelOpen = true; readyWhenComplete() }
        override fun onData(message: DataFrame) = on(message.bytes.size) { if(!message.binary) receive(message.text) }
        override fun onStats(stats: PeerStats) = Unit
        override fun onAudioStarved(starvedMs: Long) { Log.w("AudioLive", "provider=skydive audioStarved ms=$starvedMs") }
        override fun onClosed(reason: CloseReason, detail: String?) = on { peerClosed(reason) }
    }

    private fun offer(owner: Long, from: WebRtcPeerTransport, sdp: String) {
        val operation = exchange(JSONObject().put("offerSdp", sdp)
            .put("display", shownSize?.let { (width, height) -> JSONObject().put("width", width).put("height", height) } ?: JSONObject())
            .put("abilities", JSONObject().put("speech", true).put("delegate", true).put("act", request.screenActions).put("annotate", request.screenActions))
            .put("replies", if(request.screenActions) "overlay" else "none"))
        pending = operation
        background {
            val answer = runCatching { operation.answer() }
            post(owner) {
                pending = null
                if(transport === from) from.setAnswer(answer.getOrElse {
                    throw it as? AudioFailure ?: AudioFailure("CONFIG_UNAVAILABLE", "The audio configuration service did not answer")
                })
            }
        }
    }

    private fun peerClosed(reason: CloseReason) {
        if(reason == CloseReason.VIDEO_CODEC_UNAVAILABLE && videoPossible) {
            // The voice does not depend on the picture.
            Log.w("AudioLive", "provider=skydive video=unavailable")
            videoPossible = false
            screen.stop("VIDEO_UNSUPPORTED")
            return connect()
        }
        throw AudioFailure(when(reason) {
            CloseReason.CONNECTION_LOST -> "NETWORK_FAILED"
            CloseReason.CHANNEL_CLOSED, CloseReason.REQUESTED -> "PROVIDER_DISCONNECTED"
            CloseReason.OFFER_TIMEOUT, CloseReason.NEGOTIATION_FAILED, CloseReason.VIDEO_CODEC_UNAVAILABLE -> "PROVIDER_PROTOCOL_ERROR"
            // Starting the native process again behind the user's back would hide a crash.
            CloseReason.WORKER_UNAVAILABLE, CloseReason.WORKER_DIED -> "AUDIO_UNAVAILABLE"
        }, "The live connection closed: $reason")
    }

    override fun disconnect() {
        pending?.close(); pending = null
        transport.also { transport = null }?.close(CloseReason.REQUESTED)
    }

    /** Media can flow, and the service has said that the session exists. Either alone loses the first words. */
    private fun readyWhenComplete() {
        if(connected || !iceConnected || !channelOpen || !created) return
        ready()
    }

    override fun introduce() {
        if(shownSize != null && !screen.visible()) tell(null)
        earlier(MAX_EARLIER)?.let { sendText("$PHONE Earlier in this conversation, for your information only. Do not answer this:\n" +
            MossWireProtocol.untrusted("context", it), byUser = false) }
    }

    override fun listening(active: Boolean) { transport?.audio?.setActive(active) }
    override fun sendAudio(bytes: ByteArray, count: Int) = transport?.audio?.write(bytes, count) == true
    override fun audioBacklog() = transport?.audio?.backlogBytes() ?: 0L

    private fun send(type: String, fields: JSONObject) {
        val event = DataFrame.text(fields.put("event_id", "evt_" + UUID.randomUUID().toString().replace("-", "")).put("type", type).toString())
        when(transport?.send(event)) {
            SendResult.ACCEPTED -> Unit
            SendResult.TOO_LARGE -> throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "A live message is too long")
            else -> throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        }
    }

    override fun sendText(text: String, byUser: Boolean) = send("input.text.append", JSONObject()
        .put("text", if(byUser || text.startsWith(PHONE)) text else "$PHONE $text").put("source", "typed").put("submission_id", UUID.randomUUID().toString()))

    private fun receive(message: String) {
        val event = runCatching { JSONObject(message) }.getOrElse { throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider sent an unreadable event") }
        when(event.optString("type")) {
            "session.created" -> { created = true; readyWhenComplete() }
            "error" -> throw AudioFailure(errorCode(event), "Live provider reported an error")
            "session.closed" -> {
                val failed = !connected || (event.optJSONObject("error") != null || event.optString("reason").endsWith("_error"))
                throw AudioFailure(if(failed) errorCode(event) else "PROVIDER_DISCONNECTED", "Live provider closed the session")
            }
        }
        if(!connected) return
        when(event.optString("type")) {
            "computer.safety.started" -> checking = true
            "computer.safety.finished" -> {
                if(event.optString("outcome") == "blocked") throw AudioFailure("PROVIDER_REJECTED", "Live provider blocked the request")
                checking = false
            }
            "computer.commands" -> {
                val updates = event.optJSONArray("updates") ?: throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider sent commands without updates")
                val batch = ArrayDeque<JSONObject>()
                for(i in 0 until updates.length()) updates.optJSONObject(i)?.takeIf { it.optString("op") == "ready" }?.let(batch::addLast)
                if(batch.isEmpty()) return
                if(batches.size >= MAX_BATCHES) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider sent too many commands")
                batches.addLast(Batch(batch))
                carryOut()
            }
            "annotations.clear" -> if(request.screenActions && screen.visible()) callScreen("clear-${UUID.randomUUID()}", commands.clearMarks())
            "computer.label.updated" -> (SkydiveCommands.displayText(event) ?: event.optJSONObject("label")?.let(SkydiveCommands::displayText))?.let(::show)
        }
    }

    private fun errorCode(event: JSONObject): String {
        val source = event.optJSONObject("error") ?: event
        val code = listOf("code", "type", "reason").joinToString(" ") { source.optString(it) }.lowercase()
        return when {
            "rate_limit" in code || "quota" in code -> "PROVIDER_RATE_LIMITED"
            "auth" in code || "forbidden" in code -> "PROVIDER_AUTH_FAILED"
            else -> "PROVIDER_REJECTED"
        }
    }

    /** Words for the screen reach the user even when nothing can be drawn on it. */
    private fun show(text: String) {
        if(request.screenActions && screen.visible()) callScreen("label-${UUID.randomUUID()}", commands.label(text)) else say(text.take(SkydiveCommands.MAX_SPOKEN))
    }

    override fun tick(now: Long) {
        publish(now)
        carryOut()
    }

    /** Takes commands one after another; stops while the phone is busy with one. */
    private fun carryOut() {
        while(acting == null && wallMs() >= waitUntil) {
            val batch = batches.peekFirst() ?: return
            val update = batch.updates.pollFirst()
            if(update == null) {
                batches.removeFirst()
                if(batch.receipts.length() > 0) send("computer.command.results",
                    JSONObject().put("results", batch.receipts).put("held_modifiers", JSONArray(commands.heldModifiers)))
                continue
            }
            val id = update.optString("command_id")
            val command = update.optJSONObject("command")
            if(id.isBlank() || id.length > MossWireProtocol.CALL_ID_CHARS || command == null) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider sent an incomplete command")
            // The service repeats what it has no receipt for. Nothing may happen twice.
            val known = receipts[id]
            if(known != null) { batch.receipts.put(known); batch.broken = batch.broken || known.optString("status") != "succeeded"; continue }
            val refusal = refusal(update, command, batch)
            if(refusal != null) { conclude(id, refusal); continue }
            try { perform(id, commands.parse(command)) } catch(error: IllegalArgumentException) {
                commands.discardDrag()
                conclude(id, (error as? SkydiveRejected)?.message ?: "an unsupported or incomplete command")
            }
        }
    }

    /** Whatever the model planned before the user said something else is void. The step under way ends by itself. */
    override fun answerInterrupted() {
        batches.forEach { it.overtaken = true }
        waitUntil = 0
    }

    /** Why [command] must not happen now, or null. */
    private fun refusal(update: JSONObject, command: JSONObject, batch: Batch): String? {
        if(checking) return "the service was still checking"
        if(batch.overtaken) return "the user said something else"
        if(commands.independent(command)) return null
        if(batch.broken) return "an earlier command did not work"
        if(!commands.aimed(command)) return null
        if(!screen.visible()) return "the screen is not shared right now"
        val taken = update.optLong("input_video_capture_ntp_ms")
        if(taken <= 0) return "it came without the time of the picture"
        val capturedAt = phoneTime(taken - NTP_EPOCH_MS)
        return if(capturedAt < screenChangedAt || capturedAt < wallMs() - AIMED_WITHIN_MS) "the screen has changed since that picture" else null
    }

    /**
     * WebRTC's clock stands still while the phone sleeps and ignores corrections; this is the same moment on
     * the phone's clock. The model cannot have seen a picture before the first one or from the future, so a
     * time that cannot be right is replaced by a likely one.
     */
    private fun phoneTime(captured: Long): Long {
        val now = wallMs()
        val possible = firstFrameAt - CLOCK_SLACK_MS..now + CLOCK_SLACK_MS
        return listOf(captured + (now - awakeNs() / 1_000_000 - clockApart), captured).firstOrNull { it in possible } ?: (now - USUAL_DELAY_MS)
    }

    private fun perform(id: String, command: SkydiveCommand) {
        when(command) {
            is SkydiveCommand.Step -> { acting = id; callScreen(id, command.step) }
            is SkydiveCommand.Say -> { say(command.text); conclude(id) }
            is SkydiveCommand.Task -> {
                val asked = input != null
                // The service allows a receipt no words; what became of the task follows as text.
                callAgent(TASK_CALL + id, JSONObject().put("action", "submit").put("text", command.prompt))
                conclude(id, if(asked) null else "the user did not ask for it")
            }
            is SkydiveCommand.Wait -> { waitUntil = wallMs() + command.millis; conclude(id) }
            SkydiveCommand.Nothing -> conclude(id)
            SkydiveCommand.Hangup -> { callAgent(TASK_CALL + id, JSONObject().put("action", "stop")); conclude(id) }
        }
    }

    /** Records the outcome of command [id]. The service ends the session over a receipt with any other field. */
    private fun conclude(id: String, problem: String? = null) {
        val receipt = JSONObject().put("command_id", id).put("status", if(problem == null) "succeeded" else "failed")
            .put("timestamp", awakeNs() / 1000 - startedUs)
        if(problem != null) {
            receipt.put("code", "execution_failed")
            Log.i("AudioLive", "provider=skydive command refused: $problem")
        }
        receipts[id] = receipt
        batches.peekFirst()?.let { batch -> batch.receipts.put(receipt); if(problem != null) batch.broken = true }
    }

    override fun sendResult(callId: String, action: String, result: JSONObject) {
        if(callId == acting) {
            acting = null
            val done = result.optString("state") == "done"
            if(done && action !in MARKS) screenChangedAt = wallMs()
            if(!done) commands.discardDrag()
            return conclude(callId, if(done) null else result.optString("message").ifBlank { "the phone did not do it" })
        }
        if(callId.startsWith(TASK_CALL) && action != "stop")
            sendText("$PHONE Answer of the background agent to your last request:\n" + MossWireProtocol.untrusted("task_result", result.toString()), byUser = false)
    }

    /** Sends the screen while it may be seen, and tells the model when that changes. */
    private fun publish(now: Long) {
        val video = transport?.video ?: return
        if(!videoPossible) return screen.stop("VIDEO_UNSUPPORTED")
        if(lastPicture != null && (!screen.shared || now - lastCheckAt >= CHECK_MS)) {
            lastCheckAt = now
            if(!screen.visible()) return withdraw(video)
        }
        if(now - lastFrameAt < FRAME_MS) return
        lastFrameAt = now
        // The screen can lock while its picture is being taken.
        val picture = screen.picture() ?: return if(lastPicture != null && !screen.visible()) withdraw(video) else Unit
        if(lastPicture == null) {
            video.permit(++epoch)
            screenChangedAt = wallMs()
            if(epoch == 1L) firstFrameAt = screenChangedAt
        }
        if(picture !== lastPicture) lastPixels = picture.i420()
        lastPicture = picture
        tell(picture.width to picture.height)
        // Also when nothing moved: the service judges commands by the time of the newest picture.
        val pixels = shareMemory(lastPixels)
        video.publish(FrameHandle(++frameId, epoch, picture.width, picture.height, 0, awakeNs(), pixels.memory) { pixels.release() })
    }

    private fun withdraw(video: VideoTrackPublisher) {
        video.revoke(epoch)
        lastPicture = null; lastPixels = ByteArray(0)
        tell(null)
    }

    private fun tell(size: Pair<Int, Int>?) {
        if(size == shownSize) return
        shownSize = size
        if(size != null) commands = SkydiveCommands(size.first, size.second)
        sendText("$PHONE " + (if(size == null) "The screen is not shared any more. You cannot see it now."
            else "You see the screen now, ${size.first} by ${size.second} image pixels.") + " Do not answer this.", byUser = false)
    }

    private companion object {
        /** From the start of the call to the first ready; the broker and the offer have their own, shorter limits. */
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val OFFER_MS = 10_000L
        const val FRAME_MS = 500L
        /** How soon a lock or a protected app takes the screen away from the model. */
        const val CHECK_MS = 100L
        const val CLOCK_SLACK_MS = 1_000L
        const val USUAL_DELAY_MS = 1_000L
        /** The model decided on what it saw at most this long ago. */
        const val AIMED_WITHIN_MS = 8_000L
        const val NTP_EPOCH_MS = 2_208_988_800_000L
        const val MAX_RECEIPTS = 512
        const val MAX_BATCHES = 32
        const val MAX_EARLIER = 6_000
        const val TASK_CALL = "skydive-"
        /** Starts what the phone itself reports; the instructions the broker sends say so. */
        const val PHONE = "[Taku]"
        val MARKS = setOf(LiveScreenStep.DRAW, LiveScreenStep.CLEAR_MARKS)
    }
}
