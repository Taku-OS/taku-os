package org.agentos.live.handoff

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/*
 * One model connection for the whole group of phones.
 *
 * The phone that holds control (the anchor) keeps the only connection to the service, the microphone and the
 * speaker. Which phone the model sees and operates (the body) can change without that connection changing: the
 * body sends its pictures to the anchor and carries out what the model decides, over a second authenticated
 * stream between the two phones. The Mac is never a body and never sees any of these frames.
 */

/** What the anchor's connection to the model lends to a body on another phone. Any thread. */
internal interface AnchorLink {
    /** To the service, as this phone's own agent would send it. */
    fun send(event: String): Boolean

    /** When the service says [captured], by this phone's clock. */
    fun phoneTime(captured: Long): Long

    /** A picture from the body. Returns when it went to the model by this phone's clock, null if it did not. */
    fun picture(jpeg: ByteArray, closeUp: Boolean): Long?

    /** This phone's own picture size right now, for the way back. */
    val view: Pair<Int, Int>?

    /** From now on [sink] gets what the service says instead of this phone's own agent, and this phone's pictures stay here. */
    fun lend(sink: (String) -> Unit)

    /** The service talks to this phone's own agent again. Nothing decided on a picture from before [at] may be carried out here. */
    fun reclaim(at: Long)
}

internal object BodyWire {
    const val MAX = 1_500_000
    const val MAX_PICTURE = 1_200_000
    const val MAX_EVENT = 65_536
    const val NTP_EPOCH_MILLIS = 2_208_988_800_000L
    private const val TEXT: Byte = 1
    private const val PICTURE: Byte = 2

    fun text(msg: JSONObject): ByteArray {
        val body = msg.toString().toByteArray(Charsets.UTF_8)
        return ByteArray(body.size + 1).also {
            it[0] = TEXT
            body.copyInto(it, 1)
        }
    }

    fun picture(header: JSONObject, jpeg: ByteArray): ByteArray {
        val head = header.toString().toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(5 + head.size + jpeg.size).put(PICTURE).putInt(head.size).put(head).put(jpeg).array()
    }

    /** Null for anything that is not one of the two. */
    fun parse(bytes: ByteArray): Pair<JSONObject, ByteArray?>? = runCatching {
        when (bytes[0]) {
            TEXT -> JSONObject(String(bytes, 1, bytes.size - 1, Charsets.UTF_8)) to null
            PICTURE -> {
                val buffer = ByteBuffer.wrap(bytes, 1, bytes.size - 1)
                val size = buffer.int
                require(size in 2..4_096 && buffer.remaining() > size)
                val head = ByteArray(size).also(buffer::get)
                val jpeg = ByteArray(buffer.remaining()).also(buffer::get)
                require(jpeg.size in 1..MAX_PICTURE)
                JSONObject(String(head, Charsets.UTF_8)) to jpeg
            }
            else -> null
        }
    }.getOrNull()

    /** The way an agent writes to the model. */
    fun typed(text: String): String = JSONObject()
        .put("event_id", "evt_" + uuid().replace("-", ""))
        .put("type", "input.text.append")
        .put("text", text)
        .put("source", "typed")
        .put("submission_id", uuid())
        .toString()

    fun moved(to: Int, width: Int, height: Int, listening: Int, app: String, context: String): String =
        "[Taku] The user switched devices. From now on you see and operate ${device(to)}, another phone. " +
            "The live view is $width by $height image pixels. Use only coordinates from the new view, and move the " +
            "pointer again before you click. You still hear the user through ${device(listening)}. " +
            (if (app.isNotBlank()) "The user wants $app opened there: use @taku open. " else "") +
            (if (context.isNotBlank() && !context.contains("@taku", ignoreCase = true)) "What is left to do: $context " else "") +
            "Do not answer this message, just go on."

    fun back(to: Int, view: Pair<Int, Int>?, why: String): String =
        "[Taku] The other phone is no longer being operated ($why). From now on you see and operate ${device(to)} again, " +
            "the one that hears the user. " +
            (view?.let { "The live view is ${it.first} by ${it.second} image pixels. " } ?: "") +
            "Use only coordinates from the new view, and move the pointer again before you click. " +
            "Do not answer this message, just go on."

