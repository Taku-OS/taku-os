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
import org.json.JSONObject

internal data class HandoffState(
    val enabled: Boolean = false,
    val connected: Boolean = false,
    val role: String = "off",
    val peer: String = "",
    val error: String = "",
    val mic: Boolean = false,
)

/** Main thread owns the connection and transfer lifecycle. Audio has a separate,
 * immutable socket+epoch snapshot so a late chunk cannot cross a handoff. */
internal object Handoff {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val view = MutableStateFlow(HandoffState())
    val state = view.asStateFlow()
    val canAct: Boolean get() = view.value.let { !it.enabled || it.role == "host" }

    var onPrepare: ((String, String) -> Boolean)? = null
    var onHost: ((String, String) -> Unit)? = null
    var onRevoke: (suspend () -> Unit)? = null
    var onSpeech: ((String) -> Unit)? = null
    var onStop: (() -> Unit)? = null
    var onPaired: (() -> Unit)? = null
    var onRejected: ((String) -> Unit)? = null
    var onResult: ((Boolean) -> Unit)? = null

    private class Offer(val id: String, val app: String, val context: String)
    private class Relay(val ws: WebSocket, val generation: Int)
    @Volatile private var relay: Relay? = null
    private var socket: WebSocket? = null
    private var epoch = 0
    private var pending: Offer? = null
    private var wantsMic = false
    private var requested = false
    private var discovery: Discovery? = null
    private var retry: Job? = null
    private var current: Wire? = null
    private var released: String? = null
    private var awaiting = false
    private var revoking: Job? = null

    fun enable(context: Context, code: String, mic: Boolean) =
        join(context.applicationContext, code, mic, Build.MODEL)

    internal fun join(app: Context?, code: String, mic: Boolean, name: String) {
        if (view.value.enabled) disable()
        val wire = Wire.parse(code) ?: run { view.value = HandoffState(error = "invalid"); return }
        view.value = HandoffState(enabled = true, role = "waiting", mic = mic)
        wantsMic = mic
        current = wire
        connect(app, wire, wire.address, wire.port, name)
    }

