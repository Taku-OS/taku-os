package org.agentos.assistant

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Interactive answers and authorization URLs never enter task files. */
internal object NativeClient {
    private const val SOCKET_NAME = "taku-agent-native"
    class Failure(
        val code: String,
        message: String,
        val candidates: org.json.JSONArray? = null,
        /** Why the call failed, when the service says (e.g. Shortcut `AI_UNAVAILABLE` reasons). */
        val reason: String? = null,
        val saved: org.json.JSONArray? = null,
        val incomplete: org.json.JSONArray? = null,
    ) : IOException(message)

    @JvmField val io: ExecutorService = Executors.newCachedThreadPool()
    @JvmField val main = Handler(Looper.getMainLooper())

    interface Callback {
        fun ready(value: JSONObject)
        fun failed(message: String)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun exchange(request: JSONObject): JSONObject = exchange(request, 45_000)

    /** [timeoutMs] bounds each silence while the runtime answers. */
    @JvmStatic
    @Throws(Exception::class)
    fun exchange(request: JSONObject, timeoutMs: Int): JSONObject = exchange(request, timeoutMs, null)

    /** [timeoutMs] bounds the entire exchange: connecting, sending and the answer through EOF. */
    @JvmStatic
    @Throws(Exception::class)
    fun exchangeWhole(request: JSONObject, timeoutMs: Int): JSONObject = exchangeWhole(request, Deadline(timeoutMs))

    /**
     * The entire exchange before [deadline]. A [LocalSocket] cannot limit how long connecting takes, so the
     * exchange runs on [io] and the caller stops waiting at the deadline; an exchange that connects only
     * after it sends nothing.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun exchangeWhole(request: JSONObject, deadline: Deadline): JSONObject {
        val left = deadline.requireTime()
        val running = io.submit(Callable { exchange(request, left, deadline) })
        try {
            return running.get(left.toLong(), TimeUnit.MILLISECONDS).also { deadline.requireTime() }
        } catch (_: TimeoutException) {
            throw Deadline.timedOut()
        } catch (failure: ExecutionException) {
            deadline.requireTime()
            throw failure.cause ?: failure
        }
    }

    /** [timeoutMs] bounds each silence while the runtime answers; with a [deadline], that bounds every step instead. */
    private fun exchange(request: JSONObject, timeoutMs: Int, deadline: Deadline?): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(SOCKET_NAME))
        val peerUid = socket.peerCredentials.uid
        if (peerUid != 0 && peerUid != Process.SYSTEM_UID) throw IOException("Invalid native service identity")
        socket.soTimeout = deadline?.requireTime() ?: timeoutMs // Android applies it to sending too.
        socket.send(request)

