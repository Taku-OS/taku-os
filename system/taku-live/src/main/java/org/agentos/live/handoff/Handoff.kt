package org.agentos.live.handoff

import android.content.Context
import android.os.Build
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject

internal object Handoff : HandoffNode(journal = HandoffJournal.device)

/** One locally owned endpoint. Keeping transport instances independent also lets an
 * isolated test exercise the real protocol with several phones in one process. */
internal open class HandoffNode(
    private val platform: PhoneListener.Platform = AndroidPhonePlatform,
    private var localId: String = uuid(),
    internal val journal: HandoffJournal = HandoffJournal(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val view = MutableStateFlow(HandoffState())
    val state = view.asStateFlow()
    val canAct: Boolean get() = view.value.let { !it.enabled || it.role == "host" }

    /** Null accepts. Anything else is the short reason this device cannot take over, see [refusalText]. */
    var onPrepare: ((String, String) -> String?)? = null
    var onHost: ((String, String) -> Unit)? = null
    var onRevoke: (suspend () -> Unit)? = null
    var onSpeech: ((String) -> Unit)? = null
    var onStop: (() -> Unit)? = null
    var onPaired: (() -> Unit)? = null
    var onRejected: ((String) -> Unit)? = null
    var onResult: ((Boolean) -> Unit)? = null

    private class Relay(val ws: WebSocket, val generation: Int)
    @Volatile private var relay: Relay? = null
    private var control: MeshControl? = null
    private var model = ""
    private var application: Context? = null
    private var revocation: Job? = null
    private var invitation = ""
    private var discovery: Discovery? = null
    private var retry: Job? = null
    private var fading: Job? = null
    private var savedMac: Wire? = null
    private val links = mutableMapOf<String, Link>()
    private val pending = mutableSetOf<Link>()
    private val bridges = mutableMapOf<String, Job>()
    /** The last stop was this phone's own choice, not a peer's and not a fault. Read inside [onStop]. */
    internal var stoppedHere = false
    internal var wantsMic = false
        private set
    internal val members: Set<String> get() = links.keys.toSet()
    internal val revoking: Boolean get() = revocation?.isActive == true
    internal val ready: Boolean get() = links.isNotEmpty() && control?.uncertain == false &&
        links.all { (id, link) -> link.neighbors == members - id + localId }

    private class Link(
        val listener: Boolean,
        val expected: String,
        val manual: Boolean,
        val wire: Wire? = null,
        val sponsor: String = "",
    ) {
        var peer: HandoffPeer? = null
        var neighbors: Set<String> = emptySet()
        var ws: WebSocket? = null
        var phone: PhoneListener? = null
        var timer: Job? = null
        fun write(msg: JSONObject): Boolean {
            val text = msg.toString()
            return ws?.send(text) ?: phone?.send(text) ?: false
        }
        fun close() {
            timer?.cancel()
            phone?.close()
            ws?.close(1000, null)
        }
    }

    private fun start(app: Context?, mic: Boolean, name: String) {
        if (view.value.enabled) return
        application = app
        // A random installation alias distinguishes identical models without exposing a serial.
        if (app != null) {
            val store = app.getSharedPreferences("taku-live-peer", Context.MODE_PRIVATE)
            val known = store.getString("alias", null)
            if (known != null && validUuid(known)) localId = known
            else store.edit().putString("alias", localId).apply()
        }
        model = when {
            name.contains("WP500", true) -> "8300"
            name.contains("Pixel", true) -> name.take(39) + " · " + localId.take(4).uppercase()
            else -> name.take(48)
        }
        wantsMic = mic
        view.value = HandoffState(enabled = true, selfName = model, selfId = localId, role = "waiting", mic = mic)
        journal.note("enabled", "self" to HandoffJournal.short(localId), "relay" to mic)
    }

    fun validCode(code: String) = Wire.parse(code) != null || PhoneListener.accepts(code)

    fun invite(context: Context, mic: Boolean) = listen(context.applicationContext, mic, Build.MODEL)

    internal fun listen(app: Context?, mic: Boolean, name: String) {
        if (!available()) return journal.note("invite_refused", "why" to unavailable())
        start(app, mic, name)
        openPhone(Link(listener = true, expected = "", manual = true), null)
    }

    fun cancelInvite() {
        pending.firstOrNull { it.manual && it.listener }?.let { drop(it, "") }
        if (links.isEmpty() && pending.isEmpty() && control == null) disable()
    }

    fun enable(context: Context, code: String, mic: Boolean) =
        join(context.applicationContext, code, mic, Build.MODEL)

    private fun available() = links.size < 3 && pending.none { it.manual } && control?.busy != true

    private fun unavailable() = when {
        links.size >= 3 -> "group_full"
        pending.any { it.manual } -> "pairing_in_progress"
        else -> "transfer_in_progress"
    }

    private fun describe(link: Link) = arrayOf<Pair<String, Any?>>(
        "peer" to HandoffJournal.short(link.peer?.id ?: link.expected),
        "side" to if (link.listener) "listener" else "dialer",
        "origin" to if (link.manual) "manual" else "introduced",
    )

    internal fun join(app: Context?, code: String, mic: Boolean, name: String) {
        if (!available()) return journal.note("join_refused", "why" to unavailable())
        val wire = Wire.parse(code)
        if ((wire == null && !PhoneListener.accepts(code)) || (wire != null && MAC_ID in links)) {
            view.value = view.value.copy(error = "invalid")
            journal.note("join_refused", "why" to if (wire != null) "mac_already_linked" else "invalid_code")
            return
        }
        start(app, mic, name)
        if (wire != null) {
            cancelRetry()
            savedMac = null
            openMac(wire, manual = true)
        } else openPhone(Link(listener = false, expected = "", manual = true), code)
    }

    private fun dispatch(link: Link, body: () -> Unit) {
        scope.launch {
            if (link in pending || links[link.peer?.id] === link)
                runCatching(body).onFailure { drop(link, "invalid") }
        }
    }

    private fun timeout(link: Link, ms: Long) {
        link.timer?.cancel()
        link.timer = scope.launch {
            delay(ms)
            if (link in pending) drop(link, "timeout")
        }
    }

    private fun openPhone(link: Link, code: String?) {
        pending += link
        journal.note("link_pending", *describe(link), "transport" to "phone")
        publish("")
        val phone = PhoneListener(object : PhoneListener.Events {
            override fun onInvitation(code: String) = dispatch(link) {
                if (link.manual) {
                    invitation = code
                    publish("")
                } else if (!send(link.sponsor, frame("offer", "to" to link.expected, "code" to code))) {
                    drop(link, "disconnected")
                }
            }
            override fun onOpen() = dispatch(link) {
                if (link.manual && link.listener) {
                    invitation = ""
                    publish("")
                }
                timeout(link, 8_000)
                journal.note("link_open", *describe(link))
                if (!link.listener) check(link.write(greeting("hello")))
            }
            override fun onText(text: String) = dispatch(link) { receive(link, JSONObject(text)) }
            override fun onClosed(reason: String) = dispatch(link) { drop(link, reason) }
        }, platform)
        link.phone = phone
        if (!link.manual) timeout(link, 15_000)
        if (code == null) phone.listen() else phone.connect(code)
    }

    private fun openMac(wire: Wire, manual: Boolean, ip: String = wire.address, port: Int = wire.port) {
        if (MAC_ID in links || pending.any { it.expected == MAC_ID }) return
        cancelRetry()
        val link = Link(false, MAC_ID, manual, wire)
        pending += link
        journal.note("link_pending", *describe(link), "transport" to "mac")
        publish("")
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = dispatch(link) {
                journal.note("link_open", *describe(link))
                check(link.write(greeting("hello")))
            }
            override fun onMessage(webSocket: WebSocket, text: String) = dispatch(link) {
                require(text.length <= 20000)
                receive(link, JSONObject(text))
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = dispatch(link) { drop(link, "invalid") }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = dispatch(link) { drop(link, "disconnected") }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dispatch(link) { drop(link, "disconnected") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dispatch(link) { drop(link, "disconnected") }
        }
        link.ws = runCatching { wire.connect(listener, ip, port) }.getOrElse { drop(link, "unavailable"); return }
        timeout(link, 10_000)
    }

    private fun cancelRetry() {
        discovery?.stop()
        discovery = null
        retry?.cancel()
        retry = null
    }

    private fun reconnect(wire: Wire) {
        val app = application ?: return
        cancelRetry()
        val search = Discovery(app, wire.service) { ip, port ->
            scope.launch { if (wire === savedMac) openMac(wire, false, ip, port) }
        }
        discovery = search
        search.start()
        retry = scope.launch { delay(6000); if (wire === savedMac) openMac(wire, false) }
    }

    private fun drop(link: Link, error: String) {
        val id = link.peer?.id
        val wasPending = pending.remove(link)
        if (!wasPending && (id == null || links.remove(id, link).not())) return
        link.close()
        journal.note("link_dropped", *describe(link), "why" to error.ifEmpty { "closed" }, "admitted" to !wasPending,
            "links" to links.size)
        if (link.manual && link.listener) invitation = ""
        if (!wasPending && id != null) {
            control?.lost(id)
            announce()
        } else if (link.manual || links.isEmpty()) publish(error)
        if (link.wire != null && link.wire === savedMac && MAC_ID !in links) reconnect(link.wire)
    }

    private fun greeting(type: String): JSONObject {
        val msg = frame(type, "mesh" to 2, "deviceId" to localId, "name" to model, "mic" to wantsMic,
            "peers" to JSONArray(members.toList()), "epoch" to 0)
        return control?.describe(msg) ?: msg
    }

    private fun neighbors(id: String, msg: JSONObject): Set<String> {
        val list = msg.getJSONArray("peers")
        require(list.length() <= 3)
        return (0 until list.length()).map { list.getString(it) }.toSet().also { ids ->
            require(ids.size == list.length() && ids.all { validId(it) && it != id })
        }
    }

    private fun admit(link: Link, msg: JSONObject) {
        val id = msg.getString("deviceId")
        require(msg.getInt("mesh") == 2 && validId(id) && id != localId && id !in links && links.size < 3)
        require((id == MAC_ID) == (link.ws != null) && (link.expected.isEmpty() || link.expected == id))
        require(msg.getString("type") == (if (link.listener) "hello" else "welcome"))
        val name = msg.getString("name").filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim().take(48)
        require(name.isNotBlank() && msg.opt("mic") is Boolean)
        val remote = neighbors(id, msg)
        require(((members + remote + id) - localId).size <= 3)
        val epoch = msg.getInt("epoch")
        val old = control
        require(old?.busy != true)
        val group = when {
            old != null -> {
                // A fresh newcomer may join via the displayed QR. An introduction
                // can only close a missing edge in the already authenticated group.
                require((epoch == 0 && link.listener && link.manual) || old.matches(msg))
                old
            }
            epoch == 0 -> {
                require(link.listener && link.manual && remote.isEmpty())
                MeshControl(this, scope, localId, uuid(), 1, id, false)
            }
            else -> {
                val gid = msg.getString("group")
                val owner = msg.getString("holder")
                require(epoch in 1 until Int.MAX_VALUE && validUuid(gid) && validId(owner))
                // Joining an existing network never creates a second token. Only a
                // two-party genesis initiated by our own scan can name us holder.
                require(owner != localId || (!link.listener && epoch == 1 && remote.isEmpty() && msg.optBoolean("genesis")))
                require(owner == localId || owner == id || owner in remote)
                MeshControl(this, scope, localId, gid, epoch, owner, msg.getBoolean("paused"))
            }
        }
        control = group
        if (link.listener) check(link.write(greeting("welcome").put("genesis", old == null && epoch == 0)))
        link.timer?.cancel()
        pending.remove(link)
        link.peer = HandoffPeer(id, name)
        link.neighbors = remote + localId
        links[id] = link
        if (link.manual && link.listener) invitation = ""
        if (link.wire != null) {
            cancelRetry()
            if (msg.optBoolean("remember")) {
                savedMac = link.wire
                if (link.manual) onPaired?.invoke()
            }
        }
        journal.note("link_admitted", *describe(link), "links" to links.size, "term" to group.term,
            "holder" to HandoffJournal.short(group.holder), "group" to if (old == null) "new" else "existing")
        if (old != null && epoch != 0 && msg.optBoolean("paused") && !old.paused) old.stop()
        if (group.paused && epoch != 0 && !msg.optBoolean("paused")) send(id, group.stamp(frame("stop")))
        publish("")
        announce()
    }

    internal fun send(to: String, msg: JSONObject): Boolean = links[to]?.write(msg) == true

    private fun announce() {
        val packet = frame("links", "peers" to JSONArray(members.toList()))
        for (id in members) send(id, packet)
        repair()
    }

    private fun receive(link: Link, msg: JSONObject) {
        if (link.peer == null && link.ws != null && msg.optString("type") == "welcome" && !msg.has("mesh")) {
            drop(link, "upgrade")
            return
        }
        val peer = link.peer ?: return admit(link, msg)
        when (msg.getString("type")) {
            "links" -> {
                val ids = neighbors(peer.id, msg)
                require(localId in ids)
                link.neighbors = ids
                publish()
                repair()
            }
            "bridge", "offer", "dial" -> introduce(peer.id, msg)
            else -> control?.receive(peer.id, msg)
        }
    }

    /**
     * Pick exactly one mutual neighbor to introduce a missing pair. It forwards a
     * new, expiring capability for that pair, never its own credential. It is not
     * on the data path once the two endpoints authenticate one another.
     */
    private fun repair() {
        val needed = mutableSetOf<String>()
        for ((a, left) in links) for ((b, right) in links) {
            if (a >= b || b in left.neighbors || a in right.neighbors) continue
            val server = if (b == MAC_ID) b else a
            val client = if (b == MAC_ID) a else b
            val key = "$server/$client"
            // Do not orphan an in-flight invitation when another edge adds a
            // lower-sorted mutual neighbor before the listener finishes starting.
            if (key !in bridges && left.neighbors.intersect(right.neighbors).minOrNull() != localId) continue
            needed += key
            if (key in bridges) continue
            bridges[key] = scope.launch {
                delay(17_000)
                bridges.remove(key)
                repair()
            }
            send(server, frame("bridge", "to" to client))
        }
        for (key in bridges.keys.toList()) if (key !in needed) bridges.remove(key)?.cancel()
    }

    private fun introduce(from: String, msg: JSONObject) {
        val to = msg.optString("to")
        val source = msg.optString("from")
        val code = msg.optString("code")
        when (msg.getString("type")) {
            "bridge" -> {
                if (!validUuid(to) || localId >= to || !free(to)) return
                openPhone(Link(listener = true, expected = to, manual = false, sponsor = from), null)
            }
            "offer" -> {
                if ("$from/$to" !in bridges || to !in links || !validCode(code) ||
                    (from == MAC_ID) != (Wire.parse(code) != null)) return
                send(to, frame("dial", "from" to from, "code" to code))
            }
            "dial" -> {
                if (!validId(source) || !free(source) || (source != MAC_ID && source >= localId)) return
                if (source == MAC_ID) {
                    val wire = Wire.parse(code) ?: return
                    openMac(wire, manual = false)
                } else if (PhoneListener.accepts(code)) {
                    openPhone(Link(false, source, false, sponsor = from), code)
                }
            }
        }
    }

    private fun free(id: String): Boolean = id != localId && id !in links &&
        links.size + pending.size < 3 && pending.none { it.expected == id }

    internal fun publish(error: String = view.value.error) {
        val current = control
        val connected = links.isNotEmpty()
        val role = if (connected) current?.role ?: "waiting" else "waiting"
        val peers = links.values.mapNotNull { it.peer }
        val owner = if (role == "paused" || role == "waiting") "" else current?.holder.orEmpty()
        val peer = peers.find { it.id == owner } ?: peers.singleOrNull()
        val mac = links[MAC_ID]?.ws
        relay = if (mac != null && current != null && current.mic) Relay(mac, current.term) else null
        val before = view.value
        view.value = view.value.copy(
            connected = connected, peer = peer?.name.orEmpty(), peers = peers,
            role = role, ownerId = owner, meshReady = ready,
            mic = if (role == "standby") relay != null else wantsMic,
            error = if (connected && current?.uncertain == true) "uncertain" else error,
            refusal = if (error == "denied") current?.refusal.orEmpty() else "",
            inviting = pending.any { it.manual && it.listener },
            connecting = pending.any { it.manual && !it.listener },
            inviteCode = invitation,
        )
        val after = view.value
        if (before.role != after.role || before.ownerId != after.ownerId || before.error != after.error ||
            before.meshReady != after.meshReady) {
            journal.note("state", "role" to after.role, "was" to before.role.takeIf { it != after.role },
                "holder" to HandoffJournal.short(after.ownerId), "term" to current?.term, "links" to links.size,
                "mesh" to after.meshReady, "error" to after.error.ifEmpty { null })
        }
        // A refusal describes one attempt. Left in place it reads as a standing fault on a healthy group.
        fading?.cancel()
        // A pause keeps its cause until someone resumes.
        fading = if (after.error in TRANSIENT && after.role in HEALTHY && current?.busy != true) scope.launch {
            delay(FADE_MS)
            if (view.value.error == after.error) publish("")
        } else null
    }

    internal fun revoke(done: (Boolean) -> Unit) {
        revocation = scope.launch {
            val ok = runCatching { checkNotNull(onRevoke).invoke() }.isSuccess
            journal.note("released_local", "ok" to ok)
            done(ok)
        }
    }

    fun transfer(app: String = "", context: String = "", targetId: String? = null): Boolean =
        control?.transfer(app, context, targetId) == true

    fun reclaim() { control?.reclaim() }
    fun result(ok: Boolean) { control?.result(ok) }
    fun stop() { control?.stop() }

    fun sendAudio(pcm: ByteArray) {
        val target = relay ?: return
        if (pcm.size !in 2..19200 || pcm.size % 2 != 0 || target.ws.queueSize() > 19200) return
        val packet = ByteBuffer.allocate(4 + pcm.size).putInt(target.generation).put(pcm).array()
        if (target === relay) target.ws.send(packet.toByteString())
    }

    fun disable() {
        // Leaving as an idle witness does not interrupt a transfer between the
        // remaining devices. A local Live session is always closed on departure.
        val current = control
        if (view.value.enabled) journal.note("disabled", "role" to current?.role, "links" to links.size)
        if (current?.role == "standby" && !current.busy) {
            stoppedHere = true
            onStop?.invoke()
        } else current?.stop()
        current?.dispose()
        control = null
        savedMac = null
        cancelRetry()
        for (job in bridges.values) job.cancel()
        bridges.clear()
        val all = links.values + pending
        links.clear()
        pending.clear()
        all.forEach { it.close() }
        invitation = ""
        relay = null
        fading?.cancel()
        fading = null
        application = null
        view.value = HandoffState()
    }

    private companion object {
        val TRANSIENT = setOf("denied", "timeout", "busy")
        val HEALTHY = setOf("host", "standby")
        const val FADE_MS = 20_000L
    }
}
