// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.SystemClock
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
import kotlin.math.abs

/** Pixels in memory another process can read, and how to let go of them. */
internal class SharedPixels(val memory: Any, val release: () -> Unit)

/**
 * Skydive over WebRTC: the microphone and, while shared, the screen go out as media; everything else is
 * JSON on one data channel. The model never answers in sound. It types `@taku say …`, and the phone
 * speaks. Nor does it say what it heard, so a spoken request has no words here ([transcribes]).
 *
 * The call needs no picture of the screen. Without one the model is told that it sees nothing, and commands for the
 * screen are refused one by one while the conversation goes on. The service answers only while video arrives, though,
 * so a blank picture takes the place of the screen meanwhile ([publishBlank]).
 */
internal class SkydiveDriver(
    context: Context,
    request: AudioRequest,
    phone: LivePhone,
    /** The sign-in this call was opened with. Every connection presents it; the broker refuses it once the account has changed. */
    private val authorization: String,
    private val peer: () -> WebRtcPeerTransport,
    private val shareMemory: (ByteArray) -> SharedPixels,
    private val exchange: (JSONObject) -> SkydiveExchange = ::BrokerSkydiveExchange,
    private val background: (() -> Unit) -> Unit = { Thread(it, "audio-skydive-offer").start() },
    private val awakeNs: () -> Long = System::nanoTime,
) : LiveConversationDriver(context, request, "skydive", phone, CONNECT_TIMEOUT_MS) {
    /**
     * One delivery of commands. Its receipts go back together, once every command has an outcome. The service
     * does not say what it answers, so that is settled on arrival: [turn], unless something else was sent since
     * the user spoke, [revision], the last correction the service knew of, [view], what the model saw, and [newest],
     * the last picture sent by then.
     */
    private class Batch(val updates: ArrayDeque<JSONObject>, val turn: Turn?, val revision: Long, val view: Long, val newest: Long, val arrivedAt: Long) {
        /** The time the command being carried out names, on the clock of [Sent.capturedAt]; null when it names none. */
        var named: Long? = null
        /** What that command was decided on; null when it names no picture that was sent. */
        var picture: Sent? = null
        val receipts = JSONArray()
        /** Commands whose outcome is not known yet. */
        val waiting = HashSet<String>()
        var broken = false
        /** Something here was done on the phone or handed on, so the receipts tell the model something new. */
        var acted = false

        fun take(receipt: JSONObject) {
            receipts.put(receipt)
            if(receipt.optString("status") != "succeeded") broken = true
        }
    }
    /** Text the service has not accepted yet. [revision] is the correction it carries, or null for the phone's own. */
    private class Unaccepted(val sentAt: Long, val revision: Long?)
    private class Look(val x: Int, val y: Int, val until: Long)
    /** [picture] as it goes out, with [look] drawn over it. */
    private class Prepared(val picture: ScreenPicture, val look: Look?, val pixels: ByteArray)
    /**
     * One picture the service was sent, at [capturedAt] on the clock it names pictures by. The same picture is sent
     * again while nothing moves: [sentAt] then tells what the model has heard by, [takenAt] how old the picture is.
     * [epoch] came into view at [epochAt], on the clock of [capturedAt].
     */
    private class Sent(val id: Long, val capturedAt: Long, val sentAt: Long, val takenAt: Long, val epoch: Long, val epochAt: Long)
    /**
     * Whether media flows on one connection. Its callbacks [change] that at once; the worker [follow]s in turn. Until it
     * has, and also when media flows again meanwhile, nothing is [flowing]: what the worker still believes is out of date.
     */
    private class MediaFlow {
        /** Compared by identity: flowing again is a new stretch. */
        class Stretch(val flows: Boolean)

        @Volatile private var latest = Stretch(false)
        /** The stretch the worker acts on. */
        private var followed = latest
        /** Asked by the worker only. */
        val flowing get() = followed.flows && followed === latest

        /** The new stretch, or null when nothing changed. Once this has returned, nothing starts [whileFlowing] under the old one. */
        @Synchronized fun change(flows: Boolean): Stretch? = if(flows == latest.flows) null else Stretch(flows).also { latest = it }
        fun follow(stretch: Stretch) { followed = stretch }
        /** Does [action] unless media stopped flowing, which cannot happen in the middle of it. */
        @Synchronized fun whileFlowing(action: () -> Unit): Boolean = flowing.also { if(it) action() }
    }

    @Volatile private var transport: WebRtcPeerTransport? = null
    @Volatile private var pending: SkydiveExchange? = null
    /** False once the device turned out to have no encoder for the service's codec: the call is then voice only. */
    private var videoPossible = true
    /** One per connection, so that a peer already replaced changes nothing here. */
    private var media = MediaFlow()
    private var channelOpen = false
    private var created = false

    private var commands = SkydiveCommands(1, 1)
    private val batches = ArrayDeque<Batch>()
    private val receipts = object : LinkedHashMap<String, JSONObject>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>) = size > MAX_RECEIPTS
    }
    /** Commands under way, by id, with every batch that wants the receipt. */
    private val underWay = HashMap<String, MutableList<Batch>>()
    /** The command that occupies the screen, by its id. */
    private var acting: String? = null
    private var waitUntil = 0L
    private var checking = false
    private val unaccepted = LinkedHashMap<String, Unaccepted>()
    /** Counts what the user said over or after a plan. Commands from before the latest one are void. */
    private var revision = 0L
    /** From when on a decision can have taken the latest correction into account. */
    private var correctedAt = 0L
    /** What the phone has to say, held back while the user waits for an answer of their own. */
    private val reports = ArrayDeque<String>()
    private var answeredTurn: Turn? = null
    private var askedAt = 0L
    private var lastAnswerAt = 0L
    /** When the last step that can have changed the screen was done. */
    private var screenChangedAt = 0L
    /** From [PeerEvents.onFrameClock]. Until the peer has told, no time names a picture. */
    private var clockApart = 0L
    private val startedUs = awakeNs() / 1000
    private val sent = ArrayDeque<Sent>()
    /** When blank pictures were sent, on the same clock. They are no [sent] ones: nothing can be decided on them. */
    private val blanks = ArrayDeque<Long>()
    /** Words handed over to be drawn, by call, until it is known whether they were. */
    private val labels = HashMap<String, String>()

    /** The newest permission on this connection, for the blank picture or for one view of the screen. */
    private var epoch = 0L
    /** The size of the screen in the view [epoch] permits, or null when it permits none. */
    private var viewSize: Pair<Int, Int>? = null
    /** The epoch the model was sent a picture of, 0 before the first one. [view] tells whether it still counts. */
    private var shown = 0L
    /** Whether [epoch] permits the blank picture, and so nothing of the screen. */
    private var blank = false
    private var nextBlankAt = 0L
    /** When [epoch] came into view, on the clock the service names pictures by. */
    private var epochAt = 0L
    /** The permission [epoch] stands for. */
    private var grant = 0L
    /**
     * The last picture the transport has accepted, blank ones included; one still being sent does not count, for no command can be about it yet.
     * Also read as a message arrives, before its turn on the worker.
     */
    @Volatile private var frameId = 0L
    private var lastFrameAt = 0L
    private var lastCheckAt = 0L
    /** What the model sees of this view: the last picture the transport has accepted. Null while it sees nothing. */
    private var lastPicture: ScreenPicture? = null
    private var prepared: Prepared? = null
    private var look: Look? = null
    /** The size the model was told, or null while it was told that it sees nothing. */
    private var toldSize: Pair<Int, Int>? = null

    /** What the peer last said about its media, and when it was last asked. */
    @Volatile private var stats: PeerStats? = null
    private var sampledAt = 0L
    @Volatile private var closedBy = CloseReason.REQUESTED

    override val transcribes = false
    override val answering get() = batches.isNotEmpty() || reports.isNotEmpty()

    override fun connect() {
        media = MediaFlow(); channelOpen = false; created = false
        batches.clear(); receipts.clear(); underWay.clear(); acting = null; waitUntil = 0; checking = false
        unaccepted.clear(); reports.clear(); answeredTurn = null; correctedAt = 0
        epoch = 0; viewSize = null; shown = 0; lastPicture = null; prepared = null; look = null; toldSize = null; sent.clear(); labels.clear()
        blank = false; blanks.clear(); nextBlankAt = 0
        stats = null; sampledAt = 0; closedBy = CloseReason.REQUESTED
        commands = SkydiveCommands(1, 1)
        screenChangedAt = 0
        clockApart = 0
        val opened = peer()
        transport = opened
        opened.prepare(PeerSpec(
            audio = PeerSpec.AudioSpec(sampleRate = 16_000, receive = true),
            video = if(videoPossible) PeerSpec.VideoSpec(listOf(PeerSpec.Codec("H264", mapOf("packetization-mode" to "1")))) else null,
            channel = PeerSpec.ChannelSpec("", ordered = true, negotiatedId = 0)), Events(connection, opened, media))
        opened.createOffer(OFFER_MS)
    }

    /** Hands every callback of one peer to the worker; those of a peer already replaced find nothing to do. */
    private inner class Events(private val owner: Long, private val from: WebRtcPeerTransport, private val media: MediaFlow) : PeerEvents {
        private fun on(bytes: Int = 0, action: () -> Unit) = post(owner, bytes) { if(transport === from) action() }
        override fun onFrameClock(apartMs: Long) = on { clockApart = apartMs }
        override fun onLocalOffer(sdp: String) = on { offer(owner, from, sdp) }
        /** Takes effect at once, for whatever the worker is preparing meanwhile. */
        private fun change(flows: Boolean) = media.change(flows)?.also { if(!flows) from.video.revoke() }
        override fun onIceState(state: IceState) { change(state == IceState.CONNECTED)?.let { stretch -> on { mediaChanged(stretch) } } }
        override fun onChannelOpen() = on { channelOpen = true; readyWhenComplete() }
        override fun onData(message: DataFrame) = frameId.let { seen -> on(message.bytes.size) { if(!message.binary) receive(message.text, seen) } }
        override fun onStats(stats: PeerStats) = on { this@SkydiveDriver.stats = stats }
        override fun onAudioStarved(starvedMs: Long) { Log.w("AudioLive", "provider=skydive audioStarved ms=$starvedMs") }
        override fun onClosed(reason: CloseReason, detail: String?) { change(false); on { peerClosed(reason) } }
    }

    private fun offer(owner: Long, from: WebRtcPeerTransport, sdp: String) {
        val operation = exchange(JSONObject().put("authorization", authorization).put("offerSdp", sdp)
            // Nothing is captured before the connection is ready; a message tells the model when it sees the screen.
            .put("display", JSONObject())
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
        closedBy = reason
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
        val ended = transport.also { transport = null } ?: return
        ended.close(CloseReason.REQUESTED)
        // Tells a silent microphone or a stopped video from a service that does not answer.
        Log.i("AudioLive", "provider=skydive connection ended reason=$closedBy " + (stats?.run {
            "audioPacketsSent=$audioPacketsSent audioEnergy=$audioEnergy videoFramesSent=$videoFramesSent"
        } ?: "media=unsampled"))
    }

    /**
     * The connection can falter and recover by itself. Until it has, nobody sees the screen: the capture ends, and the
     * model is to be sent a picture under a new permission before it may act again.
     */
    private fun mediaChanged(stretch: MediaFlow.Stretch) {
        media.follow(stretch)
        if(!connected) return readyWhenComplete()
        screen.connected(stretch.flows)
        if(!stretch.flows) transport?.video?.let(::withdraw)
    }

    override fun reachable() = media.flowing

    /** Media can flow, and the service has said that the session exists. Either alone loses the first words. */
    private fun readyWhenComplete() {
        if(connected || !media.flowing || !channelOpen || !created) return
        ready()
    }

    override fun introduce() {
        earlier(MAX_EARLIER)?.let { sendText("Earlier in this conversation, for your information only. Do not answer this:\n" + MossWireProtocol.untrusted("context", it), from = null) }
    }

    /** The words after "Hey Taku" ask for something like any others, also when the user says nothing more. */
    override fun openingWords() { spokenBefore(); askedAt = SystemClock.elapsedRealtime() }

    override fun sendNotes() { takeNotes()?.let { sendText("Task progress, for your information only. Do not answer this:\n$it", from = null) } }

    override fun listening(active: Boolean) { transport?.audio?.setActive(active) }
    override fun sendAudio(bytes: ByteArray, count: Int) = transport?.audio?.write(bytes, count) == true
    override fun audioBacklog() = transport?.audio?.backlogBytes() ?: 0L
    override fun screenWithdrawn() { transport?.video?.revoke() }

    /** Returns the id under which the service refers to this event. */
    private fun send(type: String, fields: JSONObject): String {
        val id = "evt_" + UUID.randomUUID().toString().replace("-", "")
        val event = DataFrame.text(fields.put("event_id", id).put("type", type).toString())
        when(transport?.send(event)) {
            SendResult.ACCEPTED -> Unit
            SendResult.TOO_LARGE -> throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "A live message is too long")
            else -> throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        }
        return id
    }

    private fun append(text: String, correction: Long?) {
        val id = send("input.text.append", JSONObject().put("text", text).put("source", "typed").put("submission_id", UUID.randomUUID().toString()))
        unaccepted[id] = Unaccepted(SystemClock.elapsedRealtime(), correction)
    }

    override fun sendText(text: String, from: Turn?) {
        if(from == null) { reports.addLast(text); return report(SystemClock.elapsedRealtime()) }
        append(text, revision)
        askedAt = SystemClock.elapsedRealtime()
        // The picture an answer refers to can be the last one from before the text.
        correctedAt = askedAt - FRAME_MS
    }

    /** The user is speaking, or has asked something that nothing answered yet. */
    private fun userWaits(now: Long) = io.speaking || input != null && input !== answeredTurn && now - askedAt < ANSWER_WITHIN_MS

    /**
     * Sends what the phone has to say, once no answer to the user is on its way. From then on commands may answer
     * the phone, and the service would not say so: none of them counts as asked for by the user any more. This is
     * the only way for the phone's own words to the model. While the connection falters they wait: nobody would
     * accept them in time.
     */
    private fun report(now: Long) {
        // Until the first picture of a view has gone out there is nothing new to say about what the model sees.
        val size = if(viewSize != null && lastPicture == null) toldSize else lastPicture?.let { it.width to it.height }
        if(!media.flowing || reports.isEmpty() && size == toldSize || userWaits(now) || input != null && now - lastAnswerAt < ANSWER_PAUSE_MS) return
        if(size != toldSize) {
            if(!tell((if(size == null) "The screen is not shared any more. You cannot see it now."
                else "You see the screen now, ${size.first} by ${size.second} image pixels.") + " Do not answer this.")) return
            toldSize = size
        }
        while(reports.isNotEmpty()) { if(!tell(reports.first())) return; reports.removeFirst() }
    }

    /** False when the connection falters: nothing was sent then, and the user's request still stands. */
    private fun tell(text: String) = media.whileFlowing { append("$PHONE $text", null); releaseInput() }

    /** [seen] is the last picture that was sent before [message] arrived. */
    private fun receive(message: String, seen: Long) {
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
                // What arrives before a correction was accepted was decided without it.
                val known = unaccepted.values.firstNotNullOfOrNull { it.revision }?.minus(1) ?: revision
                if(known == revision) { answeredTurn = input; lastAnswerAt = SystemClock.elapsedRealtime() }
                batches.addLast(Batch(batch, input, known, view(), seen, SystemClock.elapsedRealtime()))
                carryOut()
            }
            "input.accepted" -> unaccepted.remove(event.optString("client_event_id"))
            "annotations.clear" -> if(request.screenActions && view() != 0L) callScreen("clear-${UUID.randomUUID()}", commands.clearMarks(), input, grant, sent.last().takenAt)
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
        if(!request.screenActions || view() == 0L) return say(text.take(SkydiveCommands.MAX_SPOKEN), input)
        val id = "label-${UUID.randomUUID()}"
        labels[id] = text
        callScreen(id, commands.label(text), input, grant, sent.last().takenAt)
    }

    override fun tick(now: Long) {
        if(unaccepted.values.firstOrNull()?.let { now - it.sentAt >= ACCEPT_MS } == true) throw AudioFailure("NETWORK_FAILED", "Live provider did not take the input")
        // The model hears what was said before the connection only after the user has said it.
        if(io.speaking || io.catchingUp) askedAt = now
        // An answer is over at some point. What the model does long after it, the user did not ask for.
        if(input != null && !io.speaking && batches.isEmpty() && now - maxOf(askedAt, lastAnswerAt) >= ANSWER_WITHIN_MS) releaseInput()
        if(now - sampledAt >= STATS_MS) { sampledAt = now; transport?.sampleStats() }
        publish(now)
        carryOut()
        report(now)
    }

    /** Takes commands one after another; stops while the phone is busy with one. */
    private fun carryOut() {
        while(true) {
            sendReceipts()
            if(acting != null || SystemClock.elapsedRealtime() < waitUntil) return
            val batch = next() ?: return
            val update = batch.updates.removeFirst()
            val id = update.optString("command_id")
            val command = update.optJSONObject("command")
            if(id.isBlank() || id.length > MossWireProtocol.CALL_ID_CHARS - TASK_CALL.length || command == null) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider sent an incomplete command")
            // The service repeats what it has no receipt for. Nothing may happen twice.
            val known = receipts[id]
            if(known != null) { batch.take(known); continue }
            batch.waiting += id
            underWay[id]?.let { it += batch; continue }
            underWay[id] = mutableListOf(batch)
            val refusal = refusal(update, command, batch)
            if(refusal != null) { conclude(id, refusal, batch); continue }
            try { perform(id, commands.parse(command), batch) } catch(error: IllegalArgumentException) {
                commands.discardDrag()
                conclude(id, (error as? SkydiveRejected)?.message ?: "an unsupported or incomplete command", batch)
            }
        }
    }

    private fun sendReceipts() {
        for(batch in batches.filter { it.updates.isEmpty() && it.waiting.isEmpty() }) {
            batches.remove(batch)
            send("computer.command.results", JSONObject().put("results", batch.receipts).put("held_modifiers", JSONArray(commands.heldModifiers)))
            // The model goes on from what came of its commands, no longer from the user's words alone.
            if(batch.acted && input === batch.turn) releaseInput()
        }
    }

    /** Commands keep their order. Only what depends on nothing before it passes one whose outcome is still open. */
    private fun next(): Batch? {
        var held = false
        for(batch in batches) {
            val command = batch.updates.peekFirst() ?: continue
            if(command.optJSONObject("command")?.let(commands::independent) == true) return batch
            if(!held && batch.waiting.isEmpty()) return batch
            held = true
        }
        return null
    }

    /**
     * Whatever the model planned before the user said something else is void. The step under way ends by itself,
     * and so does a task Taku Agent already knows of; one it has not been told about never happens.
     */
    override fun answerInterrupted() {
        revision++
        correctedAt = SystemClock.elapsedRealtime()
        waitUntil = 0
        labels.clear()
        for(id in underWay.keys.toList()) if(withdrawCall(TASK_CALL + id)) conclude(id, OVERTAKEN)
    }

    /** Why [command] must not happen now, or null. */
    private fun refusal(update: JSONObject, command: JSONObject, batch: Batch): String? {
        val taken = update.optLong("input_video_capture_ntp_ms")
        val at = if(taken > 0) taken - NTP_EPOCH_MS - clockApart else null
        val picture = at?.let { named(it, batch.newest) }
        batch.named = at; batch.picture = picture
        if(checking) return "the service was still checking"
        // What names no picture and arrives right after the user spoke was still planned before.
        if(batch.revision != revision || (picture?.sentAt ?: (batch.arrivedAt - PLANNED_WITHIN_MS)) < correctedAt) return OVERTAKEN
        if(commands.independent(command)) return null
        if(batch.broken) return "an earlier command did not work"
        if(at != null) when {
            // Decided on the blank picture, so on nothing. That holds only while there still is nothing to see.
            blankAt(at) -> if(lastPicture != null) return BEFORE_SHARING
            picture == null -> if(!commands.opensApp(command)) return NOT_A_PICTURE else if(beforeView(at)) return OTHER_VIEW
            picture.epoch != epoch -> return OTHER_VIEW
        }
        if(picture == null && commands.opensApp(command)) {
            // An app is opened by its name, wherever things are on the screen: the newest picture of this view will do.
            // What can have been decided before this view was refused above.
            batch.picture = sent.lastOrNull { it.id <= batch.newest && it.epoch == batch.view }
        }
        if(!commands.aimed(command)) return null
        unseen(batch)?.let { return it }
        if(picture == null) return NO_PICTURE
        return when {
            picture.takenAt < screenChangedAt -> CHANGED_SINCE
            picture.takenAt < SystemClock.elapsedRealtime() - AIMED_WITHIN_MS -> TOO_OLD
            else -> null
        }
    }

    /** The view the model has a picture of and that is still there, or 0. */
    private fun view(): Long = if(stillInView()) shown else 0

    /** Why [batch] must not touch or examine the screen, or null: the model has to have decided on the view it has now. */
    private fun unseen(batch: Batch): String? = when {
        !screen.visible() -> NOT_SHARED
        batch.view == 0L || batch.view != view() -> NOT_SEEN
        else -> null
    }

    /**
     * The picture the service names by the time [at] which it was captured, or null when that is not certain. WebRTC's
     * clock stands still while the phone sleeps and ignores corrections, so the names are compared on that clock. Up to
     * [newest] the service had been sent them; no later one can be meant. The very time names its picture, unless several
     * were sent with it, under whatever permission; one a little off does so only if a single picture is that close and
     * was in view by then. A time that can mean a blank picture names none. It is not replaced by a guess.
     */
    private fun named(at: Long, newest: Long): Sent? {
        if(blankAt(at)) return null
        val exact = sent.filter { it.capturedAt == at }
        if(exact.isNotEmpty()) return exact.singleOrNull()?.takeIf { it.id <= newest }
        return sent.singleOrNull { it.id <= newest && abs(it.capturedAt - at) <= CLOCK_SLACK_MS }?.takeIf { at >= it.epochAt }
    }

    /** Whether [at] is from before [epoch] came into view, or can mean a picture of an earlier one, whichever that is. */
    private fun beforeView(at: Long) = at < epochAt || sent.any { it.epoch != epoch && abs(it.capturedAt - at) <= CLOCK_SLACK_MS }

    private fun blankAt(at: Long) = blanks.any { abs(it - at) <= CLOCK_SLACK_MS }

    private fun perform(id: String, command: SkydiveCommand, batch: Batch) {
        when(command) {
            is SkydiveCommand.Step -> {
                unseen(batch)?.let { throw SkydiveRejected(it) }
                val picture = batch.picture ?: throw SkydiveRejected(NO_PICTURE)
                acting = id; batch.acted = true
                callScreen(id, command.step, batch.turn, grant, picture.takenAt)
            }
            is SkydiveCommand.Say -> { say(command.text, batch.turn); conclude(id) }
            is SkydiveCommand.Task -> {
                // Nothing is done yet: the receipt waits for what Taku Agent, or the user it asks, decides.
                batch.acted = true
                callAgent(TASK_CALL + id, JSONObject().put("action", "submit").put("text", command.prompt), batch.turn, MossWireProtocol.ASYNC_TOOL_MS)
            }
            is SkydiveCommand.Look -> {
                unseen(batch)?.let { throw SkydiveRejected(it) }
                look = Look(command.x, command.y, SystemClock.elapsedRealtime() + LOOK_MS)
                lastFrameAt = 0
                conclude(id)
            }
            is SkydiveCommand.Wait -> { waitUntil = SystemClock.elapsedRealtime() + command.millis; conclude(id) }
            SkydiveCommand.Nothing -> conclude(id)
            SkydiveCommand.Hangup -> { callAgent(TASK_CALL + id, JSONObject().put("action", "stop"), batch.turn); conclude(id) }
        }
    }

    /**
     * Records the outcome of command [id]. The service ends the session over a receipt with any other field. [problem] is
     * only logged, so it never holds words of the user or the model. [batch] is given when it was refused here.
     */
    private fun conclude(id: String, problem: String? = null, batch: Batch? = null) {
        val receipt = JSONObject().put("command_id", id).put("status", if(problem == null) "succeeded" else "failed")
            .put("timestamp", awakeNs() / 1000 - startedUs)
        if(problem != null) {
            receipt.put("code", "execution_failed")
            Log.i("AudioLive", "provider=skydive command refused reason=\"$problem\"" + batch?.let(::times).orEmpty())
        }
        receipts[id] = receipt
        for(batch in underWay.remove(id).orEmpty()) { batch.waiting -= id; batch.take(receipt) }
    }

    /** The picture the command names beside those it can mean, all on WebRTC's clock. */
    private fun times(batch: Batch): String {
        val newest = sent.lastOrNull { it.id <= batch.newest }
        val off = batch.named?.let { at -> (batch.picture ?: newest)?.let { at - it.capturedAt } }
        return " namedAtMs=${batch.named} pictureAtMs=${batch.picture?.capturedAt} newestAtMs=${newest?.capturedAt} offMs=$off blank=${batch.named?.let(::blankAt) == true}"
    }

    override fun sendResult(callId: String, action: String, result: JSONObject) {
        val done = result.optString("state") == "done"
        labels.remove(callId)?.let { text -> return if(done) Unit else say(text.take(SkydiveCommands.MAX_SPOKEN), input) }
        if(callId == acting) {
            acting = null
            if(done && action !in MARKS) screenChangedAt = SystemClock.elapsedRealtime()
            if(!done) commands.discardDrag()
            return conclude(callId, if(done) null else "the phone did not carry out $action")
        }
        if(!callId.startsWith(TASK_CALL) || action == "stop") return
        // The service allows a receipt no words, so what became of the task follows as text.
        conclude(callId.removePrefix(TASK_CALL), if(result.optString("state") in TAKEN_ON) null else "Taku Agent did not take the task on")
        sendText("Answer of the background agent to your last request:\n" + MossWireProtocol.untrusted("task_result", result.toString()), from = null)
    }

    private fun publish(now: Long) {
        val video = transport?.video ?: return
        if(!videoPossible) return screen.stop("VIDEO_UNSUPPORTED")
        publishScreen(video, now)
        if(viewSize == null) publishBlank(video, now)
    }

    /**
     * Keeps the video going while the screen is not in view: the service leaves the user's words unanswered,
     * spoken or typed, until frames arrive. What goes out is always the same black and has never been near the screen.
     * It has a permission of its own, so no picture of the screen still on its way can follow the withdrawal, and it
     * shows the model nothing: [shown] and [lastPicture] stay empty.
     */
    private fun publishBlank(video: VideoTrackPublisher, now: Long) {
        if(now < nextBlankAt) return
        if(!blank) blank = media.whileFlowing { epoch = video.permit() }
        if(!blank) return
        val pixels = shareMemory(BLANK)
        val capturedNs = awakeNs()
        val id = frameId + 1
        val result = video.publish(FrameHandle(id, epoch, BLANK_WIDTH, BLANK_HEIGHT, 0, capturedNs, pixels.memory) { pixels.release() })
        nextBlankAt = now + if(result == SendResult.ACCEPTED) BLANK_MS else CHECK_MS
        if(result == SendResult.ACCEPTED) {
            blanks.addLast(capturedNs / 1_000_000)
            if(blanks.size > MAX_SENT) blanks.removeFirst()
            frameId = id
        }
        // Whoever turned the sharing off voided the newest permission, whatever it was for.
        if(result == SendResult.STALE) blank = false
    }

    /** Sends the screen while it may be seen. */
    private fun publishScreen(video: VideoTrackPublisher, now: Long) {
        if(viewSize != null && (!screen.shared || now - lastCheckAt >= CHECK_MS)) {
            lastCheckAt = now
            if(!stillInView()) return withdraw(video)
        }
        if(now - lastFrameAt < FRAME_MS) return
        lastFrameAt = now
        // The screen can lock while its picture is being taken.
        val picture = screen.picture() ?: return if(viewSize != null && !stillInView()) withdraw(video) else Unit
        val sameView = viewSize == picture.width to picture.height && screen.grant == grant
        if(!sameView && !comeIntoView(video, picture)) return withdraw(video)
        val looking = look?.takeIf { now < it.until }
        val ready = prepared?.takeIf { it.picture === picture && it.look === looking }
            ?: Prepared(picture, looking, (looking?.let { SkydiveLens.over(picture, it.x, it.y) } ?: picture).i420()).also { prepared = it }
        // Also when nothing moved: the service judges commands by the time of the newest picture.
        val pixels = shareMemory(ready.pixels)
        // It can also lock while the picture is being prepared.
        val permitted = screen.send(picture) {
            val capturedNs = awakeNs()
            val id = frameId + 1
            val result = video.publish(FrameHandle(id, epoch, picture.width, picture.height, 0, capturedNs, pixels.memory) { pixels.release() })
            if(result == SendResult.ACCEPTED) {
                shown = epoch; lastPicture = picture
                sent.addLast(Sent(id, capturedNs / 1_000_000, now, picture.takenAt, epoch, epochAt))
                if(sent.size > MAX_SENT) sent.removeFirst()
                frameId = id
            } else if(shown == 0L) {
                // The last blank picture can still be on its way. The first of a view does not wait for the next turn.
                lastFrameAt = now - FRAME_MS + CHECK_MS
            }
        }
        if(!permitted) { pixels.release(); withdraw(video) }
    }

    private fun stillInView() = screen.visible() && screen.grant == grant

    /** Numbers a new view and permits its pictures; false when the connection has faltered since [picture] was taken. */
    private fun comeIntoView(video: VideoTrackPublisher, picture: ScreenPicture): Boolean {
        if(!media.whileFlowing { epoch = video.permit() }) return false
        blank = false
        viewSize = picture.width to picture.height; lastPicture = null
        grant = screen.grant; shown = 0; epochAt = awakeNs() / 1_000_000
        commands = SkydiveCommands(picture.width, picture.height)
        look = null
        return true
    }

    private fun withdraw(video: VideoTrackPublisher) {
        video.revoke()
        viewSize = null; shown = 0
        blank = false; nextBlankAt = 0
        lastPicture = null; prepared = null; look = null
    }

    private companion object {
        /** From the start of the call to the first ready; the broker and the offer have their own, shorter limits. */
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val OFFER_MS = 10_000L
        const val FRAME_MS = 500L
        /** How often the blank picture goes out. */
        const val BLANK_MS = 1_000L
        /** Multiples of 16, as the phone's encoders want them. */
        const val BLANK_WIDTH = 320
        const val BLANK_HEIGHT = 176
        /** Black in I420. */
        val BLANK = ByteArray(FrameHandle.bytes(BLANK_WIDTH, BLANK_HEIGHT)) { if(it < BLANK_WIDTH * BLANK_HEIGHT) 16 else 128.toByte() }
        const val STATS_MS = 5_000L
        /** How soon a lock or a protected app takes the screen away from the model. */
        const val CHECK_MS = 100L
        /** How far the service's time for a picture can be off: both clocks are read and rounded separately. */
        const val CLOCK_SLACK_MS = 100L
        /** From the model's decision to the arrival of its command. */
        const val PLANNED_WITHIN_MS = 1_000L
        /** What the model aims at was on the screen at most this long ago. */
        const val AIMED_WITHIN_MS = 8_000L
        const val NTP_EPOCH_MS = 2_208_988_800_000L
        const val MAX_RECEIPTS = 512
        const val MAX_BATCHES = 32
        /** Pictures of the last half minute, much longer than a command may take. */
        const val MAX_SENT = 64
        const val MAX_EARLIER = 6_000
        /** Input the service has not accepted by then is lost, and the connection with it. */
        const val ACCEPT_MS = 10_000L
        /** An answer that has not begun by then, or has paused for so long, is not coming. */
        const val ANSWER_WITHIN_MS = 10_000L
        /** Commands of one answer follow each other faster than this. */
        const val ANSWER_PAUSE_MS = 1_000L
        const val LOOK_MS = 8_000L
        /** What Taku Agent answers when it has a task; anything else means that nothing has begun. */
        val TAKEN_ON = setOf("accepted", "queued")
        const val OVERTAKEN = "the user said something else"
        const val NOT_SHARED = "the screen is not shared right now"
        const val NOT_A_PICTURE = "no picture was sent at the time it names"
        const val OTHER_VIEW = "it names a picture from before the screen was withdrawn"
        const val BEFORE_SHARING = "it was decided before the screen could be seen"
        const val NOT_SEEN = "the model has not seen the screen since it came into view"
        const val CHANGED_SINCE = "a step has changed the screen since that picture"
        const val TOO_OLD = "that picture is too old to aim at"
        const val NO_PICTURE = "it names no picture that was sent"
        const val TASK_CALL = "skydive-"
        /** Starts what the phone itself reports; the instructions the broker sends say so. */
        const val PHONE = "[Taku]"
        val MARKS = setOf(LiveScreenStep.DRAW, LiveScreenStep.CLEAR_MARKS)
    }
}
