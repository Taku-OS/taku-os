package org.agentos.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
import org.agentos.audio.AudioClient
import org.json.JSONObject

/** Receives only the Audio Engine's bound session events for the verified call. */
internal class DiningPhoneAudio(
    context: Context,
    private val attempt: String,
    private val instructions: String,
    private val listener: Listener,
) : AudioClient.Listener, AutoCloseable {
    interface Listener {
        fun transcript(text: String)
        fun report(value: JSONObject)
        fun failed(code: String)
    }

    private val client = AudioClient(context, this)
    private val remote = linkedMapOf<String, String>()
    private var openRequest = ""
    private var session = ""
    private var sequence = -1L
    private var closed = false

    fun start() {
        try {
            client.connect()
        } catch (_: Exception) {
            failed("")
        }
    }

    override fun connected() {
        if (closed || openRequest.isNotEmpty()) return
        try {
            openRequest = client.open(
                JSONObject().put("purpose", PURPOSE).put("language", "en-US")
                    .put("instructions", instructions).put("requestKey", attempt)
            )
        } catch (_: Exception) {
            failed("")
        }
    }

    override fun event(event: String) {
        if (closed) return
        try {
            val envelope = JSONObject(event)
            if (envelope.optString("type") == "response") {
                if (envelope.optString("id") != openRequest) return
                if (envelope.optBoolean("ok")) {
                    session = envelope.getJSONObject("result").getString("sessionId")
                } else fail(code(envelope.optJSONObject("error")?.optString("code"), "DINING_PHONE_AUDIO_OPEN_FAILED"))
                return
            }
            if (envelope.optString("event") != "audio.session") return
            val data = envelope.getJSONObject("data")
            if (session.isEmpty() || session != data.optString("sessionId")) return
            val next = data.optLong("sequence", -1)
            if (next <= sequence) return
            sequence = next
            if (data.optString("kind") == "Closed") {
                fail(code(data.optString("reason"), "DINING_PHONE_AUDIO_ENDED"))
                return
            }
            val live = data.optJSONObject("live") ?: return
            when (live.optString("kind")) {
                "Input" -> if (live.optBoolean("final")) {
                    val item = live.getString("itemId")
                    val words = live.getString("text").trim().take(1500)
                    if (item.isNotBlank() && words.isNotEmpty() && !remote.containsKey(item)) {
                        remote[item] = words
                        while (remote.size > 32) remote.remove(remote.keys.first())
                        listener.transcript(remote.values.joinToString("\n").takeLast(6000))
                    }
                }
                "Tool" -> if (live.optString("action") == "report_call_outcome") {
                    val payload = live.getString("text")
                    if (payload.length <= 4096) listener.report(JSONObject(payload))
                }
            }
        } catch (_: Exception) {
            fail("DINING_PHONE_AUDIO_EVENT_INVALID")
        }
    }

    override fun failed(message: String) = fail("DINING_PHONE_AUDIO_UNAVAILABLE")

    private fun fail(code: String) {
        if (closed) return
        close()
        listener.failed(code)
    }

    override fun close() {
        if (closed) return
        closed = true
        if (session.isNotEmpty()) runCatching { client.cancel(session) }
        runCatching { client.close() }
    }

    companion object {
        private const val PURPOSE = "CALL_AGENT"
        private const val PROBE_TIMEOUT_MS = 6000L
        private val main = Handler(Looper.getMainLooper())

        @JvmStatic
        @Throws(IOException::class, InterruptedException::class)
        fun checkAvailable(context: Context) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                throw IOException("DINING_PHONE_AUDIO_CHECK_REQUIRES_WORKER")
            }
            val answer = CompletableFuture<String>()
            main.post { probe(context, Consumer { answer.complete(it) }) }
            val reason = try {
                answer.get(PROBE_TIMEOUT_MS + 1000, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                throw error
            } catch (_: Exception) {
                throw IOException("DINING_PHONE_AUDIO_CHECK_TIMEOUT")
            }
            if (reason.isNotEmpty()) throw IOException(reason)
        }

        /** Main-thread probe. Empty result means the engine can start a Call Agent session. */
        @JvmStatic
        fun probe(context: Context, completion: Consumer<String>) {
            var finished = false
            var client: AudioClient? = null
            var request = ""
            lateinit var timeout: Runnable
            fun finish(reason: String) {
                if (finished) return
                finished = true
                main.removeCallbacks(timeout)
                runCatching { client?.close() }
                completion.accept(reason)
            }
            timeout = Runnable { finish("DINING_PHONE_AUDIO_CHECK_TIMEOUT") }
            client = AudioClient(context, object : AudioClient.Listener {
                override fun connected() {
                    if (finished || request.isNotEmpty()) return
                    try {
                        request = client!!.call("audio.capabilities", JSONObject().put("purpose", PURPOSE))
                    } catch (_: Exception) {
                        finish("DINING_PHONE_AUDIO_UNAVAILABLE")
                    }
                }

                override fun event(event: String) {
                    if (finished) return
                    try {
                        val envelope = JSONObject(event)
                        if (envelope.optString("id") != request || request.isEmpty()) return
                        if (!envelope.optBoolean("ok")) {
                            finish(code(envelope.optJSONObject("error")?.optString("code"), "DINING_PHONE_AUDIO_UNAVAILABLE"))
                            return
                        }
                        val capability = envelope.getJSONObject("result").getJSONObject("callAgent")
                        finish(if (capability.optBoolean("available")) ""
                        else code(capability.optJSONArray("unavailableReasons")?.optString(0), "DINING_PHONE_AUDIO_UNAVAILABLE"))
                    } catch (_: Exception) {
                        finish("DINING_PHONE_AUDIO_UNAVAILABLE")
                    }
                }

                override fun failed(message: String) = finish("DINING_PHONE_AUDIO_UNAVAILABLE")
            })
            main.postDelayed(timeout, PROBE_TIMEOUT_MS)
            try {
                client.connect()
            } catch (_: Exception) {
                finish("DINING_PHONE_AUDIO_UNAVAILABLE")
            }
        }

        private fun code(candidate: String?, fallback: String): String =
            candidate?.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{1,100}")) } ?: fallback
    }
}
