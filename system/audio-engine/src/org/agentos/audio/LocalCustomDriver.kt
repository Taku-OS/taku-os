// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque

/** Speech recognition on the phone. */
internal interface LiveEars : Closeable {
    fun hear(pcm: ByteArray, count: Int)
}

/**
 * A model on the user's own computer that takes one text request at a time. The phone listens, writes down
 * and speaks; only text goes to that computer, and no login or key of any provider. It is turn by turn,
 * not duplex: speaking over an answer cancels its request.
 */
internal class LocalCustomDriver(
    context: Context,
    request: AudioRequest,
    phone: LivePhone,
    private val modelName: String,
    private val model: () -> LocalModel,
    private val ears: ((String, Boolean) -> Unit, (String) -> Unit) -> LiveEars,
    private val background: (() -> Unit) -> Unit = { Thread(it, "audio-local-model").start() },
) : LiveConversationDriver(context, request, "local", phone, CONNECT_TIMEOUT_MS) {
    private class Asked { @Volatile var answer: LocalModel.Answer? = null; @Volatile var cancelled = false
        fun cancel() { cancelled = true; answer?.close() } }
    private class ToolCall { var name = ""; val arguments = StringBuilder() }

    @Volatile private var server: LocalModel? = null
    @Volatile private var hearing: LiveEars? = null
    @Volatile private var asked: Asked? = null
    private var asks = 0
    private var reply: LiveOutputTurn? = null
    private val sentence = StringBuilder()
    private val tools = sortedMapOf<Int, ToolCall>()
    /** What the phone has to say and the model has not been told. */
    private val told = ArrayDeque<String>()
    private var question = false
    private var unanswered = false
    /** Turned off for the rest of the call by a server that does not know functions: it can still talk. */
    private var offersTools = true

    override val transcribes = true
    override val answering get() = asked != null || question || told.isNotEmpty()

    override fun connect() {
        val owner = connection
        told.clear(); reply = null; sentence.setLength(0); tools.clear()
        // The server keeps nothing, so a question the connection swallowed can simply be asked again.
        question = unanswered
        if(hearing == null) hearing = ears({ text, final -> post(ANY) { heardWords(text, final) } }, { code -> post(ANY) { throw AudioFailure(code, "The phone cannot listen") } })
        val opened = model().also { server = it }
        background {
            val failure = failureOf { opened.check() }
            post(owner) { if(failure != null) throw failure; ready() }
        }
    }

    private fun failureOf(action: () -> Unit): AudioFailure? = try { action(); null }
        catch(error: AudioFailure) { error }
        catch(_: IOException) { AudioFailure("NETWORK_FAILED", "The model server cannot be reached") }
        catch(_: org.json.JSONException) { AudioFailure("PROVIDER_PROTOCOL_ERROR", "The model server sent an unreadable answer") }

    override fun disconnect() {
        asked.also { asked = null }?.cancel()
        server.also { server = null }?.close()
    }

    override fun released() { hearing?.close(); hearing = null }

    override fun sendAudio(bytes: ByteArray, count: Int): Boolean { hearing?.hear(bytes, count); return true }

    private fun heardWords(text: String, final: Boolean) {
        if(!connected || isMuted) return
        val turn = input?.takeIf { !it.final } ?: beginSpeech()
        if(!final) return partly(turn, text)
        // The recognizer waited for the pause that ends a sentence.
        io.setSpeech(false)
        heard(turn, text)
        question = true; unanswered = true
        proceed()
    }

    /** What the user types is part of the conversation the request carries, like what the user says. */
    override fun sendText(text: String, byUser: Boolean) {
        if(byUser) { question = true; unanswered = true } else told.addLast("${LiveTextModel.PHONE} $text")
        proceed()
    }

    override fun answerInterrupted() {
        asked.also { asked = null }?.cancel()
        reply = null; sentence.setLength(0); tools.clear(); unanswered = false
    }

    override fun tick(now: Long) = proceed()

    private fun proceed() {
        if(!connected || asked != null || !question && told.isEmpty()) return
        val current = Asked().also { asked = it }
        asks++
        val messages = JSONArray().put(message("system", LiveTextModel.instructions(screen = false)))
        for(turn in turns()) messages.put(when(turn.role) {
            "model" -> message("assistant", turn.text)
            "user" -> message("user", turn.text)
            else -> message("user", "${LiveTextModel.PHONE} " + MossWireProtocol.untrusted("task_progress", turn.text))
        })
        while(told.isNotEmpty()) messages.put(message("user", told.removeFirst()))
        question = false
        ask(current, JSONObject().put("model", modelName).put("stream", true).put("messages", messages))
    }

    private fun ask(current: Asked, request: JSONObject) {
        val owner = connection
        val from = server ?: return
        if(offersTools) request.put("tools", LiveTextModel.tools(screen = false))
        fun ifWanted(action: () -> Unit) = post(owner) { if(asked === current) action() }
        background {
            var refusedTools = false
            val failure = failureOf {
                try {
                    from.ask(request).use { answer ->
                        current.answer = answer
                        if(!current.cancelled) answer.read { part -> ifWanted { add(part) } }
                    }
                } catch(_: LocalToolsRefused) { refusedTools = true }
            }
            ifWanted {
                if(failure != null) throw failure
                if(refusedTools) { request.remove("tools"); offersTools = false; ask(current, request) } else complete()
            }
        }
    }

    private fun message(role: String, text: String) = JSONObject().put("role", role).put("content", text)

    private fun add(part: JSONObject) {
        part.optJSONArray("tool_calls")?.let { list ->
            for(i in 0 until list.length()) {
                val piece = list.optJSONObject(i) ?: continue
                val function = piece.optJSONObject("function") ?: continue
                val call = tools.getOrPut(piece.optInt("index", i)) { ToolCall() }
                if(call.name.isEmpty()) call.name = function.optString("name")
                call.arguments.append(function.optString("arguments"))
                if(call.arguments.length > MAX_TEXT) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "The model server sent too much")
            }
        }
        if(part.isNull("content")) return
        sentence.append(part.optString("content"))
        // The first sentence can be heard while the rest is still being written.
        val end = sentence.indices.lastOrNull { sentence[it] in SENTENCE_ENDS || sentence[it] == '.' && sentence.getOrNull(it + 1)?.isWhitespace() == true } ?: -1
        if(end < 0) return
        val whole = sentence.substring(0, end + 1)
        if(whole.isBlank()) return
        sentence.delete(0, end + 1)
        say(reply ?: newReply().also { reply = it }, whole, last = false)
    }

    private fun complete() {
        asked = null; unanswered = false
        val rest = sentence.toString()
        if(reply != null || rest.isNotBlank()) say(reply ?: newReply(), rest, last = true)
        reply = null; sentence.setLength(0)
        val calls = tools.toMap(); tools.clear()
        for((index, call) in calls) {
            // Servers number the calls of each answer from the start again.
            val id = "local-$asks-$index"
            val args = runCatching { JSONObject(call.arguments.toString().ifBlank { "{}" }) }.getOrNull()
            if(call.name != LiveTextModel.AGENT || args == null) sendResult(id, "", MossWireProtocol.toolError("Unsupported Live tool or arguments."))
            else callAgent(id, args)
        }
        proceed()
    }

    override fun sendResult(callId: String, action: String, result: JSONObject) {
        if(action == "stop") return
        sendText("Result of your call ${action.ifBlank { callId }}. Tell the user what came of it:\n" +
            MossWireProtocol.untrusted("task_result", result.toString()), byUser = false)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val SENTENCE_ENDS = "。！？!?\n"
    }
}
