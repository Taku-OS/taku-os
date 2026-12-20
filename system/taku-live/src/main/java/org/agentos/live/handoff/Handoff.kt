package org.agentos.live.handoff

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

internal object Handoff : HandoffNode(journal = HandoffJournal.device)

/** One locally owned endpoint. Keeping transport instances independent also lets an
 * isolated test exercise the real protocol with several phones in one process. */
internal open class HandoffNode(
    private val platform: PhoneListener.Platform = AndroidPhonePlatform,
    private var localId: String = uuid(),
    internal val journal: HandoffJournal = HandoffJournal(),
    internal val timing: Timing = Timing(),
) {
    /**
     * [confirmMs]: how long a new holder has to say it is listening before control goes back.
     * [successionMs]: how long a lost holder is waited for, [staggerMs] more for each place further down the line.
     * [graceMs]: how long a holder that cannot listen waits to be relieved before it ends Live.
     */
    class Timing(
        val confirmMs: Long = 12_000,
        val successionMs: Long = 3_000,
        val staggerMs: Long = 4_000,
        val graceMs: Long = 7_000,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val view = MutableStateFlow(HandoffState())
    val state = view.asStateFlow()
    /**
     * May touch this phone's own screen: alone, the holder while its own screen is the one in use, or the phone
     * the holder operates. A member that is neither never acts.
     */
    val canAct: Boolean get() = body.here || ((control?.acting ?: true) && !body.away)

    /** Null accepts. Anything else is the short reason this device cannot take over, see [refusalHint]. */
    var onPrepare: ((String, String) -> String?)? = null
    var onHost: ((String, String) -> Unit)? = null
    var onRevoke: (suspend () -> Unit)? = null
    var onStop: (() -> Unit)? = null
    var onPaired: (() -> Unit)? = null
    var onRejected: ((String) -> Unit)? = null
    var onResult: ((Boolean) -> Unit)? = null
    /** The device this one handed control to is listening. Nothing here has to stay ready any more. */
    var onReleased: (() -> Unit)? = null
    /** Control left this device without it asking: taken back, or settled on another member. */
    var onReverted: ((String) -> Unit)? = null

    private var control: MeshControl? = null
    private var model = ""
    private var application: Context? = null
    private var revocation: Job? = null
    private var invitation = ""
    private var discovery: Discovery? = null
    private var retry: Job? = null
    private var fading: Job? = null
    private var savedMac: Wire? = null
    private var everAdmitted = false
    private var selfMuted = false
    private var saveMute: (Boolean) -> Unit = {}
    /** Actual choice being checked for permission or launching. It is not a preference until ready. */
    private var preparingMuted: Boolean? = null
    val sessionMuted get() = preparingMuted ?: control?.startingMuted ?: selfMuted
    private var advertisedBody = ""
    private var decision: Decision? = null
    private var decisionTimeout: Job? = null

    // Never include the held user command in a generated data-class string or diagnostics.
    private class Decision(
        val id: String,
        val term: Int,
        val holder: String,
        val sourceMuted: Boolean?,
        val holderLink: Link?,
        val body: String,
        val target: String,
        val app: String,
        val context: String,
    )

    /** The Controller and Agent share the same settings object, not an independent disk cache. */
    fun bindMute(read: () -> Boolean, save: (Boolean) -> Unit) {
        saveMute = save
        selfMuted = read()
        optionsChanged()
    }

    fun setMuted(muted: Boolean) {
        if (muted == selfMuted && muted == sessionMuted) return
        control?.preferenceChanged(muted)
        remember(muted)
        optionsChanged()
    }

    internal fun remember(muted: Boolean) {
        if (muted != selfMuted) saveMute(muted)
        selfMuted = muted
    }

    fun optionsChanged() {
        if (control != null) announce()
        if (view.value.enabled) publish()
        else view.value = view.value.copy(selfMuted = selfMuted, singleSession = body.single())
    }

    internal fun prepare(app: String, context: String, muted: Boolean): String? {
        val check = onPrepare ?: return "no_session"
        preparingMuted = muted
        return try { check(app, context) } finally { preparingMuted = null }
    }

    private val links = mutableMapOf<String, Link>()
    private val pending = mutableSetOf<Link>()
    private val bridges = mutableMapOf<String, Job>()
    /** The last stop was this phone's own choice, not a peer's and not a fault. Read inside [onStop]. */
    internal var stoppedHere = false
    /** This device's number in the group, 0 to 3. -1 until it has one. */
    internal var slot = -1
        private set
    internal val members: Set<String> get() = links.keys.toSet()

    /** Which phone the model sees and operates, while the holder keeps the one connection. See [BodyHub]. */
    internal val body = BodyHub(this, scope, platform)
    internal val selfId: String get() = localId
    /** This device holds control, Live is on and it is fit to use it. */
    internal val holding: Boolean get() = control?.let { it.holder == localId && !it.paused && it.acting } == true
    /** A transfer of control itself is under way. */
    internal val moving: Boolean get() = control?.let { it.busy || it.awaitingListener } == true || revoking
    /** [id] holds control, Live is on and it is linked to this device. */
    internal fun heldBy(id: String): Boolean = id in links && control?.let { it.holder == id && !it.paused } == true
    internal fun phoneLinked(id: String): Boolean = links[id]?.let { it.phone != null && it.peer != null } == true
    internal fun slotOf(id: String): Int = links[id]?.peer?.slot ?: -1
    internal fun stamped(msg: JSONObject): JSONObject = control?.stamp(msg) ?: msg
    /** [msg] is about this group and this term. */
    internal fun current(msg: JSONObject): Boolean =
        control?.let { msg.optString("group") == it.group && msg.optInt("epoch") == it.term } == true
    internal fun claimAnswered() { control?.claimAnswered() }
    internal fun claimFailed(why: String) { control?.claimFailed(why) }
    internal fun requested(id: String): Boolean = control?.requested(id) == true
    internal val revoking: Boolean get() = revocation?.isActive == true
    internal val ready: Boolean get() = links.isNotEmpty() &&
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

    private fun start(app: Context?, name: String) {
        if (view.value.enabled) return
        application = app
        // A random installation alias distinguishes identical models without exposing a serial.
        if (app != null) {
            val store = app.getSharedPreferences("taku-live-peer", Context.MODE_PRIVATE)
            val known = store.getString("alias", null)
            if (known != null && validUuid(known)) localId = known
            else store.edit().putString("alias", localId).apply()
        }
        model = phoneLabel(name, localId)
        view.value = HandoffState(enabled = true, selfName = model, selfId = localId, role = "waiting",
            selfMuted = selfMuted, singleSession = body.single())
        journal.note("enabled", "self" to HandoffJournal.short(localId))
    }

    fun validCode(code: String) = Wire.parse(code) != null || PhoneListener.accepts(code)

    fun invite(context: Context) = listen(context.applicationContext, Build.MODEL)

    internal fun listen(app: Context?, name: String) {
        if (!available()) return journal.note("invite_refused", "why" to unavailable())
        start(app, name)
        openPhone(Link(listener = true, expected = "", manual = true), null)
    }

    fun cancelInvite() {
        pending.firstOrNull { it.manual && it.listener }?.let { drop(it, "") }
        if (links.isEmpty() && pending.isEmpty() && control == null) disable()
    }

    fun enable(context: Context, code: String, restoring: Boolean = false) =
        join(context.applicationContext, code, Build.MODEL, restoring)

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

    internal fun join(app: Context?, code: String, name: String, restoring: Boolean = false) {
        if (!available()) return journal.note("join_refused", "why" to unavailable())
        val wire = Wire.parse(code)
        if ((wire == null && !PhoneListener.accepts(code)) ||
            (wire != null && (MAC_ID in links || pending.any { it.expected == MAC_ID }))) {
            view.value = view.value.copy(error = "invalid")
            journal.note("join_refused", "why" to if (wire != null) "mac_already_linked" else "invalid_code")
            return
        }
        start(app, name)
        if (wire != null) {
            cancelRetry()
            savedMac = wire.takeIf { restoring }
            openMac(wire, manual = !restoring)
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
        // A rejected first invitation/dial leaves standalone Live usable. Keep the reason visible.
        if (!everAdmitted && pending.isEmpty() && links.isEmpty() && savedMac == null) {
            disable()
            view.value = view.value.copy(error = error)
            return
        }
        if (!wasPending && id != null) {
            control?.lost(id)
            announce()
        } else if (link.manual || links.isEmpty()) publish(error)
        val saved = savedMac
        if (saved != null && (id == MAC_ID || link.wire === saved) && MAC_ID !in links) reconnect(saved)
    }

    private fun describeDevice(packet: JSONObject): JSONObject = packet
        .put("muted", sessionMuted)
        .put("listening", holding && control?.confirmed == true)
        .put("singleSession", body.single())
        .put("canAnchor", holding && body.attached)
        .put("body", if (holding) body.bodyId else "")

    private fun greeting(type: String): JSONObject {
        val msg = frame(type, "mesh" to MESH, "deviceId" to localId, "name" to model,
            "peers" to JSONArray(members.toList()), "epoch" to 0)
        if (slot >= 0) msg.put("slot", slot)
        return describeDevice(control?.describe(msg) ?: msg)
    }

    private fun neighbors(id: String, msg: JSONObject): Set<String> {
        val list = msg.getJSONArray("peers")
        require(list.length() <= 3)
        return (0 until list.length()).map { list.getString(it) }.toSet().also { ids ->
            require(ids.size == list.length() && ids.all { validId(it) && it != id })
        }
    }

    private fun slotOf(msg: JSONObject, key: String = "slot") = (msg.opt(key) as? Int)?.takeIf { it in 0..3 } ?: -1

    /** The numbers taken by the members this device is linked to, and its own. */
    private fun taken(): Set<Int> = (links.values.mapNotNull { it.peer?.slot } + slot).filter { it >= 0 }.toSet()

    private fun lowestFree(used: Set<Int> = taken()) = (0..3).firstOrNull { it !in used } ?: -1

    private fun take(number: Int, why: String) {
        if (number == slot || number !in 0..3) return
        slot = number
        journal.note("slot", "slot" to number, "why" to why)
        val group = control?.group ?: return
        application?.getSharedPreferences("taku-live-peer", Context.MODE_PRIVATE)?.edit()
            ?.putInt("slot", number)?.putString("slot_group", group)?.apply()
    }

    /** The number this device had in this group before, when nobody has taken it since. */
    private fun remembered(group: String): Int {
        val store = application?.getSharedPreferences("taku-live-peer", Context.MODE_PRIVATE) ?: return -1
        return store.getInt("slot", -1).takeIf { it in 0..3 && store.getString("slot_group", null) == group } ?: -1
    }

    /**
     * Every member has its own number. With none yet, take the lowest free one. When two
     * members claim the same one, the larger id moves. Nobody renumbers when someone leaves.
     */
    private fun settleSlot(): Boolean {
        val group = control?.group ?: return false
        val others = links.values.mapNotNull { it.peer }.filter { it.slot >= 0 }
        val clash = others.any { it.slot == slot && successionOrder.compare(localId, it.id) > 0 }
        if (slot >= 0 && !clash) return false
        val used = others.map { it.slot }.toSet()
        val old = remembered(group).takeIf { slot < 0 && it !in used }
        take(old ?: lowestFree(used), if (clash) "collision" else if (old != null) "remembered" else "lowest_free")
        return true
    }

    private fun admit(link: Link, msg: JSONObject) {
        val id = msg.getString("deviceId")
        val version = msg.optInt("mesh")
        if (version != MESH) {
            // An older build cannot follow a confirmed take-over. Say so instead of dropping it silently.
            journal.note("peer_needs_update", "peer" to HandoffJournal.short(id), "mesh" to version)
            return drop(link, "upgrade")
        }
        require(validId(id) && id != localId && id !in links && links.size < 3)
        require((id == MAC_ID) == (link.ws != null) && (link.expected.isEmpty() || link.expected == id))
        require(msg.getString("type") == (if (link.listener) "hello" else "welcome"))
        val name = msg.getString("name").filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim().take(48)
        require(name.isNotBlank())
        val remote = neighbors(id, msg)
        require(((members + remote + id) - localId).size <= 3)
        val epoch = msg.getInt("epoch")
        val old = control
        require(old?.busy != true)
        var restarted = false
        val group = when {
            old != null -> {
                // A fresh newcomer may join via the displayed QR. An introduction
                // can only close a missing edge in the already authenticated group.
                require((epoch == 0 && link.listener && link.manual) || old.reconcile(msg))
                old
            }
            epoch == 0 -> {
                require(link.listener && link.manual && remote.isEmpty())
                // A new group starts stopped: nobody listens until somebody starts Live.
                MeshControl(this, scope, localId, uuid(), 1, id, true)
            }
            else -> {
                val gid = msg.getString("group")
                val owner = msg.getString("holder")
                require(epoch in 1 until Int.MAX_VALUE && validUuid(gid) && validId(owner))
                // The group may name this device holder at a two-party genesis, or because it
                // held control when its process went away. Then it has nothing running, see below.
                restarted = owner == localId && !(!link.listener && epoch == 1 && remote.isEmpty() && msg.optBoolean("genesis"))
                MeshControl(this, scope, localId, gid, epoch, owner, msg.getBoolean("paused"))
            }
        }
        control = group
        var theirs = slotOf(msg)
        if (link.listener) {
            val welcome = greeting("welcome").put("genesis", old == null && epoch == 0)
            if (theirs < 0) {
                // The one showing the code numbers itself first, then the newcomer.
                if (slot < 0) take(remembered(group.group).takeIf { it >= 0 && it !in taken() } ?: lowestFree(), "inviter")
                theirs = lowestFree()
                if (theirs >= 0) welcome.put("assign", theirs)
            }
            if (slot >= 0) welcome.put("slot", slot)
            check(link.write(welcome))
        } else if (slot < 0) {
            val given = slotOf(msg, "assign")
            if (given >= 0 && given != theirs) take(given, "assigned")
        }
        link.timer?.cancel()
        pending.remove(link)
        link.peer = HandoffPeer(id, name, theirs, msg.opt("muted") as? Boolean,
            msg.opt("singleSession") == true, msg.opt("canAnchor") == true)
        link.neighbors = remote + localId
        links[id] = link
        everAdmitted = true
        readBody(id, msg)
        if (link.manual && link.listener) invitation = ""
        if (link.wire != null) {
            cancelRetry()
            if (msg.optBoolean("remember")) {
                savedMac = link.wire
                if (link.manual) onPaired?.invoke()
            }
        }
        journal.note("link_admitted", *describe(link), "links" to links.size, "term" to group.term,
            "holder" to HandoffJournal.short(group.holder), "group" to if (old == null) "new" else "existing",
            "slot" to theirs.takeIf { it >= 0 })
        settleSlot()
        if (old != null && epoch != 0 && msg.optBoolean("paused") && !old.paused && msg.optInt("epoch") == old.term) old.stop()
        if (group.paused && epoch != 0 && !msg.optBoolean("paused") && msg.optInt("epoch") == group.term) send(id, group.stamp(frame("stop")))
        group.joined()
        publish("")
        announce()
        // Nothing is listening here, and the group believes this device is. End Live cleanly.
        if (restarted && !group.paused) group.stop("restarted")
    }

    internal fun send(to: String, msg: JSONObject): Boolean = links[to]?.write(msg) == true

    /** Who this device is linked to, its number, and who it believes holds control. */
    internal fun announce() {
        val packet = describeDevice(frame("links", "peers" to JSONArray(members.toList())))
        control?.describe(packet)
        if (slot >= 0) packet.put("slot", slot)
        for (id in members) send(id, packet)
        repair()
    }

    /** Only the holder can name the screen in use. Its claim never grants local input authority. */
    private fun readBody(from: String, msg: JSONObject) {
        control?.readStatus(from, msg)
        if (from == MAC_ID || !heldBy(from) || !current(msg) || msg.optString("holder") != from) return
        // A new witness may hear the holder before its direct edge to the body is established.
        // Keep only the id, and never expose it until publish() has a corresponding authenticated link.
        advertisedBody = msg.optString("body").takeIf { validUuid(it) && it != from }.orEmpty()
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
                val theirs = slotOf(msg)
                if (msg.has("group") && !current(msg)) control?.yielded(peer.id, msg)
                val update = current(msg)
                link.peer = peer.copy(
                    slot = if (theirs >= 0) theirs else peer.slot,
                    muted = if (update) msg.opt("muted") as? Boolean ?: peer.muted else peer.muted,
                    singleSession = if (update) msg.opt("singleSession") == true else peer.singleSession,
                    canAnchor = if (update) msg.opt("canAnchor") == true else peer.canAnchor,
                )
                val moved = settleSlot()
                readBody(peer.id, msg)
                publish()
                if (moved) announce() else repair()
            }
            "bridge", "offer", "dial" -> introduce(peer.id, msg)
            // Between phones only. The Mac neither sends nor is sent these.
            "embody", "embodied", "disembody" -> if (link.phone != null) body.receive(peer.id, msg)
            else -> control?.receive(peer.id, msg)
        }
    }

    internal fun heard(from: String, muted: Boolean) {
        val link = links[from] ?: return
        link.peer = link.peer?.copy(muted = muted)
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
        // A body exists only under the holder that asked for it, and while the two are linked.
        body.check()
        val current = control
        val connected = links.isNotEmpty()
        // Without a group this device is on its own. With one, its role holds even while every link is down.
        val role = current?.role ?: "waiting"
        val peers = links.values.mapNotNull { it.peer }
        val owner = if (role == "paused" || role == "waiting") "" else current?.holder.orEmpty()
        val peer = peers.find { it.id == owner } ?: peers.singleOrNull()
        val before = view.value
        if (owner.isEmpty() || owner == localId || owner != before.ownerId && before.ownerId.isNotEmpty()) advertisedBody = ""
        val activeBody = when {
            owner == localId -> body.bodyId
            advertisedBody == localId -> advertisedBody.takeIf { body.here }.orEmpty()
            phoneLinked(advertisedBody) -> advertisedBody
            else -> ""
        }
        val refusal = current?.refusal?.takeIf { error in REASONED }
        val projected = before.copy(
            connected = connected, peer = peer?.name.orEmpty(), peers = peers,
            role = role, ownerId = owner, meshReady = ready, selfSlot = slot,
            bodyId = activeBody, bodyAsked = body.asking,
            selfMuted = selfMuted, singleSession = body.single(), canAnchor = holding && body.attached,
            ownerMuted = if (owner == localId) sessionMuted else links[owner]?.peer?.muted,
            listening = current?.confirmed == true,
            pendingTargetId = body.pendingTarget.ifEmpty { current?.pendingTarget.orEmpty() },
            reconnecting = savedMac != null && MAC_ID !in links,
            takingOver = current?.owing == true && role == "host",
            holderLost = current?.orphaned == true && role == "transferring",
            error = error,
            refusal = refusal?.reason.orEmpty(),
            refusalDeviceId = refusal?.deviceId.orEmpty(),
            inviting = pending.any { it.manual && it.listener },
            connecting = pending.any { it.manual && !it.listener },
            inviteCode = invitation,
        )
        if (decision?.let { !valid(it, projected) } == true) forgetDecision()
        view.value = projected.copy(
            confirmationId = decision?.id.orEmpty(),
            confirmationTargetId = decision?.target.orEmpty(),
            canCancel = decision != null || body.asking || current?.canCancel == true,
        )
        val after = view.value
        if (owner == localId && before.bodyId != activeBody) announce()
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

    /** Restore a previous screen after a failed full handoff, never the user's command. The other
     * phone must still be on its original link and pass its screen permission checks again. */
    internal fun previousScreen(): (() -> Unit)? {
        val group = control ?: return null
        val id = body.bodyId.takeIf { body.away } ?: return null
        val original = links[id] ?: return null
        return {
            val term = group.term
            scope.launch {
                // A synchronous start can report ready inside the release callback itself.
                yield()
                if (control === group && group.term == term && group.confirmed && holding &&
                    links[id] === original && !moving && !body.away && !body.asking && decision == null &&
                    view.value.keepsMic(id)) {
                    body.switchTo(id, "", "")
                }
            }
        }
    }

    private fun requiresChoice(state: HandoffState, target: String): Boolean =
        state.ownerId.isNotEmpty() && !state.keepsMic(target) &&
            state.ownerMuted != false && state.mutedAt(target) == false

    private fun valid(d: Decision, state: HandoffState): Boolean =
        control?.term == d.term && state.ownerId == d.holder && state.bodyId == d.body &&
            d.holderLink === links[d.holder] && state.ownerMuted == d.sourceMuted &&
            (d.target == localId || d.target in links) && !moving && !body.asking && requiresChoice(state, d.target)

    private fun forgetDecision() {
        decisionTimeout?.cancel()
        decisionTimeout = null
        decision = null
    }

    private fun ask(to: String, app: String = "", context: String = ""): Boolean {
        val c = control ?: return false
        if (moving || body.asking || decision != null || app.length > 80 || context.length > 1500) return false
        val d = Decision(uuid(), c.term, c.holder, view.value.ownerMuted, links[c.holder], view.value.bodyId, to, app, context)
        decision = d
        decisionTimeout = scope.launch {
            delay(30_000)
            if (decision === d) {
                forgetDecision()
                publish("timeout")
            }
        }
        publish("")
        return decision === d
    }

    /** A preference change, reconnection, second request or a new term cannot inherit this approval. */
    fun confirm(muted: Boolean, confirmationId: String): Boolean {
        val d = decision ?: return false
        if (d.id != confirmationId || !valid(d, view.value)) return false
        forgetDecision()
        publish("")
        return if (d.target == localId) claim(muted) else dispatchTransfer(d.app, d.context, d.target, muted)
    }

    fun cancel(): Boolean {
        if (decision != null) {
            forgetDecision()
            publish("")
            return true
        }
        return body.cancel() || control?.cancel() == true
    }

    /** No change of owner or microphone while waiting for an explicit choice. */
    fun transfer(app: String = "", context: String = "", targetId: String? = null): Boolean {
        val to = targetId ?: members.singleOrNull() ?: return false
        if ((!holding && !body.here) || to !in links || moving || body.asking || decision != null) return false
        if (requiresChoice(view.value, to)) return ask(to, app, context)
        return dispatchTransfer(app, context, to, null)
    }

    /** Called by the active body only on the private link it shares with this holder. */
    internal fun requestedTransfer(target: String, muted: Boolean?): Boolean {
        if (!body.away || !holding || target !in links || moving || body.asking || decision != null) return false
        if (requiresChoice(view.value, target) && muted == null) return false
        return dispatchTransfer("", "", target, muted)
    }

    private fun dispatchTransfer(app: String, context: String, to: String, muted: Boolean?): Boolean {
        if (!holding) return body.here && app.isEmpty() && context.isEmpty() && body.forward(to, muted)
        if (body.single() && view.value.keepsMic(to)) return body.switchTo(to, app, context) == true
        return control?.transfer(app, context, to, muted) == true
    }

    /** Called before the controller leaves the panel, so a decision can still be made on this phone. */
    fun requestClaim(): Boolean {
        if (decision != null || moving || body.asking) return false
        if (!requiresChoice(view.value, localId)) return true
        ask(localId)
        return false
    }

    /** A phone receiving control through a shared link keeps the listening phone's choice intact. */
    fun reclaim() {
        if (requestClaim()) claim(null)
    }

    private fun claim(muted: Boolean?): Boolean {
        if (view.value.error.isNotEmpty()) publish("")
        if (holding && body.away) {
            body.home("switched_back")
            return true
        }
        return control?.reclaim(muted) == true
    }

    fun result(ok: Boolean) { control?.result(ok) }
    fun stop() { control?.stop() }

    /** This device's Live session hears the user. Tells the group, and whoever waits to let go. */
    fun listening() { control?.listening() }

    /** This device was given control and cannot listen. */
    fun unready(why: String) { control?.unready(why) }

    /** This device holds control and has not started listening yet. */
    val owing: Boolean get() = control?.owing == true

    /** Tests only: one link breaks, as when two devices lose sight of each other. */
    internal fun cut(id: String) {
        links[id]?.let { drop(it, "disconnected") }
    }

    fun disable() {
        // Leaving as an idle witness does not interrupt a transfer between the
        // remaining devices. A local Live session is always closed on departure.
        body.dispose()
        val current = control
        if (view.value.enabled) journal.note("disabled", "role" to current?.role, "links" to links.size)
        when {
            current == null -> Unit
            // Leaving while listening hands the turn to whoever is next. It never stops the others.
            current.holder == localId && !current.paused && links.isNotEmpty() && !current.busy -> {
                current.leave()
                stoppedHere = true
                onStop?.invoke()
            }
            (current.role == "standby" || current.role == "paused") && !current.busy -> {
                stoppedHere = true
                onStop?.invoke()
            }
            else -> current.stop()
        }
        current?.dispose()
        control = null
        forgetDecision()
        onPaired = null
        everAdmitted = false
        advertisedBody = ""
        savedMac = null
        cancelRetry()
        for (job in bridges.values) job.cancel()
        bridges.clear()
        val all = links.values + pending
        links.clear()
        pending.clear()
        all.forEach { it.close() }
        invitation = ""
        slot = -1
        fading?.cancel()
        fading = null
        application = null
        view.value = HandoffState(selfMuted = selfMuted, singleSession = body.single())
    }

    private companion object {
        const val MESH = 3
        val TRANSIENT = setOf("denied", "timeout", "busy", "reverted", "unready")
        val REASONED = setOf("denied", "reverted", "unready")
        val HEALTHY = setOf("host", "standby")
        const val FADE_MS = 20_000L
    }
}