    private fun device(number: Int) = if (number >= 0) "device $number" else "the other phone"
}

/**
 * The anchor's side of one body: what the service says goes to the body, and each picture of the body is
 * remembered with the body's own time for it, so that the body judges how old a decision is by its own clock.
 */
internal class BodyRelay(
    private val link: AnchorLink,
    private val out: (ByteArray) -> Boolean,
) {
    /** When a picture went to the model by the anchor's clock, and when the body says it took it. */
    private val pictures = ArrayDeque<LongArray>()

    fun picture(takenAt: Long, jpeg: ByteArray, closeUp: Boolean) {
        val at = link.picture(jpeg, closeUp) ?: return
        synchronized(pictures) {
            pictures.addLast(longArrayOf(at, takenAt))
            if (pictures.size > KEPT) pictures.removeFirst()
        }
    }

    fun event(raw: String) {
        val msg = JSONObject().put("t", "event").put("data", raw)
        times(raw)?.let { msg.put("times", it) }
        out(BodyWire.text(msg))
    }

    /** For each time the service names, the body's own time for that picture. A picture that was not the body's gets none. */
    private fun times(raw: String): JSONObject? {
        if (!raw.contains(STAMP)) return null
        val updates = runCatching { JSONObject(raw).optJSONArray("updates") }.getOrNull() ?: return null
        val found = JSONObject()
        for (index in 0 until updates.length()) {
            val sent = updates.optJSONObject(index)?.optLong(STAMP) ?: continue
            if (sent <= 0 || found.has(sent.toString())) continue
            val shown = link.phoneTime(sent - BodyWire.NTP_EPOCH_MILLIS)
            val taken = synchronized(pictures) { pictures.lastOrNull { it[0] <= shown + SLACK_MS }?.get(1) } ?: continue
            found.put(sent.toString(), taken)
        }
        return found.takeIf { it.length() > 0 }
    }

    private companion object {
        const val STAMP = "input_video_capture_ntp_ms"
        const val KEPT = 128
        /** Between the clock reading here and the one WebRTC takes for the same picture. */
        const val SLACK_MS = 60L
    }
}

/**
 * The body's side: stands in for the connection to the model. Everything it is asked goes to the anchor.
 * Thread-safe.
 */
