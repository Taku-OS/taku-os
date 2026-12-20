package org.agentos.live.handoff

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

internal const val MAC_ID = "mac"
internal fun uuid() = UUID.randomUUID().toString()
private val identifier = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")
internal fun validId(id: String) = id == MAC_ID || validUuid(id)
internal fun validUuid(id: String) = identifier.matches(id)
internal fun frame(type: String, vararg items: Pair<String, Any>) = JSONObject().apply {
    put("type", type)
    items.forEach { (k, v) -> put(k, v) }
}

/** Phones in id order, the Mac last. Every member sorts the same way, so every member names the same successor. */
internal val successionOrder: Comparator<String> = compareBy<String> { it == MAC_ID }.thenBy { it }

/**
 * Control v3. The holder is the one device that listens and acts. It alone issues the next
 * term, and the others witness it. Three things keep somebody listening:
 * a new holder has to say `listening`, or the previous one takes control back (`revert`);
 * a holder that vanishes is replaced after a short wait (`commit` with `takeover`);
 * and a stop only ends Live for the group, it never strands the token.
 * Everything including cancellation and local execution barriers runs on main.
 */
internal class MeshControl(
    private val node: HandoffNode,
    private val scope: CoroutineScope,
    val self: String,
    val group: String,
    var term: Int,
    var holder: String,
    var paused: Boolean,
) {
    private class Move(
        val id: String,
        val target: String,
        val app: String,
        val context: String,
        val waiting: MutableSet<String> = mutableSetOf(),
        val muted: Boolean = false,
        val requestId: String = "",
    ) {
        var releasing = false
        var cancelled = false
        var timer: Job? = null
    }

    /** What the previous holder keeps until the new one is heard. */
    private class Fallback(val id: String, val epoch: Int, val target: String, val restore: (() -> Unit)?) {
        var timer: Job? = null
    }

    private var move: Move? = null
    private var claim: Job? = null
    private var claimId = ""
    private var claimMuted: Boolean? = null
    /** Set only while the local session is launching, never while awaiting somebody else's reply. */
    var startingMuted: Boolean? = null
        private set
    val pendingTarget get() = move?.target ?: if (claim != null) self else fallback?.target.orEmpty()
    val canCancel get() = claim != null || move?.let { !it.cancelled && (self == holder || it.target == self) } == true
    private var fallback: Fallback? = null
    private var restoreScreen: (() -> Unit)? = null
    private var succession: Job? = null
    private var giveUp: Job? = null
    private var replyTo = ""
    private var receiptFrom = ""
    /** Who held control before this term. The first choice when the holder is lost. */
    var previous = ""
        private set
    /** This device holds control and has not yet said that it is listening. */
    var owing = false
        private set
    /** The current holder got there by taking over from a lost one, in this term. */
    private var viaTakeover = false
    /** This device said it cannot listen. It holds the token until someone takes it, and does nothing with it. */
    private var declined = false
    /** Holding control and fit to use it. */
    val acting get() = role == "host" && !declined
    /** The holder that said it cannot listen. Somebody takes over from it as from a lost one. */
    private var unreadyHolder = ""
    /** Bind a failure to the device we asked, even if the previous holder has since recovered. */
    data class Refusal(val deviceId: String, val reason: String)
    var refusal: Refusal? = null
        private set
    val busy get() = move != null
    /** The holder is not linked to this device. Somebody will take over unless Live is off. */
    val orphaned get() = holder != self && holder !in node.members
    /** Nobody is listening although Live is on: the holder is unreachable, or said it cannot. */
    private val gone get() = !paused && holder != self && (orphaned || unreadyHolder == holder)
    val awaitingListener get() = fallback != null
    private var readyTerm = -1
    val confirmed get() = readyTerm == term && !paused && !gone && !owing && !declined

    /** A new link can learn that the owner is ready. Only a real listening frame releases the old session. */
    fun readStatus(from: String, msg: JSONObject) {
        if (!paused && fallback == null && from != unreadyHolder && from == holder &&
            msg.optString("holder") == from && msg.opt("listening") == true &&
            msg.optString("group") == group && msg.optInt("epoch") == term) readyTerm = term
    }
    val role get() = when {
        move?.releasing == true -> "transferring"
        paused -> "paused"
        self == holder -> "host"
        gone -> "transferring"
        else -> "standby"
    }

    fun stamp(msg: JSONObject): JSONObject = msg.put("group", group).put("epoch", term)
    fun describe(msg: JSONObject): JSONObject = stamp(msg).put("holder", holder).put("paused", paused)

    /**
     * Two members that meet again may have seen different terms. The higher term wins, and at
     * the same term the holder that sorts first. False when [msg] is from another group.
     */
    fun reconcile(msg: JSONObject): Boolean {
        if (msg.optString("group") != group) return false
        val theirs = msg.optInt("epoch")
        val named = msg.optString("holder")
        if (theirs < 1 || !validId(named)) return false
        if (theirs == term && named == holder) return true
        if (theirs > term || (theirs == term && successionOrder.compare(named, holder) < 0)) {
            log("reconciled", "holder" to short(named), "their_term" to theirs, "was" to short(holder))
            install(named, theirs, msg.optBoolean("paused"), takeover = false)
        }
        return true
    }

    /** Another device's word on who holds control replaces ours. */
    private fun install(to: String, at: Int, pause: Boolean, takeover: Boolean) {
        val mine = holder == self && to != self
        val live = !paused
        clear()
        dropFallback()
        succession?.cancel()
        succession = null
        giveUp?.cancel()
        giveUp = null
        if (holder != to) previous = holder
        holder = to
        term = at
        readyTerm = -1
        paused = pause
        owing = false
        startingMuted = null
        viaTakeover = takeover
        unreadyHolder = ""
        declined = false
        replyTo = ""
        receiptFrom = ""
        node.publish("")
        if (mine && live) {
            node.onReverted?.invoke("superseded")
            // Only the holder itself may say that it gave way. Members that missed the other commit learn it here.
            node.announce()
        }
    }

    private fun send(to: String, type: String, vararg args: Pair<String, Any>) =
        node.send(to, stamp(frame(type, *args)))

    private fun log(kind: String, vararg fields: Pair<String, Any?>) =
        node.journal.note(kind, *fields, "term" to term)
    private fun short(id: String?) = HandoffJournal.short(id)

    private fun arm(m: Move) {
        clearClaim()
        move = m
        m.timer = scope.launch {
            delay(if (holder == self) 15_000 else 19_000)
            if (move === m) {
                log("transfer_timeout", "target" to short(m.target), "waiting_for" to m.waiting.joinToString { it.take(4) }.ifEmpty { null },
                    "releasing" to m.releasing)
                when {
                    holder == self && !m.releasing -> reject("timeout")
                    holder == self -> stop("timeout")
                    // A witness only forgets the attempt. The holder still holds.
                    else -> {
                        clear()
                        node.publish("timeout")
                    }
                }
            }
        }
    }

    private fun clear() {
        move?.timer?.cancel()
        move = null
        restoreScreen = null
        clearClaim()
    }

    private fun clearClaim() {
        claim?.cancel()
        claim = null
        claimId = ""
        claimMuted = null
    }

    fun requested(id: String): Boolean = claim != null && id == claimId

    /** A preference change while the destination is being prepared invalidates its preview. */
    fun preferenceChanged(muted: Boolean) {
        if (canCancel) cancel()
        if (startingMuted != null && holder == self) startingMuted = muted
    }

    fun cancel(): Boolean {
        if (claim != null) {
            send(holder, "abort", "requestId" to claimId, "error" to "cancelled")
            clearClaim()
            node.publish("cancelled")
            return true
        }
        val m = move ?: return false
        if (!canCancel) return false
        if (holder == self) {
            if (m.releasing) {
                // Revocation is a barrier. Do not return authority until local input is drained.
                m.cancelled = true
                node.publish()
            } else reject("cancelled")
        } else {
            send(holder, "abort", "id" to m.id, "error" to "cancelled")
            clear()
            node.publish("cancelled")
        }
        return true
    }

    private fun dropFallback() {
        fallback?.timer?.cancel()
        fallback = null
    }

    fun dispose() {
        clear()
        dropFallback()
        succession?.cancel()
        succession = null
        giveUp?.cancel()
        giveUp = null
        owing = false
        startingMuted = null
        readyTerm = -1
        unreadyHolder = ""
        declined = false
        receiptFrom = ""
        replyTo = ""
    }

    /** Ends Live for the group. Whoever held control keeps it, for the next start. */
    fun stop(error: String = "", notify: Boolean = true, from: String? = null) {
        val changed = !paused || busy || claim != null
        if (changed) {
            log("stop", "by" to (short(from) ?: "local"), "why" to error.ifEmpty { null }, "was" to role)
            // A fault this phone noticed is the group's doing as much as a peer's stop is.
            node.stoppedHere = from == null && error.isEmpty()
        }
        dispose()
        paused = true
        if (notify && changed) for (peer in node.members) send(peer, "stop")
        node.publish(error)
        if (changed) node.onStop?.invoke()
    }

    fun lost(id: String) {
        if (id == replyTo) replyTo = ""
        if (id == receiptFrom) receiptFrom = ""
        log("peer_lost", "peer" to short(id), "was_holder" to (holder == id), "mid_transfer" to busy)
        val m = move
        when {
            fallback?.target == id -> revert("link_lost")
            m != null && holder == self -> {
                // A releasing move is settled by the release itself, which sees that the target has gone.
                if (m.target == id && !m.releasing) reject("disconnected")
                else if (!m.releasing && m.waiting.remove(id)) proceed(m)
                node.publish()
            }
            holder == id -> {
                clear()
                if (paused) node.publish("") else succeed()
            }
            else -> node.publish("")
        }
    }

    /** A link came up. The holder may be back, or this device may be the one that has to act. */
    fun joined() {
        if (!gone) {
            succession?.cancel()
            succession = null
        }
    }

    /** Nobody is listening. Wait, then the first member in line takes over, then the next. [now]: the holder said so itself. */
    private fun succeed(now: Boolean = false) {
        succession?.cancel()
        succession = null
        // With no link left there is nobody to tell. The greeting settles it when one comes back.
        if (!gone || fallback != null || node.members.isEmpty()) return node.publish("")
        val lost = holder
        val wasMuted = node.state.value.ownerMuted
        val line = line()
        val place = line.indexOf(self).coerceAtLeast(0)
        log("holder_lost", "holder" to short(lost), "successor" to short(line.firstOrNull()), "place" to place,
            "why" to if (orphaned) "link_lost" else "unready")
        node.publish("")
        succession = scope.launch {
            delay((if (now) 0 else node.timing.successionMs) + place * node.timing.staggerMs)
            if (holder != lost || !gone || busy) return@launch
            // A device that could not listen either leaves the turn to the next in line.
            // A lost or older holder cannot approve a transition out of mute.
            val muted = node.sessionMuted || wasMuted != false
            val why = node.prepare("", "", muted)
            if (why == null) {
                succession = null
                return@launch takeOver(if (orphaned) "holder_lost" else "holder_unready", muted)
            }
            log("succession_skipped", "why" to why)
            // Everyone has had a turn and nobody could: Live is over, and every member should show that.
            delay((line.size - place) * node.timing.staggerMs)
            succession = null
            if (holder == lost && gone && !busy) stop("unready")
        }
    }

    /** This device leaves the group while it listens. The others carry on without a stop. */
    fun leave() {
        if (holder != self || paused) return
        log("leaving")
        for (peer in node.members) send(peer, "unready", "why" to "leaving")
    }

    /** The previous holder first, then everyone still here in [successionOrder]. Never the holder that is gone. */
    private fun line(): List<String> {
        val here = (node.members + self - holder).sortedWith(successionOrder)
        return if (previous != holder && previous in here) listOf(previous) + (here - previous) else here
    }

    private fun takeOver(why: String, muted: Boolean) {
        clear()
        dropFallback()
        succession?.cancel()
        succession = null
        if (holder != self) previous = holder
        term++
        holder = self
        paused = false
        viaTakeover = true
        unreadyHolder = ""
        declined = false
        owing = true
        startingMuted = muted
        refusal = null
        receiptFrom = ""
        replyTo = ""
        log("takeover", "from" to short(previous), "why" to why)
        val envelope = stamp(frame("commit", "id" to uuid(), "target" to self, "takeover" to true))
        for (peer in node.members) node.send(peer, envelope)
        node.publish("")
        node.announce()
        expectListening()
        node.onHost?.invoke("", "")
    }

    /** The user wants this device to listen. Take control by whichever route is open. */
    fun reclaim(muted: Boolean? = null): Boolean {
        val blocked = when {
            busy -> "transfer_in_progress"
            claim != null -> "already_asked"
            fallback != null -> "transfer_in_progress"
            node.revoking -> "releasing"
            else -> null
        }
        if (blocked != null) {
            log("reclaim_ignored", "why" to blocked)
            return false
        }
        val choice = node.sessionMuted || muted == true
        when {
            self == holder && !paused -> return false
            // Live is off, or nobody is listening: there is no one to ask, and no one to take it from.
            paused || gone -> {
                val why = node.prepare("", "", choice)
                if (why != null) {
                    refusal = Refusal(self, why)
                    log("reclaim_ignored", "why" to why)
                    node.publish("denied")
                    return false
                } else takeOver("claim", choice)
            }
            else -> {
                val request = uuid()
                val stays = node.state.value.keepsMic(self)
                if (!send(holder, "reclaim", "requestId" to request, "muted" to choice, "stay" to stays)) {
                    log("reclaim_ignored", "why" to "holder_unreachable")
                    node.publish("disconnected")
                    return false
                }
                claimId = request
                claimMuted = choice
                log("reclaim", "from" to short(holder))
                claim = scope.launch {
                    delay(16_000)
                    clearClaim()
                    log("reclaim_timeout", "holder" to short(holder))
                    node.publish("timeout")
                }
                node.publish("")
            }
        }
        return true
    }

    /** The holder answered a request for control in another way, by making this device the body. */
    fun claimAnswered() {
        if (claim == null) return
        clearClaim()
        log("reclaim_answered", "how" to "body")
        node.publish()
    }

    /** A screen-only claim can also be denied before a session starts. Release the local waiter. */
    fun claimFailed(why: String) {
        if (claim == null) return
        clearClaim()
        refusal = Refusal(self, why)
        log("reclaim_failed", "why" to why)
        node.publish("denied")
    }

    private fun valid(app: String, context: String) = app.length <= 80 && context.length <= 1500 &&
        app.none { it.code < 32 }

    fun transfer(app: String, context: String, targetId: String?, muted: Boolean? = null): Boolean {
        val to = targetId ?: node.members.singleOrNull()
        val blocked = when {
            to == null -> "no_single_target"
            paused -> "paused"
            self != holder -> "not_holder"
            to == self -> "target_is_self"
            else -> null
        }
        if (blocked != null) {
            log("transfer_refused_locally", "why" to blocked, "target" to short(to))
            return false
        }
        return begin(checkNotNull(to), app, context, muted)
    }

    private fun begin(to: String, app: String, context: String, choice: Boolean?, requestId: String = ""): Boolean {
        val targetMuted = node.state.value.mutedAt(to)
        val blocked = when {
            busy -> "transfer_in_progress"
            fallback != null -> "transfer_in_progress"
            owing -> "taking_over"
            node.revoking -> "releasing"
            !valid(app, context) -> "invalid_request"
            to != self && to !in node.members -> "target_not_linked"
            targetMuted == null && node.sessionMuted -> "upgrade"
            targetMuted == false && node.sessionMuted && choice == null -> "confirm_mic"
            targetMuted == true && choice == false -> "mic_changed"
            term >= Int.MAX_VALUE - 1 -> "term_exhausted"
            else -> null
        }
        if (blocked != null) {
            log("transfer_refused_locally", "why" to blocked, "target" to short(to))
            if (blocked == "upgrade") node.publish("upgrade")
            return false
        }
        val muted = targetMuted == true || choice == true
        if (to == self) {
            val why = node.prepare(app, context, muted)
            if (why != null) {
                log("transfer_refused_locally", "why" to why, "target" to "self")
                refusal = Refusal(self, why)
                node.publish("denied")
                return false
            }
        }
        val m = Move(uuid(), to, app, context, node.members.toMutableSet(), muted, requestId)
        arm(m)
        refusal = null
        log("transfer_begin", "target" to short(to), "app" to app.ifEmpty { null }, "context_chars" to context.length,
            "witnesses" to node.members.size - if (to == self) 0 else 1)
        node.publish("")
        for (peer in node.members) {
            val envelope = frame(if (to == peer) "prepare" else "watch", "id" to m.id, "target" to to)
            if (to == peer) {
                envelope.put("app", app).put("context", context)
                    .put("muted", muted).put("fromMuted", node.sessionMuted)
                if (requestId.isNotEmpty()) envelope.put("requestId", requestId)
            }
            if (!node.send(peer, stamp(envelope))) {
                if (peer == to) {
                    reject("disconnected")
                    return false
                }
                m.waiting.remove(peer)
            }
        }
        proceed(m)
        return true
    }

    private fun reject(reason: String, why: String = "", by: String? = null) {
        val m = move ?: return
        for (peer in node.members) send(peer, "abort", "id" to m.id, "error" to reason)
        clear()
        refusal = why.takeIf { it.isNotEmpty() }?.let { Refusal(m.target, it) }
        log("transfer_rejected", "target" to short(m.target), "why" to reason, "detail" to why.ifEmpty { null }, "by" to short(by))
        node.publish(reason)
        if (reason != "cancelled") node.onRejected?.invoke(if (reason == "denied" && why.isNotEmpty()) "denied:$why" else reason)
    }

    private fun offer(from: String, msg: JSONObject, target: Boolean) {
        val id = msg.getString("id")
        val to = msg.getString("target")
        if (holder != from || !validUuid(id) || (to == self) != target) return
        val app = if (target) msg.getString("app") else ""
        val context = if (target) msg.getString("context") else ""
        val requestId = msg.optString("requestId")
        val proposed = msg.opt("muted") as? Boolean
        val source = msg.opt("fromMuted") as? Boolean
        val known = node.state.value.mutedAt(from)
        // Before the additive v3 fields, a passive recipient cannot know whether a microphone was live.
        // Let an older sender transfer the screen without ever opening a microphone.
        val muted = node.sessionMuted || source == null || known == null || proposed != false
        val why = when {
            !validId(to) || paused -> "invalid_request"
            target && requestId.isNotEmpty() && !requested(requestId) -> "cancelled"
            busy -> "transfer_in_progress"
            node.revoking -> "releasing"
            !valid(app, context) -> "invalid_request"
            !target -> null
            proposed == false && node.sessionMuted -> "mic_changed"
            source != null && known != null && source != known -> "mic_changed"
            claimMuted == true && !muted -> "mic_changed"
            else -> node.prepare(app, context, muted)
        }
        val ok = why == null
        log(if (target) "prepare_received" else "watch_received", "from" to short(from), "target" to short(to),
            "app" to app.ifEmpty { null }, "context_chars" to context.length.takeIf { target }, "ok" to ok, "why" to why)
        if (ok) {
            val lostRace = !target && claim != null
            arm(Move(id, to, app, context, muted = muted, requestId = requestId))
            node.publish(if (lostRace) "busy" else "")
        } else if (target && why != "cancelled") {
            clearClaim()
            refusal = Refusal(self, why.orEmpty())
            node.publish("denied")
        }
        if (ok) send(from, "ready", "id" to id, "ok" to true)
        else send(from, "ready", "id" to id, "ok" to false, "why" to why.orEmpty())
    }

    private fun acknowledge(from: String, msg: JSONObject) {
        val m = move ?: return
        if (self != holder || m.releasing || msg.optString("id") != m.id || !m.waiting.remove(from)) return
        val detail = msg.optString("why").filter { it.isLetterOrDigit() || it == '_' }.take(40)
        log("ready_received", "from" to short(from), "ok" to msg.optBoolean("ok"), "why" to detail.ifEmpty { null },
            "still_waiting" to m.waiting.size)
        if (!msg.optBoolean("ok")) {
            // Only the device that would take over can refuse. A witness that is busy is told the outcome anyway.
            if (from == m.target) return reject(if (detail == "cancelled") detail else "denied", detail.ifEmpty { "target_declined" }, from)
        }
        proceed(m)
    }

    /** Everyone still linked has answered: let go here, then commit. */
    private fun proceed(m: Move) {
        if (move !== m || m.releasing || m.waiting.isNotEmpty()) return
        val restore = node.previousScreen()
        m.releasing = true
        node.publish("")
        if (paused) commit(m) else node.revoke { safe ->
            if (move === m) {
                when {
                    !safe -> stop("unavailable")
                    m.cancelled || (m.target != self && m.target !in node.members) -> {
                        // No COMMIT was sent. Reopen only the original session, with its original choice.
                        reject(if (m.cancelled) "cancelled" else "disconnected")
                        restoreScreen = restore
                        owing = true
                        expectListening()
                        node.onHost?.invoke("", "")
                    }
                    else -> commit(m, restore)
                }
            }
        }
    }

    private fun commit(m: Move, restore: (() -> Unit)? = null) {
        val was = holder
        clear()
        term++
        holder = m.target
        startingMuted = m.muted.takeIf { holder == self }
        paused = false
        if (was != holder) previous = was
        viaTakeover = false
        unreadyHolder = ""
        declined = false
        receiptFrom = if (m.app.isNotEmpty()) holder else ""
        replyTo = ""
        refusal = null
        log("commit", "from" to short(was), "to" to short(holder))
        dropFallback()
        if (holder != self) {
            val f = Fallback(m.id, term, holder, restore)
            fallback = f
            f.timer = scope.launch {
                delay(node.timing.confirmMs)
                if (fallback === f) revert("timeout")
            }
        }
        val envelope = stamp(frame("commit", "id" to m.id, "target" to holder))
        // Witnesses first. A link that fails here is about to be reported lost, which settles it.
        for (peer in node.members.sortedBy { it == holder }) node.send(peer, envelope)
        node.publish("")
        if (holder == self) {
            owing = true
            expectListening()
            node.onHost?.invoke(m.app, m.context)
        }
    }

    /** The new holder was not heard: control comes back to this device, which had it last, and it listens again. */
    private fun revert(why: String) {
        val f = fallback ?: return
        dropFallback()
        if (holder != f.target || term != f.epoch) return
        log("revert", "from" to short(holder), "why" to why)
        previous = holder
        term++
        holder = self
        startingMuted = null
        paused = false
        viaTakeover = false
        unreadyHolder = ""
        declined = false
        receiptFrom = ""
        refusal = Refusal(f.target, why)
        // Like a commit, a revert carries the term it begins.
        restoreScreen = f.restore
        for (peer in node.members) send(peer, "revert", "id" to f.id, "why" to why)
        owing = true
        node.publish("reverted")
        node.announce()
        expectListening()
        node.onHost?.invoke("", "")
    }

    private fun reverted(from: String, msg: JSONObject) {
        if (from != previous || holder == from || paused || msg.optInt("epoch") != term + 1) {
            return log("revert_ignored", "from" to short(from), "their_term" to msg.optInt("epoch"))
        }
        val mine = holder == self
        log("reverted", "to" to short(from), "why" to msg.optString("why").take(40).ifEmpty { null }, "was_host" to mine)
        clear()
        succession?.cancel()
        succession = null
        giveUp?.cancel()
        giveUp = null
        previous = holder
        holder = from
        term++
        owing = false
        startingMuted = null
        viaTakeover = false
        unreadyHolder = ""
        declined = false
        replyTo = ""
        node.publish(if (mine) "reverted" else "")
        if (mine) node.onReverted?.invoke(msg.optString("why").take(40).ifEmpty { "reverted" })
    }

    /** The holder itself reports, with its list of links, that a newer term named someone else. */
    fun yielded(from: String, msg: JSONObject) {
        if (msg.optString("group") != group || from != holder) return
        val theirs = msg.optInt("epoch")
        val named = msg.optString("holder")
        if (theirs <= term || named == from || !validId(named) || (named != self && named !in node.members)) return
        log("holder_yielded", "from" to short(from), "holder" to short(named), "their_term" to theirs)
        install(named, theirs, msg.optBoolean("paused"), takeover = false)
        succeed()
    }

    /** A holder that never says it is listening ends Live for the group rather than sit deaf. */
    private fun expectListening() {
        giveUp?.cancel()
        giveUp = scope.launch {
            delay(node.timing.confirmMs + node.timing.graceMs)
            giveUp = null
            if (holder == self && owing && !paused) {
                log("never_listening")
                unready("timeout")
            }
        }
    }

    /** The holder's session is ready. A deliberately muted session is also ready. */
    fun listening() {
        if (!acting) return
        giveUp?.cancel()
        giveUp = null
        if (owing) log("listening")
        val applied = startingMuted
        val restore = restoreScreen
        restoreScreen = null
        if (owing && applied != null) node.remember(applied)
        startingMuted = null
        owing = false
        readyTerm = term
        for (peer in node.members) send(peer, "listening", "muted" to node.sessionMuted)
        node.publish()
        if (applied != null) node.announce()
        restore?.invoke()
    }

    /** This device holds control and cannot listen. Somebody else has to, or Live ends. */
    fun unready(why: String) {
        if (holder != self || paused) return
        restoreScreen = null
        owing = false
        startingMuted = null
        declined = true
        log("unready", "why" to why, "previous" to short(previous))
        refusal = Refusal(self, why)
        giveUp?.cancel()
        giveUp = null
        if (node.members.isEmpty()) return stop("unready")
        for (peer in node.members) send(peer, "unready", "why" to why)
        // The previous holder reverts, or the next in line takes over. If nobody does, Live is over.
        giveUp = scope.launch {
            delay(node.timing.graceMs)
            giveUp = null
            if (holder == self && !paused) stop("unready")
        }
        node.publish("unready")
    }

    private fun accept(from: String, msg: JSONObject) {
        val epoch = msg.optInt("epoch")
        val target = msg.optString("target")
        if (msg.optBoolean("takeover")) {
            if (target != from || epoch < 1) return
            val mine = holder == self && !paused
            val accepted = when {
                epoch < term -> false
                epoch == term -> holder != from && (
                    // Two successors in one term: the one that sorts first keeps it.
                    (mine && viaTakeover && successionOrder.compare(from, self) < 0) ||
                        (!mine && viaTakeover && successionOrder.compare(from, holder) < 0))
                mine && acting && !owing && successionOrder.compare(from, self) > 0 -> {
                    // This device is listening. Say so with a newer term rather than leave two listeners.
                    term = epoch + 1
                    readyTerm = term
                    viaTakeover = true
                    log("takeover_reasserted", "over" to short(from))
                    val envelope = stamp(frame("commit", "id" to uuid(), "target" to self, "takeover" to true))
                    for (peer in node.members) node.send(peer, envelope)
                    node.publish()
                    node.announce()
                    return
                }
                mine -> true
                // The holder is still linked here and well. It settles this itself and then tells us.
                else -> paused || gone || holder == from
            }
            if (!accepted) {
                return log("takeover_ignored", "from" to short(from), "their_term" to epoch, "holder" to short(holder))
            }
            log("takeover_accepted", "from" to short(from), "was" to short(holder))
            install(from, epoch, pause = false, takeover = true)
            return
        }
        val m = move ?: return
        if (holder != from || m.id != msg.optString("id") || m.target != target || epoch != term + 1) return
        clear()
        dropFallback()
        succession?.cancel()
        succession = null
        term++
        if (holder != m.target) previous = holder
        holder = m.target
        startingMuted = m.muted.takeIf { holder == self }
        paused = false
        viaTakeover = false
        unreadyHolder = ""
        declined = false
        receiptFrom = ""
        replyTo = if (holder == self && m.app.isNotEmpty()) from else ""
        refusal = null
        log("accept", "from" to short(from), "to" to short(holder), "became_host" to (holder == self))
        if (holder == self) {
            owing = true
            expectListening()
        }
        node.publish("")
        if (holder == self) node.onHost?.invoke(m.app, m.context)
    }

    fun result(ok: Boolean) {
        if (role == "host" && replyTo.isNotEmpty()) send(replyTo, "result", "ok" to ok)
        replyTo = ""
    }

    fun receive(from: String, msg: JSONObject) {
        if (msg.optString("group") != group) return
        val type = msg.getString("type")
        if (type == "stop") {
            // Forward a stop once even if it crossed a commit on a different link.
            val theirs = msg.optInt("epoch")
            // A holder that was replaced may not have heard so. Its stop is about a term that is over.
            if (from == previous && from != holder && theirs < term) return log("stop_ignored", "from" to short(from), "their_term" to theirs)
            if (theirs in (term - 1)..(term + 1) && (!paused || busy)) stop(from = from)
            return
        }
        if (type == "commit") return accept(from, msg)
        if (type == "revert") return reverted(from, msg)
        if (msg.optInt("epoch") != term) return
        when (type) {
            "reclaim" -> if (self == holder) {
                val requestId = msg.optString("requestId")
                if (requestId.isNotEmpty() && !validUuid(requestId)) return
                val requested = msg.opt("muted") as? Boolean
                val keep = node.state.value.keepsMic(from)
                val accepted = when {
                    node.state.value.confirmationId.isNotEmpty() || node.body.asking -> false
                    // Never substitute a full microphone handoff for a screen-only request.
                    msg.opt("stay") == true && !keep -> false
                    keep && msg.opt("stay") != false -> node.body.switchTo(from, "", "", requestId) == true
                    node.sessionMuted && requested == null && node.state.value.mutedAt(from) != true -> false
                    else -> begin(from, "", "", requested, requestId)
                }
                if (!accepted) send(from, "busy", "requestId" to requestId)
            }
            "busy" -> if (holder == from && claim != null && (!msg.has("requestId") || requested(msg.optString("requestId")))) {
                clearClaim()
                log("reclaim_busy", "holder" to short(from))
                node.publish("busy")
            }
            "prepare", "watch" -> offer(from, msg, type == "prepare")
            "ready" -> acknowledge(from, msg)
            "abort" -> {
                val m = move
                if (m == null) {
                    if (holder == self && msg.optString("error") == "cancelled") {
                        node.body.cancelRequest(from, msg.optString("requestId"))
                    }
                    return
                }
                if (from == holder && m.id == msg.optString("id")) {
                    clear()
                    log("abort_received", "from" to short(from), "why" to msg.optString("error"))
                    node.publish(msg.optString("error"))
                } else if (holder == self && from == m.target && msg.optString("error") == "cancelled" &&
                    (m.id == msg.optString("id") || m.requestId.isNotEmpty() && m.requestId == msg.optString("requestId"))) {
                    cancel()
                }
            }
            "listening" -> if (from == holder && !paused) {
                readyTerm = term
                unreadyHolder = ""
                declined = false
                (msg.opt("muted") as? Boolean)?.let { node.heard(from, it) }
                succession?.cancel()
                succession = null
                val released = fallback?.target == from
                if (released) {
                    dropFallback()
                    log("listening_confirmed", "holder" to short(from))
                    node.onReleased?.invoke()
                }
                node.publish()
            }
            "unready" -> if (from == holder && !paused) {
                val why = msg.optString("why").filter { it.isLetterOrDigit() || it == '_' }.take(40)
                log("unready_received", "from" to short(from), "why" to why.ifEmpty { null }, "fallback" to (fallback?.target == from))
                if (fallback?.target == from) revert(why.ifEmpty { "unready" })
                else {
                    unreadyHolder = from
                    refusal = Refusal(from, why)
                    succeed(now = true)
                }
            }
            "result" -> if (role == "standby" && from == receiptFrom && msg.opt("ok") is Boolean) {
                receiptFrom = ""
                node.onResult?.invoke(msg.getBoolean("ok"))
            }
        }
    }
}
