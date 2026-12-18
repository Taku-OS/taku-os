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
    ) {
        var releasing = false
        var timer: Job? = null
    }

    /** What the previous holder keeps until the new one is heard. */
    private class Fallback(val id: String, val epoch: Int, val target: String) {
        var timer: Job? = null
    }

    private var move: Move? = null
    private var claim: Job? = null
    private var fallback: Fallback? = null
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
    /** Why the last transfer was refused, in the words of the device that refused. Empty once one succeeds. */
    var refusal = ""
        private set
    val busy get() = move != null
    /** The holder is not linked to this device. Somebody will take over unless Live is off. */
    val orphaned get() = holder != self && holder !in node.members
    /** Nobody is listening although Live is on: the holder is unreachable, or said it cannot. */
    private val gone get() = !paused && holder != self && (orphaned || unreadyHolder == holder)
    val awaitingListener get() = fallback != null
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
        paused = pause
        owing = false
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
        claim?.cancel()
        claim = null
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
        claim?.cancel()
        claim = null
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
        val line = line()
        val place = line.indexOf(self).coerceAtLeast(0)
        log("holder_lost", "holder" to short(lost), "successor" to short(line.firstOrNull()), "place" to place,
            "why" to if (orphaned) "link_lost" else "unready")
        node.publish("")
        succession = scope.launch {
            delay((if (now) 0 else node.timing.successionMs) + place * node.timing.staggerMs)
            if (holder != lost || !gone || busy) return@launch
            // A device that could not listen either leaves the turn to the next in line.
            val why = node.onPrepare?.invoke("", "")
            if (why == null) {
                succession = null
                return@launch takeOver(if (orphaned) "holder_lost" else "holder_unready")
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

    private fun takeOver(why: String) {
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
        refusal = ""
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
    fun reclaim() {
        val blocked = when {
            busy -> "transfer_in_progress"
            claim != null -> "already_asked"
            fallback != null -> "transfer_in_progress"
            node.revoking -> "releasing"
            else -> null
        }
        if (blocked != null) return log("reclaim_ignored", "why" to blocked)
        when {
            self == holder && !paused -> log("reclaim_ignored", "why" to "already_holder")
            // Live is off, or nobody is listening: there is no one to ask, and no one to take it from.
            paused || gone -> {
                val why = node.onPrepare?.invoke("", "")
                if (why != null) {
                    refusal = why
                    log("reclaim_ignored", "why" to why)
                    node.publish("denied")
                } else takeOver("claim")
            }
            send(holder, "reclaim") -> {
                log("reclaim", "from" to short(holder))
                claim = scope.launch {
                    delay(16_000)
                    claim = null
                    log("reclaim_timeout", "holder" to short(holder))
                    node.publish("timeout")
                }
            }
            else -> log("reclaim_ignored", "why" to "holder_unreachable")
        }
    }

    /** The holder answered a request for control in another way, by making this device the body. */
    fun claimAnswered() {
        if (claim == null) return
        claim?.cancel()
        claim = null
        log("reclaim_answered", "how" to "body")
    }

    private fun valid(app: String, context: String) = app.length <= 80 && context.length <= 1500 &&
        app.none { it.code < 32 }

    fun transfer(app: String, context: String, targetId: String?): Boolean {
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
        return begin(checkNotNull(to), app, context)
    }

    private fun begin(to: String, app: String, context: String): Boolean {
        val blocked = when {
            busy -> "transfer_in_progress"
            fallback != null -> "transfer_in_progress"
            owing -> "taking_over"
            node.revoking -> "releasing"
            !valid(app, context) -> "invalid_request"
            to != self && to !in node.members -> "target_not_linked"
            term >= Int.MAX_VALUE - 1 -> "term_exhausted"
            else -> null
        }
        if (blocked != null) {
            log("transfer_refused_locally", "why" to blocked, "target" to short(to))
            return false
        }
        if (to == self) {
            val why = node.onPrepare?.let { it(app, context) } ?: "no_session".takeIf { node.onPrepare == null }
            if (why != null) {
                log("transfer_refused_locally", "why" to why, "target" to "self")
                refusal = why
                node.publish("denied")
                return false
            }
        }
        val m = Move(uuid(), to, app, context, node.members.toMutableSet())
        arm(m)
        refusal = ""
        log("transfer_begin", "target" to short(to), "app" to app.ifEmpty { null }, "context_chars" to context.length,
            "witnesses" to node.members.size - if (to == self) 0 else 1)
        node.publish("")
        for (peer in node.members) {
            val envelope = frame(if (to == peer) "prepare" else "watch", "id" to m.id, "target" to to)
            if (to == peer) envelope.put("app", app).put("context", context)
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
        refusal = why
        log("transfer_rejected", "target" to short(m.target), "why" to reason, "detail" to why.ifEmpty { null }, "by" to short(by))
        node.publish(reason)
        node.onRejected?.invoke(if (reason == "denied" && why.isNotEmpty()) "denied:$why" else reason)
    }

    private fun offer(from: String, msg: JSONObject, target: Boolean) {
        val id = msg.getString("id")
        val to = msg.getString("target")
        if (holder != from || !validUuid(id) || (to == self) != target) return
        val app = if (target) msg.getString("app") else ""
        val context = if (target) msg.getString("context") else ""
        val why = when {
            busy -> "transfer_in_progress"
            node.revoking -> "releasing"
            !valid(app, context) -> "invalid_request"
            !target -> null
            node.onPrepare == null -> "no_session"
            else -> node.onPrepare?.invoke(app, context)
        }
        val ok = why == null
        log(if (target) "prepare_received" else "watch_received", "from" to short(from), "target" to short(to),
            "app" to app.ifEmpty { null }, "context_chars" to context.length.takeIf { target }, "ok" to ok, "why" to why)
        if (ok) arm(Move(id, to, app, context))
        else if (target) {
            claim?.cancel()
            claim = null
            refusal = why.orEmpty()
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
            if (from == m.target) return reject("denied", detail.ifEmpty { "target_declined" }, from)
        }
        proceed(m)
    }

    /** Everyone still linked has answered: let go here, then commit. */
    private fun proceed(m: Move) {
        if (move !== m || m.releasing || m.waiting.isNotEmpty()) return
        m.releasing = true
        node.publish("")
        if (paused) commit(m) else node.revoke { safe ->
            if (move === m) {
                when {
                    !safe -> stop("unavailable")
                    m.target != self && m.target !in node.members -> {
                        // The target left while this device was letting go. It still holds, so it listens again.
                        reject("disconnected")
                        owing = true
                        expectListening()
                        node.onHost?.invoke("", "")
                    }
                    else -> commit(m)
                }
            }
        }
    }

    private fun commit(m: Move) {
        val was = holder
        clear()
        term++
        holder = m.target
        paused = false
        if (was != holder) previous = was
        viaTakeover = false
        unreadyHolder = ""
        declined = false
        receiptFrom = if (m.app.isNotEmpty()) holder else ""
        replyTo = ""
        refusal = ""
        log("commit", "from" to short(was), "to" to short(holder))
        dropFallback()
        if (holder != self) {
            val f = Fallback(m.id, term, holder)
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
        paused = false
        viaTakeover = false
        unreadyHolder = ""
        declined = false
        receiptFrom = ""
        refusal = why
        // Like a commit, a revert carries the term it begins.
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

    /** This device holds control and its session is hearing the user. */
    fun listening() {
        if (holder != self || paused) return
        giveUp?.cancel()
        giveUp = null
        if (owing) log("listening")
        owing = false
        for (peer in node.members) send(peer, "listening")
        node.publish()
    }

    /** This device holds control and cannot listen. Somebody else has to, or Live ends. */
    fun unready(why: String) {
        if (holder != self || paused) return
        owing = false
        declined = true
        log("unready", "why" to why, "previous" to short(previous))
        refusal = why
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
                mine && !owing && successionOrder.compare(from, self) > 0 -> {
                    // This device is listening. Say so with a newer term rather than leave two listeners.
                    term = epoch + 1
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
        paused = false
        viaTakeover = false
        unreadyHolder = ""
        declined = false
        receiptFrom = ""
        replyTo = if (holder == self && m.app.isNotEmpty()) from else ""
        refusal = ""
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
                // A phone that wants to be the one in use becomes the body. Control only moves when that is not possible.
                when (node.body.switchTo(from, "", "")) {
                    true -> Unit
                    false -> send(from, "busy")
                    null -> if (!begin(from, "", "")) send(from, "busy")
                }
            }
            "busy" -> if (holder == from && claim != null) {
                claim?.cancel()
                claim = null
                log("reclaim_busy", "holder" to short(from))
                node.publish("busy")
            }
            "prepare", "watch" -> offer(from, msg, type == "prepare")
            "ready" -> acknowledge(from, msg)
            "abort" -> if (from == holder && move?.id == msg.optString("id")) {
                clear()
                log("abort_received", "from" to short(from), "why" to msg.optString("error"))
                node.publish(msg.optString("error"))
            }
            "listening" -> if (from == holder && !paused) {
                unreadyHolder = ""
        declined = false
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
                    refusal = why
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