internal class BodyClient(
    val anchorId: String,
    private val journal: HandoffJournal,
) {
    val events = Channel<String>(Channel.UNLIMITED)

    /** What `@taku devices` says here, in the anchor's words. */
    @Volatile var devices = "This phone is operated through another device of the user."
        private set

    @Volatile var open = false
        private set
    @Volatile private var stream: PhoneListener? = null
    private val calls = AtomicInteger()
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    private val times = LinkedHashMap<Long, Long>()

    /** Called once the anchor is no longer there, with the reason. */
    @Volatile var onGone: (String) -> Unit = {}

    fun attach(stream: PhoneListener) {
        this.stream = stream
        open = true
    }

    fun received(bytes: ByteArray) {
        val msg = BodyWire.parse(bytes)?.first ?: return
        when (msg.optString("t")) {
            "event" -> {
                val data = msg.optString("data")
                if (data.isEmpty() || data.length > BodyWire.MAX_EVENT) return
                msg.optJSONObject("times")?.let { mapped ->
                    synchronized(times) {
                        for (key in mapped.keys()) {
                            val sent = key.toLongOrNull() ?: continue
                            times[sent - BodyWire.NTP_EPOCH_MILLIS] = mapped.optLong(key)
                        }
                        while (times.size > 512) times.remove(times.keys.first())
                    }
                }
                events.trySend(data)
            }
            "reply" -> waiting.remove(msg.optInt("rid"))?.complete(msg)
        }
    }

    /** By this phone's own clock. Zero for a picture this phone did not take: nothing may be decided on that here. */
    fun phoneTime(captured: Long): Long = synchronized(times) { times[captured] } ?: 0L

    fun send(event: String): Boolean = event.length <= BodyWire.MAX_EVENT && write(JSONObject().put("t", "send").put("event", event))

    fun picture(jpeg: ByteArray, takenAt: Long, closeUp: Boolean): Boolean {
        if (jpeg.size > BodyWire.MAX_PICTURE) return false
        val header = JSONObject().put("t", "picture").put("at", takenAt).put("closeUp", closeUp)
        return stream?.takeIf { open }?.offerLatest(BodyWire.picture(header, jpeg)) == true
    }

    private fun write(msg: JSONObject): Boolean = stream?.takeIf { open }?.sendBytes(BodyWire.text(msg)) == true

    private suspend fun call(msg: JSONObject, millis: Long): JSONObject? {
        val rid = calls.incrementAndGet()
        val answer = CompletableDeferred<JSONObject>()
        waiting[rid] = answer
        if (!write(msg.put("rid", rid))) {
            waiting.remove(rid)
            return null
        }
        return withTimeoutOrNull(millis) { runCatching { answer.await() }.getOrNull() }.also { waiting.remove(rid) }
    }

    /** Null once the anchor shows this phone to the model, otherwise why it does not. */
    suspend fun connect(width: Int, height: Int): String? {
        val answer = call(JSONObject().put("t", "connect").put("w", width).put("h", height), 8_000) ?: return "the device that listens did not answer"
        if (!answer.optBoolean("ok")) return answer.optString("why").ifEmpty { "the device that listens declined" }
        answer.optString("devices").takeIf { it.isNotBlank() }?.let { devices = it.take(600) }
        return null
    }

    /** Null when it was said aloud on the anchor, otherwise why not. */
    suspend fun speak(text: String): String? {
        val answer = call(JSONObject().put("t", "speak").put("text", text.take(4_000)), 20_000) ?: return "the device that speaks did not answer"
        return if (answer.optBoolean("ok")) null else answer.optString("why").ifEmpty { "Speech is unavailable." }
    }

    /** Null when the anchor took the request, otherwise why not. */
    suspend fun switch(target: String, app: String, context: String): String? {
        val msg = JSONObject().put("t", "switch").put("target", target.take(40)).put("app", app.take(80)).put("context", context.take(1500))
        val answer = call(msg, 8_000) ?: return "the device that listens did not answer"
        return if (answer.optBoolean("ok")) null else answer.optString("why").ifEmpty { "the selected device is not available" }
    }

    /** A UI selection has a stable destination id and no model text. Never look it up again by label or slot. */
    suspend fun select(target: String, muted: Boolean?): Boolean {
        val msg = JSONObject().put("t", "select").put("target", target)
        if (muted != null) msg.put("muted", muted)
        return call(msg, 8_000)?.optBoolean("ok") == true
    }

    /** This phone stops being the body, of its own accord. */
    fun close(why: String) {
        if (!open) return
        write(JSONObject().put("t", "bye").put("why", why.take(40)))
        gone(why)
    }

    /** The anchor let go, or the stream between the two broke. */
    fun gone(why: String) {
        if (!open) return
        open = false
        journal.note("body_stream_closed", "why" to why)
        events.close()
        for (answer in waiting.values) answer.cancel()
        waiting.clear()
        onGone(why)
    }
}

/**
 * Who is the body, on both sides. On the anchor: asks a phone to be it, opens the stream to that phone and lends
 * it the connection. On another phone: answers such a request and starts the session that shows this screen.
 * Only the holder may ask, and only for its own term. Everything runs on main except what a stream delivers.
 */
