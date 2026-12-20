// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.Closeable
import java.io.EOFException
import java.util.concurrent.atomic.AtomicBoolean

/** Authenticated configuration stream. Diagnostics contain only local stage codes and counts. */
class EngineConfig(private val update: (JSONObject) -> Unit, private val unavailable: (String) -> Unit) : Closeable {
    companion object {
        fun control(request: JSONObject): JSONObject = Control(request).use { it.execute() }
        private fun counter(channel: String) = ConfigDiagnostics { code, count ->
            Log.w("EngineConfig", "channel=$channel reason=$code failures=$count")
        }
        private val controls = counter("control")
        private val subscriptions = counter("subscribe")
    }

    private class Exchange {
        var stage = "CONNECT"
        private var streaming = false
        private var deadline = Long.MAX_VALUE

        fun send(socket: LocalSocket, message: String, timeout: Int) {
            socket.connect(LocalSocketAddress("taku-audio-config"))
            stage = "PEER"
            val peerUid = socket.peerCredentials.uid
            if (peerUid != 0 && peerUid != Process.SYSTEM_UID) throw SecurityException()
            stage = "TIMEOUT_SETUP"
            socket.soTimeout = timeout
            stage = "WRITE"
            socket.outputStream.write((message+"\n").toByteArray())
            stage = "FIRST_FRAME"
            deadline = SystemClock.elapsedRealtime() + timeout
        }

        fun next(socket: LocalSocket) {
            // Broker repeats the most recent snapshot after ten idle seconds.
            if (!streaming) {
                stage = "TIMEOUT_SETUP"
                socket.soTimeout = 30_000
                streaming = true
            }
            stage = "STREAM"
            deadline = SystemClock.elapsedRealtime() + 30_000
        }

        fun reason(error: Exception): String {
            val kind = when {
                error is EOFException -> "EOF"
                error is SecurityException -> "DENIED"
                error is java.net.SocketTimeoutException -> "TIMEOUT"
                stage in listOf("FIRST_FRAME","STREAM") && SystemClock.elapsedRealtime() >= deadline -> "TIMEOUT"
                error is java.io.IOException -> "IO"
                else -> "INVALID"
            }
            return "${stage}_$kind"
        }
    }

    class Control(private val request: JSONObject) : Closeable {
        private val socket = LocalSocket()
        fun execute(): JSONObject {
            val exchange = Exchange()
            try {
                exchange.send(socket, request.toString(), if (request.optString("op")=="translate") 30000 else 5000)
                val line = socket.inputStream.bufferedReader().readLine() ?: throw EOFException()
                exchange.stage = "PARSE"
                val answer = JSONObject(line)
                // Preserve broker domain errors for the caller. Never log the broker's message.
                if (!answer.optBoolean("ok")) throw AudioFailure(answer.optString("code","CONFIG_UNAVAILABLE"),
                    answer.optString("message","Audio configuration or text translation did not complete"))
                return answer.getJSONObject("result")
            } catch (error: Exception) {
                if (error !is AudioFailure || error.code == "CONFIG_UNAVAILABLE") {
                    val reason = if (error is AudioFailure) "BROKER_UNAVAILABLE" else exchange.reason(error)
                    controls.failure(reason, SystemClock.elapsedRealtime())
                }
                throw error
            }
        }
        override fun close() { runCatching { socket.close() } }
    }

    private val closed = AtomicBoolean()
    @Volatile private var socket: LocalSocket? = null
    fun start() {
        Thread({
            while (!closed.get()) {
                val exchange = Exchange()
                try {
                    LocalSocket().use { local ->
                        socket = local
                        if (closed.get()) return@use
                        exchange.send(local, """{"op":"subscribe"}""", 5000)
                        val input = local.inputStream.bufferedReader()
                        while (!closed.get()) {
                            val line = input.readLine() ?: throw EOFException()
                            exchange.stage = "PARSE"
                            require(line.length <= 65536)
                            val value = JSONObject(line)
                            exchange.stage = "SCHEMA"
                            require(value.opt("enabled") is Boolean && value.opt("audioEnabled") is Boolean)
                            exchange.stage = "UPDATE"
                            if (!closed.get()) update(value)
                            exchange.next(local)
                        }
                    }
                } catch (error: Exception) {
                    if (closed.get()) break
                    val reason = exchange.reason(error)
                    subscriptions.failure(reason, SystemClock.elapsedRealtime())
                    unavailable(reason)
                } finally {
                    socket = null
                }
                if (!closed.get()) try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
            }
        },"audio-config").apply { isDaemon = true; start() }
    }
    override fun close() { closed.set(true); runCatching { socket?.close() } }
}