        val bytes = NativeAnswer.read(socket.inputStream, deadline?.requireTime() ?: timeoutMs, deadline != null, { wait -> readable(socket, wait) }, System::nanoTime)
        val answer = JSONObject(String(bytes, Charsets.UTF_8))
        if (!answer.optBoolean("ok")) {
            if (answer.optString("code") == "STEER_NOT_SUBMITTED") throw AgentGatewaySubmissions.SteerNotSubmitted()
            val message = answer.optString("message", "Native service returned no result")
            val code = answer.optString("code")
            if (code.isNotEmpty()) {
                throw Failure(
                    code,
                    message,
                    answer.optJSONArray("candidates"),
                    answer.optString("reason").ifEmpty { null },
                    answer.optJSONArray("saved"),
                    answer.optJSONArray("incomplete"),
                )
            }
            throw IOException(message)
        }
        answer.getJSONObject("result")
    }

    /** The caller takes ownership of the socket only after the subscription is sent. */
    @JvmStatic
    @Throws(Exception::class)
    fun openSessionStream(request: JSONObject): LocalSocket {
        val socket = LocalSocket()
        try {
            socket.connect(LocalSocketAddress(SOCKET_NAME))
            val peerUid = socket.peerCredentials.uid
            if (peerUid != 0 && peerUid != Process.SYSTEM_UID) throw IOException("INVALID_RUNTIME_IDENTITY")
            socket.soTimeout = 15_000
            socket.send(JSONObject(request.toString()).put("op", "subscribeSession"))
            return socket
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }

    @JvmStatic
    @Throws(Exception::class)
    fun state(id: String?): JSONObject = exchange(JSONObject().put("op", "state").put("threadId", id))

    /** [state] that gives up with [java.net.SocketTimeoutException] unless the whole exchange ended within [timeoutMs]. */
    @JvmStatic
    @Throws(Exception::class)
    fun state(id: String?, timeoutMs: Int): JSONObject = exchangeWhole(JSONObject().put("op", "state").put("threadId", id), timeoutMs)

    @JvmStatic
    @Throws(Exception::class)
    fun rpcSync(method: String?, params: JSONObject?): JSONObject = exchange(rpcRequest(method, params))

    /**
     * An rpc whose text the user wrote (a message steered into a running turn from the composer or the Agent UI): the
     * Broker records it as the user's words in Taku Memory, which it does for no other caller. [attachments] are the
     * composer attachments the input was built from; the Broker records them as the files this conversation's user sent.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(Exception::class)
    fun rpcSyncUserWords(method: String?, params: JSONObject?, attachments: JSONArray? = null,
                         songMessage: String? = null, songFiles: JSONArray? = null): JSONObject {
        val request = rpcRequest(method, params).put("userWords", true)
        if (attachments != null && attachments.length() > 0) request.put("attachments", attachments)
        return exchange(request.put("songMessage", songMessage).put("songFiles", songFiles))
    }

    @JvmStatic
    fun async(request: JSONObject, callback: Callback) {
        io.execute {
            try {
                val result = exchange(request)
                main.post { callback.ready(result) }
            } catch (error: Exception) {
                val message = error.message ?: "Native service temporarily unavailable"
                main.post { callback.failed(message) }
            }
        }
    }

    @JvmStatic
    fun rpc(method: String?, params: JSONObject?, callback: Callback) {
        try {
            async(rpcRequest(method, params), callback)
        } catch (_: Exception) {
            callback.failed("Invalid native request")
        }
    }

    @JvmStatic
    fun respond(key: String?, response: JSONObject?, callback: Callback) {
        respond(key, response, null, callback)
    }

    @JvmStatic
    fun respond(key: String?, response: JSONObject?, uiVoucher: String?, callback: Callback) {
        try {
            val payload = JSONObject().put("op", "respond").put("key", key).put("response", response)
            if (!uiVoucher.isNullOrEmpty()) payload.put("uiVoucher", uiVoucher)
            async(payload, callback)
        } catch (_: Exception) {
            callback.failed("Could not send answer")
        }
    }

    private fun rpcRequest(method: String?, params: JSONObject?): JSONObject {
        val request = JSONObject().put("op", "rpc").put("method", method)
        if (params != null) request.put("params", params)
        return request
    }

    /**
     * Whether the runtime's next bytes (or EOF) arrive within [timeoutMs]. Polled rather than left to
     * a socket read timeout, which would only surface as a generic I/O error.
     */
    private fun readable(socket: LocalSocket, timeoutMs: Int): Boolean {
        val poll = StructPollfd()
        poll.fd = socket.fileDescriptor
        poll.events = OsConstants.POLLIN.toShort()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            try {
                if (Os.poll(arrayOf(poll), remaining.toInt()) > 0) return true
            } catch (interrupted: ErrnoException) {
                if (interrupted.errno != OsConstants.EINTR) throw IOException("Native service unavailable", interrupted)
            }
        }
    }

    private fun LocalSocket.send(request: JSONObject) {
        outputStream.write(request.toString().toByteArray(Charsets.UTF_8))
        shutdownOutput()
    }
}
