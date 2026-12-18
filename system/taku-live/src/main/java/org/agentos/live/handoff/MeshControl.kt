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

/**
 * The token holder is the only device allowed to issue the next term. All other
 * members witness the transition. A witness never receives task or audio data.
 * A stop freezes the existing token. Losing the holder does not mint another one.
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
        var mic = false
    }

    private var move: Move? = null
    private var claim: Job? = null
    private var replyTo = ""
    private var receiptFrom = ""
    private var relay = false
    val busy get() = move != null
    val mic get() = relay && holder == MAC_ID && !paused && !uncertain
    val uncertain get() = holder != self && holder !in node.members
    val role get() = when {
        move?.releasing == true -> "transferring"
        uncertain || paused -> "paused"
        self == holder -> "host"
        else -> "standby"
    }

    fun stamp(msg: JSONObject): JSONObject = msg.put("group", group).put("epoch", term)
    fun describe(msg: JSONObject): JSONObject = stamp(msg).put("holder", holder).put("paused", paused)
    fun matches(msg: JSONObject) = msg.optString("group") == group && msg.optInt("epoch") == term &&
        msg.optString("holder") == holder

    private fun send(to: String, type: String, vararg args: Pair<String, Any>) =
        node.send(to, stamp(frame(type, *args)))

    private fun arm(m: Move) {
        claim?.cancel()
        claim = null
        move = m
        m.timer = scope.launch {
            delay(if (holder == self) 15_000 else 19_000)
            if (move === m) {
                if (holder == self && !m.releasing) reject("timeout") else stop("timeout")
            }
        }
    }

    private fun clear() {
        move?.timer?.cancel()
        move = null
        claim?.cancel()
        claim = null
    }

    fun dispose() {
        clear()
        relay = false
        receiptFrom = ""
        replyTo = ""
    }

    fun stop(error: String = "", notify: Boolean = true) {
        val changed = !paused || busy || claim != null
        dispose()
        paused = true
        if (notify && changed) for (peer in node.members) send(peer, "stop")
        node.publish(error)
        if (changed) node.onStop?.invoke()
    }

    fun lost(id: String) {
        if (id == MAC_ID) relay = false
        if (id == replyTo) replyTo = ""
        if (id == receiptFrom) receiptFrom = ""
        if (busy || holder == id || node.members.isEmpty()) stop("disconnected")
        else node.publish("")
    }

    fun reclaim() {
        if (busy || claim != null || !node.ready || node.revoking) return
        if (self == holder) {
            if (paused) begin(self, "", "")
        } else if (send(holder, "reclaim")) {
            claim = scope.launch {
                delay(16_000)
                claim = null
                node.publish("timeout")
            }
        }
    }

    private fun valid(app: String, context: String) = app.length <= 80 && context.length <= 1500 &&
        app.none { it.code < 32 }

    fun transfer(app: String, context: String, targetId: String?): Boolean {
        val to = targetId ?: node.members.singleOrNull() ?: return false
        return !paused && self == holder && to != self && begin(to, app, context)
    }

    private fun begin(to: String, app: String, context: String): Boolean {
        if (!node.ready || busy || node.revoking || !valid(app, context) ||
            (to != self && to !in node.members) || term >= Int.MAX_VALUE - 1) return false
        if (to == self && node.onPrepare?.invoke(app, context) != true) {
            node.publish("denied")
            return false
        }
        val m = Move(uuid(), to, app, context, node.members.toMutableSet())
        arm(m)
        node.publish("")
        for (peer in node.members) {
            val envelope = frame(if (to == peer) "prepare" else "watch", "id" to m.id, "target" to to)
            if (to == peer) envelope.put("app", app).put("context", context)
            if (!node.send(peer, stamp(envelope))) {
                reject("disconnected")
                return false
            }
        }
        return true
    }

    private fun reject(reason: String) {
        val m = move ?: return
        for (peer in node.members) send(peer, "abort", "id" to m.id, "error" to reason)
        clear()
        node.publish(reason)
        node.onRejected?.invoke(reason)
    }

    private fun offer(from: String, msg: JSONObject, target: Boolean) {
        val id = msg.getString("id")
        val to = msg.getString("target")
        if (holder != from || !validUuid(id) || (to == self) != target) return
        val app = if (target) msg.getString("app") else ""
        val context = if (target) msg.getString("context") else ""
        val ok = !busy && node.ready && !node.revoking && (target || to in node.members) &&
            valid(app, context) && (!target || node.onPrepare?.invoke(app, context) == true)
        if (ok) arm(Move(id, to, app, context))
        else if (target) {
            claim?.cancel()
            claim = null
            node.publish("denied")
        }
        send(from, "ready", "id" to id, "ok" to ok)
    }

    private fun acknowledge(from: String, msg: JSONObject) {
        val m = move ?: return
        if (self != holder || m.releasing || msg.optString("id") != m.id || !m.waiting.remove(from)) return
        if (!msg.optBoolean("ok")) return reject("denied")
        if (from == MAC_ID && from == m.target) m.mic = msg.optBoolean("mic") && node.wantsMic
        if (m.waiting.isNotEmpty()) return
        if (!node.ready) return reject("busy")
        m.releasing = true
        node.publish("")
        if (paused) commit(m) else node.revoke { safe ->
            if (move === m) {
                if (!safe || !node.ready) stop("unavailable") else commit(m)
            }
        }
    }

    private fun commit(m: Move) {
        val was = holder
        clear()
        term++
        holder = m.target
        paused = false
        relay = m.mic
        receiptFrom = if (m.app.isNotEmpty()) holder else ""
        replyTo = ""
        val envelope = stamp(frame("commit", "id" to m.id, "target" to holder))
        // Publish to witnesses first. Never regain authority after a possibly delivered grant.
        val ordered = node.members.sortedBy { it == holder }
        for (peer in ordered) {
            if (!node.send(peer, envelope)) {
                stop("uncertain")
                return
            }
        }
        node.publish("")
        if (holder == self && was == self) node.onHost?.invoke(m.app, m.context)
    }

    private fun accept(from: String, msg: JSONObject) {
        val m = move ?: return
        if (holder != from || m.id != msg.optString("id") || m.target != msg.optString("target") ||
            msg.optInt("epoch") != term + 1) return
        clear()
        term++
        holder = m.target
        paused = false
        relay = false
        receiptFrom = ""
        replyTo = if (holder == self && m.app.isNotEmpty()) from else ""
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
            if (msg.optInt("epoch") in (term - 1)..(term + 1) && (!paused || busy)) stop()
            return
        }
        if (type == "commit") return accept(from, msg)
        if (msg.optInt("epoch") != term) return
        when (type) {
            "reclaim" -> if (self == holder && !begin(from, "", "")) send(from, "busy")
            "busy" -> if (holder == from && claim != null) {
                claim?.cancel()
                claim = null
                node.publish("busy")
            }
            "prepare", "watch" -> offer(from, msg, type == "prepare")
            "ready" -> acknowledge(from, msg)
            "abort" -> if (from == holder && move?.id == msg.optString("id")) {
                clear()
                node.publish(msg.optString("error"))
            }
            "say" -> if (from == MAC_ID && mic) node.onSpeech?.invoke(msg.getString("text").take(1500))
            "result" -> if (role == "standby" && from == receiptFrom && msg.opt("ok") is Boolean) {
                receiptFrom = ""
                node.onResult?.invoke(msg.getBoolean("ok"))
            }
        }
    }
}
