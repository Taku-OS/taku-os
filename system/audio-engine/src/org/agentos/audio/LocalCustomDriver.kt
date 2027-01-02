// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/** Speech recognition on the phone. */
internal interface LiveEars : Closeable {
    /** Takes 16 kHz PCM16. Words are only ever made of the sound of one [recording], and reported with its number. */
    fun hear(recording: Long, pcm: ByteArray, count: Int)
    /** Drops the sound not listened to yet. From any thread. */
    fun forget()
}

/**
 * A model on the user's own computer that takes one text request at a time. The phone listens, writes down
 * and speaks; only text goes to that computer, with the key it asks for if the user saved one, and no login of
 * any provider. It is turn by turn,
 * not duplex: speaking over an answer cancels its request.
 *
 * The server keeps nothing, so a request that a lost connection swallowed is made again, within the one
 * budget of that outage ([awaitsAnswer]). Once any of its answer was spoken it is not: the user would hear
 * the beginning twice, and can ask again themselves. The outage still ends only with a whole answer or when
 * the user interrupts ([owesAnswer]): a server that breaks off every answer gets no new budget for each.
 */
internal class LocalCustomDriver(
    context: Context,
    request: AudioRequest,
    phone: LivePhone,
    private val modelName: String,
    private val model: () -> LocalModel,
    private val ears: ((Long, String, Boolean) -> Unit, (String) -> Unit) -> LiveEars,
    private val background: (() -> Unit) -> Unit = { Thread(it, "audio-local-model").start() },
) : LiveConversationDriver(context, request, "local", phone, CONNECT_TIMEOUT_MS) {
    private class Asked { @Volatile var answer: LocalModel.Answer? = null; @Volatile var cancelled = false
        fun cancel() { cancelled = true; answer?.close() } }
    /** Something to be answered: what the user said, or, with [from] null, what the phone has to say. */
    private class Prompt(val text: String, val from: Turn?, val fromUnlocked: Boolean = false)
    private class ToolCall { var name = ""; val arguments = StringBuilder() }

    @Volatile private var server: LocalModel? = null
    @Volatile private var hearing: LiveEars? = null
    /** Numbers the recordings. A mute and a lost connection end one, and with it whatever is still made of its sound. */
    private val recording = AtomicLong()
    @Volatile private var asked: Asked? = null
    private var asks = 0
    private var reply: LiveOutputTurn? = null
    private val sentence = StringBuilder()
    private val tools = sortedMapOf<Int, ToolCall>()
    /** The user's words that no answer was asked for yet. Kept apart from the conversation so far, which a lock can withhold. */
    private var question: Prompt? = null
    /** What the phone has to say and the model has not been told. */
    private val told = ArrayDeque<Prompt>()
    /** What the request under way asks, until some of its answer was spoken. */
    private var unanswered = emptyList<Prompt>()
    /** A request was made and its answer has not come to its end. */
    private var incomplete = false
    /** Whom the request under way is for. What the model does in it counts as asked for by nobody else. */
    private var answers: Turn? = null
    /** Turned off for the rest of the call by a server that does not know functions: it can still talk. */
    private var offersTools = true

    override val transcribes = true
    override val answering get() = asked != null || question != null || told.isNotEmpty()
    override val owesAnswer get() = incomplete || question != null || told.isNotEmpty()
    override val awaitsAnswer get() = unanswered.isNotEmpty() || asked == null && (question != null || told.isNotEmpty())

    override fun connect() {
        val owner = connection
        reply = null; sentence.setLength(0); tools.clear()
        for(prompt in unanswered.asReversed()) if(prompt.from != null) question = prompt else told.addFirst(prompt)
        unanswered = emptyList()
        if(hearing == null) hearing = ears({ from, text, final -> post { if(from == recording.get()) heardWords(text, final) } }, { code -> post(ANY) { throw AudioFailure(code, "The phone cannot listen") } })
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
        newRecording()
        asked.also { asked = null }?.cancel()
        server.also { server = null }?.close()
    }

    override fun released() { hearing?.close(); hearing = null }

    /** Also when the microphone opens again: a block read just before the mute may have come after it. */
    override fun listening(active: Boolean) {
        newRecording()
        // A sentence cut off by the mute button was not meant for the model.
        if(!active) post { if(input?.final == false) releaseInput() }
    }

    private fun newRecording() { recording.incrementAndGet(); hearing?.forget() }

    override fun sendAudio(bytes: ByteArray, count: Int): Boolean { hearing?.hear(recording.get(), bytes, count); return true }

    private fun heardWords(text: String, final: Boolean) {
        if(!connected || isMuted) return
        val turn = input?.takeIf { !it.final } ?: beginSpeech()
        if(!final) return partly(turn, text)
        // The recognizer waited for the pause that ends a sentence.
        io.setSpeech(false)
        heard(turn, text)
        sendText(text, turn)
    }

    override fun sendText(text: String, from: Turn?) {
        // Task progress is part of the conversation the request carries anyway.
        if(from != null) question = from.said?.let { Prompt(it.text, from) } else told.addLast(Prompt("${LiveTextModel.PHONE} $text", null, !lockedAway))
        proceed()
    }

    override fun answerInterrupted() {
        asked.also { asked = null }?.cancel()
        reply = null; sentence.setLength(0); tools.clear(); unanswered = emptyList(); question = null; incomplete = false
        outageOver()
    }

    override fun tick(now: Long) = proceed()

    /** The user comes first; what the phone has to say gets an answer of its own, so that nothing in it can pass for the user's wish. */
    private fun proceed() {
        if(!connected || asked != null || question == null && told.isEmpty()) return
        val prompts = question?.let(::listOf) ?: told.toList().also { told.clear() }
        question = null
        unanswered = prompts; incomplete = true; answers = prompts.first().from
        val current = Asked().also { asked = it }
        asks++
        val messages = JSONArray().put(message("system", LiveTextModel.instructions(screen = false)))
        for(turn in turns()) if(turn !== answers?.said) messages.put(when(turn.role) {
            "model" -> message("assistant", turn.text)
            "user" -> message("user", turn.text)
            else -> message("user", "${LiveTextModel.PHONE} " + MossWireProtocol.untrusted("task_progress", turn.text))
        })
        for(prompt in prompts) messages.put(message("user", if(prompt.fromUnlocked && lockedAway) WITHHELD else prompt.text))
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
        unanswered = emptyList()
        say(reply ?: newReply(answers).also { reply = it }, whole, last = false)
    }

    private fun complete() {
        asked = null; unanswered = emptyList(); incomplete = false
        outageOver()
        val rest = sentence.toString()
        if(reply != null || rest.isNotBlank()) say(reply ?: newReply(answers), rest, last = true)
        reply = null; sentence.setLength(0)
        val calls = tools.toMap(); tools.clear()
        for((index, call) in calls) {
            // Servers number the calls of each answer from the start again.
            val id = "local-$asks-$index"
            val args = runCatching { JSONObject(call.arguments.toString().ifBlank { "{}" }) }.getOrNull()
            if(call.name != LiveTextModel.AGENT || args == null) sendResult(id, "", MossWireProtocol.toolError("Unsupported Live tool or arguments."))
            else callAgent(id, args, answers)
        }
        proceed()
    }

    override fun sendResult(callId: String, action: String, result: JSONObject) {
        if(action == "stop") return
        sendText("Result of your call ${action.ifBlank { callId }}. Tell the user what came of it:\n" +
            MossWireProtocol.untrusted("task_result", result.toString()), from = null)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val WITHHELD = "${LiveTextModel.PHONE} There is news about a task, but the phone was locked before you could be told. " +
            "Ask the user to unlock it, without guessing what the news is."
        private const val SENTENCE_ENDS = "。！？!?\n"
    }
}