    private fun connect(app: Context?, wire: Wire, ip: String, port: Int, name: String) {
        if (current !== wire || socket != null) return
        discovery?.stop()
        discovery = null
        retry?.cancel()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = dispatch(webSocket) {
                send("hello", "name" to name.take(48), "mic" to wantsMic)
            }
            override fun onMessage(webSocket: WebSocket, text: String) = dispatch(webSocket) {
                require(text.length < 20000)
                receive(JSONObject(text))
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = dispatch(webSocket) { webSocket.cancel() }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = dispatch(webSocket) {
                webSocket.close(1000, null)
                lost(app, wire, name)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dispatch(webSocket) { lost(app, wire, name) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dispatch(webSocket) { lost(app, wire, name) }
        }
        socket = runCatching { wire.connect(listener, ip, port) }.getOrElse { lost(app, wire, name); return }
        retry = scope.launch {
            delay(10000)
            if (current === wire && !view.value.connected) socket?.cancel()
        }
    }

    private fun dispatch(ws: WebSocket, block: () -> Unit) {
        scope.launch {
            if (ws === socket) runCatching(block).onFailure { ws.cancel() }
        }
    }

    private fun lost(app: Context?, wire: Wire, name: String) {
        val active = view.value.connected
        socket = null
        clear()
        view.value = HandoffState(true, false, "waiting", error = "disconnected", mic = view.value.mic)
        if (active) onStop?.invoke()
        if (current !== wire || app == null) return
        val search = Discovery(app, wire.service) { ip, port -> scope.launch { connect(app, wire, ip, port, name) } }
        discovery = search
        search.start()
        retry?.cancel()
        retry = scope.launch { delay(6000); connect(app, wire, wire.address, wire.port, name) }
    }

    private fun clear() {
        relay = null
        pending = null
        requested = false
        released = null
        awaiting = false
    }

    fun disable() {
        if (view.value.enabled) stop()
        current = null
        retry?.cancel()
        discovery?.stop()
        discovery = null
        socket?.close(1000, null)
        socket = null
        view.value = HandoffState()
    }

    fun stop() {
        if (!view.value.enabled) return
        send("stop")
        pause("")
    }

    private fun pause(error: String) {
        clear()
        view.value = view.value.copy(role = if (view.value.connected) "paused" else "waiting", error = error)
        onStop?.invoke()
    }

    fun reclaim() {
        if (view.value.role in listOf("standby", "paused") && pending == null) send("reclaim")
    }

    fun transfer(app: String = "", context: String = ""): Boolean {
        if (view.value.role != "host" || requested || app.length > 80 || context.length > 1500 ||
            app.any { it.code < 32 }) return false
        requested = send("request", "app" to app, "context" to context)
        awaiting = requested && app.isNotEmpty()
        return requested
    }

    private fun send(type: String, vararg fields: Pair<String, Any>): Boolean {
        val json = JSONObject().put("type", type).put("epoch", epoch)
        for ((key, value) in fields) json.put(key, value)
        return socket?.send(json.toString()) == true
    }

    fun result(ok: Boolean) { if (view.value.role == "host") send("result", "ok" to ok) }
    fun say(text: String) { if (view.value.role == "host" && text.length in 1..1500) send("say", "text" to text) }
    fun sendAudio(pcm: ByteArray) {
        val target = relay ?: return
        if (pcm.size !in 2..19200 || pcm.size % 2 != 0 || target.ws.queueSize() > 19200) return
        val frame = ByteBuffer.allocate(4 + pcm.size).putInt(target.generation).put(pcm).array()
        if (target === relay) target.ws.send(frame.toByteString())
    }

    private fun receive(msg: JSONObject) {
        val type = msg.getString("type")
        val next = msg.getInt("epoch")
        val v = view.value
        if (!v.connected) {
            require(type == "welcome" && next > 0)
            val role = msg.getString("role")
            require(role == "host" || role == "paused")
            epoch = next
            view.value = v.copy(role = role, connected = true, peer = msg.getString("name").filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.take(48), error = "")
            onPaired?.invoke()
            return
        }
        if (type == "pause" && next > epoch) {
            epoch = next
            if (v.role != "paused") pause(msg.optString("error"))
            return
        }
        if (type == "commit" && next == epoch + 1) {
            val id = msg.getString("id")
            val role = msg.getString("role")
            val offer = pending
            if (role == "host" && offer != null && offer.id == id) {
                epoch = next
                clear()
                view.value = v.copy(role = role, error = "", mic = wantsMic)
                onHost?.invoke(offer.app, offer.context)
            } else if (role == "standby" && v.role == "transferring" && released == id) {
                epoch = next
                released = null
                requested = false
                val sendMic = wantsMic && msg.optBoolean("mic", false)
                if (sendMic) relay = socket?.let { Relay(it, epoch) }
                view.value = v.copy(role = role, error = "", mic = sendMic)
            } else stop()
            return
        }
        if (next != epoch) return
        when (type) {
            "prepare" -> {
                val offer = Offer(msg.getString("id"), msg.getString("app"), msg.getString("context"))
                val ok = v.role in listOf("standby", "paused") && pending == null && revoking?.isActive != true &&
                    offer.app.length <= 80 && offer.context.length <= 1500 && onPrepare?.invoke(offer.app, offer.context) == true
                if (ok) pending = offer
                send("ready", "id" to offer.id, "ok" to ok)
            }
            "release" -> {
                if (v.role != "host" && v.role != "paused") return stop()
                val id = msg.getString("id")
                val ws = socket
                view.value = v.copy(role = "transferring")
                revoking = scope.launch {
                    val safe = runCatching { checkNotNull(onRevoke).invoke() }.isSuccess
                    if (socket === ws && epoch == next && view.value.role == "transferring") {
                        if (!safe) stop() else {
                            released = id
                            send("released", "id" to id)
                        }
                    }
                }
            }
            "rejected" -> {
                pending = null
                val notify = requested
                requested = false
                awaiting = false
                view.value = v.copy(error = msg.optString("error"))
                if (notify) onRejected?.invoke(view.value.error)
            }
            "say" -> if (v.role == "standby" && v.mic) onSpeech?.invoke(msg.getString("text").take(1500))
            "result" -> if (v.role == "standby" && awaiting) {
                awaiting = false
                onResult?.invoke(msg.getBoolean("ok"))
            }
        }
    }
}