internal class BodyHub(
    private val node: HandoffNode,
    private val scope: CoroutineScope,
    private val platform: PhoneListener.Platform,
    private val embodyMs: Long = 8_000,
) {
    /** The user's valve: off, a switch between phones moves control and reconnects, as before. */
    var single: () -> Boolean = { true }

    /** Body side. Null accepts, anything else is the short reason this phone cannot be operated now. */
    var onPrepare: (() -> String?)? = null

    /** Body side: the stream is up. Start the session that shows this screen. False when nothing started. */
    var onStart: ((BodyClient) -> Boolean)? = null

    /** Body side: this phone is no longer the body, and why. */
    var onEnd: ((String) -> Unit)? = null

    /** Anchor side: another phone is the body now (null), or it is this phone again and why. */
    var onChanged: ((String?) -> Unit)? = null

    /** Anchor side: the phone that was asked did not become the body. */
    var onRefused: ((String, String) -> Unit)? = null

    /** Anchor side: says the model's words aloud. Returns why not, or null. */
    var speak: (suspend (String) -> String?)? = null

    private val journal get() = node.journal
    private fun short(id: String?) = HandoffJournal.short(id)

    private class Pending(val id: String, val target: String, val app: String, val context: String, val requestId: String) {
        var timer: Job? = null
        var stream: PhoneListener? = null
    }

    private class Remote(val id: String, val transfer: String, val stream: PhoneListener, val relay: BodyRelay)

    private class Serving(val id: String, val holder: String, val client: BodyClient, val requestId: String) {
        var stream: PhoneListener? = null
        var timer: Job? = null
        @Volatile var started = false
    }

    // Written on main. A session reads who is in use from its own threads.
    @Volatile private var link: AnchorLink? = null
    @Volatile private var pending: Pending? = null
    @Volatile private var remote: Remote? = null
    @Volatile private var serving: Serving? = null

    /** Anchor: another phone's screen is the one in use, so this one is left alone. */
    val away: Boolean get() = remote != null

    /** This phone is operated for the holder. */
    val here: Boolean get() = serving?.started == true

    /** Anchor: a phone has been asked and has not answered yet. */
    val asking: Boolean get() = pending != null
    val attached get() = link != null
    val pendingTarget get() = pending?.target.orEmpty()

    val bodyId: String get() = remote?.id ?: if (here) node.selfId else ""

    // ---- Anchor ----

    /** The session on this phone has its connection to the model. */
    fun attach(connection: AnchorLink) {
        link = connection
        node.optionsChanged()
    }

    fun detach(connection: AnchorLink) {
        if (link !== connection) return
        pending?.let { failed(it, "session_ended", tell = false) }
        home("session_ended", tell = false)
        link = null
        node.optionsChanged()
    }

    /**
     * The user wants [target] to be the phone in use. Null when that is not a matter of the body: then control
     * itself moves, as it does to and from the Mac. True once the phone has been asked.
     */
    fun switchTo(target: String, app: String, context: String, requestId: String = ""): Boolean? {
        if (!single() || target == MAC_ID || target == node.selfId || !node.phoneLinked(target)) return null
        if (link == null || !node.holding) return null
        if (remote?.id == target) return true
        if (pending != null || node.moving) {
            journal.note("body_switch_refused", "why" to "another_switch_in_progress", "target" to short(target))
            return false
        }
        val p = Pending(uuid(), target, app.take(80), context.take(1500), requestId)
        val offer = frame("embody", "id" to p.id)
        if (requestId.isNotEmpty()) offer.put("requestId", requestId)
        if (!node.send(target, node.stamped(offer))) {
            journal.note("body_switch_refused", "why" to "target_not_linked", "target" to short(target))
            return false
        }
        pending = p
        p.timer = scope.launch {
            delay(embodyMs)
            if (pending === p) failed(p, "timeout")
        }
        journal.note("body_asked", "target" to short(target))
        node.publish()
        return true
    }

    fun cancel(): Boolean {
        val p = pending ?: return false
        failed(p, "cancelled", tell = false)
        return true
    }

    fun cancelRequest(from: String, requestId: String) {
        val p = pending ?: return
        if (from == p.target && requestId.isNotEmpty() && requestId == p.requestId) cancel()
    }

    /** Only an established body can ask the holder to change screens. */
    fun forward(target: String, muted: Boolean?): Boolean {
        val s = serving?.takeIf { it.started && it.client.open } ?: return false
        scope.launch {
            if (!s.client.select(target, muted) && serving === s) node.publish("denied")
        }
        return true
    }

    /** The body is this phone again. */
    fun home(why: String, tell: Boolean = true) {
        val r = remote ?: return
        remote = null
        val connection = link
        connection?.reclaim(System.currentTimeMillis())
        node.send(r.id, node.stamped(frame("disembody", "id" to r.transfer, "why" to why.take(40))))
        r.stream.closeWhenSent()
        journal.note("body_home", "was" to short(r.id), "why" to why)
        if (tell && connection != null && node.holding) {
            connection.send(BodyWire.typed(BodyWire.back(node.slot, connection.view, why)))
        }
        node.publish()
        onChanged?.invoke(why)
    }

    private fun failed(p: Pending, why: String, tell: Boolean = true) {
        if (pending !== p) return
        pending = null
        p.timer?.cancel()
        p.stream?.close()
        node.send(p.target, node.stamped(frame("disembody", "id" to p.id, "why" to why.take(40))))
        journal.note("body_refused", "target" to short(p.target), "why" to why)
        node.publish()
        if (tell) onRefused?.invoke(p.target, why)
    }

    private fun embodied(from: String, msg: JSONObject) {
        val p = pending ?: return
        if (p.target != from || p.id != msg.optString("id") || p.stream != null) return
        if (!msg.optBoolean("ok")) {
            return failed(p, msg.optString("why").filter { it.isLetterOrDigit() || it == '_' }.take(40).ifEmpty { "target_declined" })
        }
        val code = msg.optString("code")
        if (!PhoneListener.accepts(code)) return failed(p, "invalid_answer")
        val relay = java.util.concurrent.atomic.AtomicReference<BodyRelay?>()
        lateinit var stream: PhoneListener
        stream = PhoneListener(object : PhoneListener.Events {
            override fun onInvitation(code: String) = Unit
            override fun onOpen() = Unit
            override fun onText(text: String) = Unit
            override fun onBytes(bytes: ByteArray) {
                val (head, jpeg) = BodyWire.parse(bytes) ?: return
                when (head.optString("t")) {
                    // Pictures and results come often. They need nothing that lives on main.
                    "picture" -> if (jpeg != null) relay.get()?.picture(head.optLong("at"), jpeg, head.optBoolean("closeUp"))
                    "send" -> if (relay.get() != null) head.optString("event").takeIf { it.isNotEmpty() && it.length <= BodyWire.MAX_EVENT }?.let { link?.send(it) }
                    "connect" -> scope.launch {
                        if (pending === p) relay.set(established(p, stream, head))
                        else if (remote?.stream === stream) resized(stream, head)
                    }
                    else -> scope.launch { if (remote?.stream === stream) asked(stream, head) }
                }
            }
            override fun onClosed(reason: String) {
                scope.launch {
                    if (pending === p) failed(p, "link_lost")
                    if (remote?.stream === stream) home("link_lost")
                }
            }
        }, platform, BodyWire.MAX)
        p.stream = stream
        stream.connect(code)
    }

    private fun reply(stream: PhoneListener, head: JSONObject, ok: Boolean, vararg more: Pair<String, Any>) {
        val msg = JSONObject().put("t", "reply").put("rid", head.optInt("rid")).put("ok", ok)
        for ((key, value) in more) msg.put(key, value)
        stream.sendBytes(BodyWire.text(msg))
    }

    private fun established(p: Pending, stream: PhoneListener, head: JSONObject): BodyRelay? {
        val connection = link
        val width = head.optInt("w")
        val height = head.optInt("h")
        if (connection == null || !node.holding || width !in 16..4096 || height !in 16..4096) {
            reply(stream, head, false, "why" to "the device that listens is not ready")
            failed(p, "anchor_not_ready")
            return null
        }
        pending = null
        p.timer?.cancel()
        // One body at a time: the phone that was it is told before the new one is shown to the model.
        remote?.let { old ->
            remote = null
            node.send(old.id, node.stamped(frame("disembody", "id" to old.transfer, "why" to "moved")))
            old.stream.closeWhenSent()
        }
        val relay = BodyRelay(connection) { stream.sendBytes(it) }
        remote = Remote(p.target, p.id, stream, relay)
        connection.lend(relay::event)
        connection.send(BodyWire.typed(BodyWire.moved(node.slotOf(p.target), width, height, node.slot, p.app, p.context)))
        reply(stream, head, true, "devices" to devices(p.target))
        journal.note("body_moved", "to" to short(p.target), "width" to width, "height" to height)
        node.publish()
        onChanged?.invoke(null)
        return relay
    }

    /** The body's session connected again, as it does when the app in front has another size than the screen. */
    private fun resized(stream: PhoneListener, head: JSONObject) {
        val r = remote ?: return
        val connection = link
        val width = head.optInt("w")
        val height = head.optInt("h")
        if (connection == null || width !in 16..4096 || height !in 16..4096) return reply(stream, head, false, "why" to "the device that listens is not ready")
        connection.send(BodyWire.typed(BodyWire.moved(node.slotOf(r.id), width, height, node.slot, "", "")))
        reply(stream, head, true, "devices" to devices(r.id))
    }

    private fun devices(body: String): String {
        val state = node.state.value
        val all = (state.peers.map { it.slot to if (it.id == MAC_ID) "mac" else "phone" } + (state.selfSlot to "phone"))
            .filter { it.first >= 0 }.sortedBy { it.first }
        return "You see and operate device ${node.slotOf(body)}. Device ${state.selfSlot} hears the user. " +
            "Devices: ${all.joinToString { "${it.first} (${it.second})" }}."
    }

    /** The body's agent asks for something only the anchor can do. */
    private fun asked(stream: PhoneListener, head: JSONObject) {
        when (head.optString("t")) {
            "speak" -> scope.launch {
                val problem = speak?.let { it(head.optString("text")) } ?: "Speech is unavailable.".takeIf { speak == null }
                if (problem == null) reply(stream, head, true) else reply(stream, head, false, "why" to problem)
            }
            "switch" -> {
                var after: (() -> Unit)? = null
                val why = request(head.optString("target"), head.optString("app"), head.optString("context")) { after = it }
                if (why == null) reply(stream, head, true) else reply(stream, head, false, "why" to why)
                // The answer has to leave before the stream it travels on is closed.
                after?.invoke()
            }
            "select" -> {
                val target = head.optString("target")
                val returnHere = target == node.selfId
                val allowed = node.holding && !node.moving && !asking && target != remote?.id &&
                    (returnHere || node.requestedTransfer(target, head.opt("muted") as? Boolean))
                reply(stream, head, allowed)
                if (allowed && returnHere) home("switched_back")
            }
            "bye" -> home(head.optString("why").filter { it.isLetterOrDigit() || it == '_' }.take(40).ifEmpty { "body_ended" })
        }
    }

    /** The model, speaking through the body, names the device to use next. Null when that is under way, or will be once [later] has run. */
    private fun request(token: String, app: String, context: String, later: (() -> Unit) -> Unit): String? {
        val state = node.state.value
        val current = remote?.id
        val number = token.trim().toIntOrNull()?.takeIf { it in 0..3 }
        val target = when {
            number != null && number == state.selfSlot -> node.selfId
            number != null -> state.peers.singleOrNull { it.slot == number }?.id
            else -> state.voiceTarget(token)?.id
        } ?: return "there is no such device. Ask the user for the device number"
        return when {
            target == current -> "that is the device you are operating already"
            target == node.selfId -> {
                later { home("switched_back") }
                null
            }
            node.transfer(app, context, target) -> null
            else -> "the selected device is not available"
        }
    }

    // ---- Body ----

    /** The session that showed this screen has ended here. */
    fun leave(why: String) {
        val s = serving ?: return
        end(s, why, notify = false)
    }

    private fun end(s: Serving, why: String, tell: Boolean = true, notify: Boolean = true) {
        if (serving !== s) return
        serving = null
        s.timer?.cancel()
        if (tell) node.send(s.holder, node.stamped(frame("disembody", "id" to s.id, "why" to why.take(40))))
        s.client.gone(why)
        s.stream?.closeWhenSent()
        journal.note("body_left", "holder" to short(s.holder), "why" to why, "started" to s.started)
        if (!s.started && node.requested(s.requestId)) node.claimFailed(why) else node.publish()
        if (notify && s.started) onEnd?.invoke(why)
    }

    private fun embody(from: String, msg: JSONObject) {
        val id = msg.optString("id")
        if (!validUuid(id) || !node.heldBy(from) || from == MAC_ID) return
        val requestId = msg.optString("requestId")
        if (requestId.isNotEmpty() && !node.requested(requestId)) {
            node.send(from, node.stamped(frame("embodied", "id" to id, "ok" to false, "why" to "cancelled")))
            return
        }
        serving?.let { end(it, "replaced", tell = false) }
        val why = when {
            !single() -> "single_session_off"
            onPrepare == null || onStart == null -> "no_session"
            else -> onPrepare?.invoke()
        }
        if (why != null) {
            journal.note("embody_refused", "from" to short(from), "why" to why)
            node.send(from, node.stamped(frame("embodied", "id" to id, "ok" to false, "why" to why)))
            if (node.requested(requestId)) node.claimFailed(why)
            return
        }
        val client = BodyClient(from, journal)
        val s = Serving(id, from, client, requestId)
        val stream = PhoneListener(object : PhoneListener.Events {
            override fun onInvitation(code: String) {
                scope.launch {
                    if (serving === s && !node.send(from, node.stamped(frame("embodied", "id" to id, "ok" to true, "code" to code)))) {
                        end(s, "link_lost", tell = false)
                    }
                }
            }
            override fun onOpen() {
                scope.launch {
                    if (serving !== s) return@launch
                    if (s.requestId.isNotEmpty() && !node.requested(s.requestId)) return@launch end(s, "cancelled")
                    s.timer?.cancel()
                    client.attach(checkNotNull(s.stream))
                    s.started = true
                    journal.note("embodied", "holder" to short(from))
                    node.publish()
                    if (onStart?.invoke(client) != true) {
                        s.started = false
                        end(s, "background_start_refused")
                    } else node.claimAnswered()
                }
            }
            override fun onText(text: String) = Unit
            override fun onBytes(bytes: ByteArray) = client.received(bytes)
            override fun onClosed(reason: String) {
                scope.launch { end(s, "link_lost", tell = false) }
            }
        }, platform, BodyWire.MAX)
        s.stream = stream
        serving = s
        s.timer = scope.launch {
            delay(embodyMs)
            if (serving === s && !s.started) end(s, "timeout")
        }
        journal.note("embody_received", "from" to short(from))
        stream.listen()
    }

    // ---- Both ----

    fun receive(from: String, msg: JSONObject) {
        if (from == MAC_ID || !node.current(msg)) return
        when (msg.optString("type")) {
            "embody" -> embody(from, msg)
            "embodied" -> embodied(from, msg)
            "disembody" -> {
                val id = msg.optString("id")
                val why = msg.optString("why").filter { it.isLetterOrDigit() || it == '_' }.take(40).ifEmpty { "ended" }
                serving?.takeIf { it.holder == from && (id.isEmpty() || id == it.id) }?.let { end(it, why, tell = false) }
                pending?.takeIf { it.target == from && (id.isEmpty() || id == it.id) }?.let { failed(it, why) }
                if (remote?.id == from && (id.isEmpty() || id == remote?.transfer)) home(why)
            }
        }
    }

    /** Control moved, stopped, or a link went. A body only exists under the holder that asked for it. */
    fun check() {
        pending?.let { if (!node.holding || !node.phoneLinked(it.target)) failed(it, if (node.holding) "link_lost" else "control_moved") }
        remote?.let { if (!node.holding || !node.phoneLinked(it.id)) home(if (node.holding) "link_lost" else "control_moved", tell = node.holding) }
        serving?.let {
            if (!node.heldBy(it.holder)) end(it, "control_moved", tell = false)
            else if (!it.started && it.requestId.isNotEmpty() && !node.requested(it.requestId)) end(it, "cancelled")
        }
    }

    fun dispose() {
        pending?.let { failed(it, "left", tell = false) }
        home("left", tell = false)
        serving?.let { end(it, "left") }
        link = null
    }
}
