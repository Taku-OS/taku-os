// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/** Alibaba Cloud Model Studio in Beijing, with the user's own key. */
internal class QwenEndpoint : OmniEndpoint {
    @Volatile private var operation: EngineConfig.Control? = null

    override fun request(): Request {
        val credential = EngineConfig.Control(JSONObject().put("op", "qwenCredential")).also { operation = it }.use { it.execute() }
        return Request.Builder().url(url(credential.optString("workspace").takeUnless { credential.isNull("workspace") }))
            .header("Authorization", "Bearer " + credential.getString("key")).build()
    }

    override fun cancel() { operation?.close() }

    companion object {
        private val WORKSPACE = Regex("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")

        /** A key that belongs to a workspace is served by that workspace's own host. */
        fun url(workspace: String?): String {
            // It becomes part of a host name, which travels in the clear: nothing that looks like a key may.
            if(!workspace.isNullOrEmpty() && (!WORKSPACE.matches(workspace) || workspace.startsWith("sk-")))
                throw AudioFailure("PROVIDER_NOT_CONFIGURED", "The Qwen workspace is not valid")
            val host = if(workspace.isNullOrEmpty()) "dashscope.aliyuncs.com" else "$workspace.cn-beijing.maas.aliyuncs.com"
            return "wss://$host/api-ws/v1/realtime?model=${AudioProfiles.live(AudioProfiles.LIVE_QWEN)!!.modelId}"
        }
    }
}

/**
 * Qwen Omni over one WebSocket, asked for text that the phone speaks. The phone finds the sentences
 * ([LiveSpeechTurns]) and asks for each answer itself, so the picture of the screen, if shared, is the one
 * the user is talking about. No WebRTC is involved.
 *
 * What became of a call goes back as a message: the service ends a conversation that holds more than a few
 * function results.
 */
internal class QwenOmniDriver(
    context: Context,
    request: AudioRequest,
    phone: LivePhone,
    private val client: OkHttpClient,
    private val jpeg: (ScreenPicture) -> ByteArray,
    private val endpoint: OmniEndpoint = QwenEndpoint(),
) : LiveConversationDriver(context, request, request.profileId, phone, CONNECT_TIMEOUT_MS) {
    /** One question and its answer, as items the service holds. */
    private class Exchange { val items = ArrayList<String>(); var record: String? = null; var recordDue = false }
    private class ToolCall(val id: String, val name: String, val arguments: String)
    /** Text to be answered; [from] is null when the phone itself has something to say. */
    private class Message(val text: String, val from: Turn?)

    private var socket: WebSocket? = null
    /** Guards [socket]: a call that ends on another thread meanwhile either closes the new one or prevents it. */
    private val opening = Any()
    private var accepted = false
    private val messages = ArrayDeque<Message>()
    private val exchanges = ArrayDeque<Exchange>()
    private var forgotten = false
    /** Whose words the service writes down next, in order; null for a silence that only carries a picture. */
    private val committed = kotlin.collections.ArrayDeque<Turn?>()
    private val unheard = HashMap<String, Turn?>()
    private var speaking: Turn? = null
    /** The newest thing the user said or typed that no answer was asked for yet. */
    private var question: Turn? = null
    /** Whom the answer under way is for. What the model does in it counts as asked for by nobody else. */
    private var answers: Turn? = null
    /** The answer failed and is asked for again, with nothing added. */
    private var again = false
    private var pictured = false
    /** The permission the newest picture the model has was sent under. */
    private var seen = 0L
    /** When that picture was taken. */
    private var seenAt = 0L
    private var askedAt = 0L
    private var asked = false
    private var begun = false
    private var overtaken = false
    private var failures = 0
    private var settledAt = 0L
    private var lastCheckAt = 0L
    private val calls = ArrayList<ToolCall>()
    private var words = ""
    private val offersScreen get() = request.screenActions && LiveCapability.ACT in capabilities

    private val turns = LiveSpeechTurns(object : LiveSpeechTurns.Listener {
        override fun started() { speaking = beginSpeech() }
        override fun audio(pcm: ByteArray) { sound(pcm) }
        override fun ended() {
            attachPicture()
            send("input_audio_buffer.commit")
            committed.addLast(speaking)
            question = speaking; speaking = null
            io.setSpeech(false)
            proceed()
        }
    })

    override val transcribes = true
    override val answering get() = asked || again || question != null || messages.isNotEmpty()

    override fun connect() {
        accepted = false
        messages.clear(); exchanges.clear(); committed.clear(); unheard.clear(); calls.clear(); turns.reset()
        speaking = null; question = null; answers = null; again = false; pictured = false; seen = 0; seenAt = 0; asked = false; begun = false; overtaken = false; failures = 0; settledAt = 0
        // A new connection knows nothing of the call so far.
        forgotten = true
        val owner = connection
        val request = endpoint.request()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = post(owner) { emit(LiveAudioEvent.Connection("handshaking")) }
            override fun onMessage(webSocket: WebSocket, text: String) = post(owner, text.length) { receive(text) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                lost(owner, if("quota" in reason) "PROVIDER_RATE_LIMITED" else if(refused(reason)) "PROVIDER_BILLING" else "PROVIDER_DISCONNECTED")
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(owner, when(response?.code) {
                401, 403 -> "PROVIDER_AUTH_FAILED"
                429 -> "PROVIDER_RATE_LIMITED"
                in 400..499 -> "PROVIDER_REJECTED"
                else -> "NETWORK_FAILED"
            })
        }
        synchronized(opening) { if(current()) socket = client.newWebSocket(request, listener) }
    }

    override fun disconnect() {
        endpoint.cancel()
        synchronized(opening) { socket.also { socket = null } }?.run { close(1000, null); cancel() }
    }

    private fun refused(message: String) = PAYMENT.any { message.contains(it, ignoreCase = true) }

    private fun send(type: String, fields: JSONObject = JSONObject()) {
        val ws = synchronized(opening) { socket } ?: throw AudioFailure("NETWORK_FAILED", "Live Talk is not connected")
        if(ws.queueSize() > MAX_QUEUED_BYTES || !ws.send(fields.put("type", type).toString())) throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
    }

    private fun sound(pcm: ByteArray) = send("input_audio_buffer.append", JSONObject().put("audio", Base64.encodeToString(pcm, 0, pcm.size, Base64.NO_WRAP)))

    private fun message(text: String) = send("conversation.item.create", JSONObject().put("item", JSONObject().put("type", "message").put("role", "user")
        .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", text)))))

    override fun sendAudio(bytes: ByteArray, count: Int): Boolean { turns.feed(bytes, count); return true }
    override fun audioBacklog() = synchronized(opening) { socket }?.queueSize() ?: 0L
    override fun listening(active: Boolean) { if(!active) post { stopListening() } }
    override fun openingWords() = turns.begin()
    override fun voiceDetected() = Unit
    override fun voiceMayEnd() = !turns.talking

    /** A sentence cut off by the mute button was not meant for the model. */
    private fun stopListening() {
        if(!isMuted) return
        if(turns.talking) send("input_audio_buffer.clear")
        turns.reset(); speaking = null
    }

    override fun sendText(text: String, from: Turn?) {
        messages.addLast(Message(if(from != null) text else "$PHONE $text", from))
        if(from != null) question = from
        proceed()
    }

    /** The service takes a picture only together with sound. */
    private fun attachPicture() {
        val picture = screen.picture() ?: return
        val image = jpeg(picture)
        val fields = JSONObject().put("image", Base64.encodeToString(image, 0, image.size, Base64.NO_WRAP))
        // The screen may have been locked while the picture was encoded.
        if(!screen.send(picture) { send("input_image_buffer.append", fields) }) return
        pictured = true; seen = screen.grant; seenAt = picture.takenAt
    }

    override fun tick(now: Long) {
        // A picture is only taken with a question. A lock in between must not go unnoticed until then.
        if(screen.shared && now - lastCheckAt >= CHECK_MS) { lastCheckAt = now; screen.visible() }
        if(asked && now - askedAt > LONGEST_ANSWER_MS) throw AudioFailure("NETWORK_FAILED", "Live provider did not answer")
        if(!asked) proceed()
    }

    /**
     * Asks for an answer once everything it depends on is there. The user comes first; what the phone has to
     * say gets an answer of its own, so that nothing in it can pass for the user's wish.
     */
    private fun proceed() {
        val now = SystemClock.elapsedRealtime()
        if(!connected || asked || turns.talking || now < settledAt || question == null && !again && messages.isEmpty()) return
        val asker = question
        val sent = if(asker == null && again) emptyList() else messages.filter { (it.from != null) == (asker != null) }
        if(asker != null || !again) answers = asker
        exchanges.addLast(Exchange())
        while(exchanges.size > KEPT) { exchanges.removeFirst().also { old -> (old.items + listOfNotNull(old.record)).forEach(::delete) }; forgotten = true }
        if(forgotten) earlier(MAX_RECORD)?.let { record ->
            exchanges.forEach { old -> old.record?.let(::delete); old.record = null }
            exchanges.last().recordDue = true
            message("$PHONE The conversation so far, for your information:\n" + MossWireProtocol.untrusted("context", record))
        }
        takeNotes()?.let { message("$PHONE $it") }
        if(!pictured && screen.visible()) {
            sound(SILENCE)
            attachPicture()
            send("input_audio_buffer.commit")
            committed.addLast(null)
        }
        messages.removeAll(sent)
        for(message in sent) message(message.text)
        question = null; again = false; pictured = false
        asked = true; begun = false; overtaken = false; askedAt = now
        send("response.create")
    }

    private fun delete(item: String) = send("conversation.item.delete", JSONObject().put("item_id", item))

    override fun answerInterrupted() {
        if(!asked || overtaken) return
        overtaken = true
        // Before the service announces the answer it refuses to cancel it.
        if(begun) send("response.cancel")
    }

    private fun receive(text: String) {
        val event = runCatching { JSONObject(text) }.getOrElse { throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider sent an unreadable event") }
        val type = event.optString("type")
        if(!connected) return when(type) {
            "session.created" -> if(!accepted) {
                accepted = true
                send("session.update", JSONObject().put("session", JSONObject().put("modalities", JSONArray().put("text"))
                    .put("instructions", LiveTextModel.instructions(offersScreen)).put("turn_detection", JSONObject.NULL).put("tools", LiveTextModel.tools(offersScreen))))
            } else Unit
            "session.updated" -> if(accepted) ready() else Unit
            "error" -> throw AudioFailure(errorCode(event), "Live provider refused the session")
            else -> Unit
        }
        when(type) {
            "input_audio_buffer.committed" -> if(committed.isNotEmpty()) unheard[event.optString("item_id")] = committed.removeFirst()
            "conversation.item.created" -> event.optJSONObject("item")?.let(::created)
            "conversation.item.input_audio_transcription.completed", "conversation.item.input_audio_transcription.failed" -> {
                val turn = unheard.remove(event.optString("item_id")) ?: return
                val said = event.optString("transcript").trim()
                // A cough, a door, music: nobody wants the answer to it.
                if(said.isEmpty() && turn === input && io.outputs.isEmpty()) answerInterrupted()
                heard(turn, said)
            }
            "response.created" -> { begun = true; calls.clear(); words = ""; if(overtaken) send("response.cancel") }
            "response.text.done" -> words += event.optString("text")
            "response.function_call_arguments.done" -> calls += ToolCall(event.optString("call_id"), event.optString("name"), event.optString("arguments"))
            "response.done" -> answered(event.optJSONObject("response"))
            "error" -> failed(event)
        }
    }

    private fun created(item: JSONObject) {
        val exchange = exchanges.peekLast() ?: return
        val id = item.optString("id").ifBlank { return }
        val isText = item.optJSONArray("content")?.optJSONObject(0)?.optString("type") == "input_text"
        if(exchange.recordDue && isText) { exchange.recordDue = false; exchange.record = id } else exchange.items += id
    }

    private fun answered(response: JSONObject?) {
        val wanted = asked && !overtaken
        val completed = response?.optString("status") == "completed"
        // Still [asked] meanwhile, so nothing is sent in between.
        if(wanted && completed) carryOut(answers, seen, seenAt)
        asked = false; begun = false; overtaken = false
        if(!wanted || completed) return proceed()
        retry(response?.optJSONObject("status_details")?.optJSONObject("error")?.optString("message").orEmpty())
    }

    /**
     * Does everything one answer asks for, for whom it was given and by the picture it was given on. What comes of
     * the calls goes back together after the last one: a new question would come with a new picture and another asker.
     */
    private fun carryOut(asker: Turn?, picture: Long, takenAt: Long) {
        failures = 0
        if(words.isNotBlank()) say(words.trim(), asker)
        for(call in calls) {
            val args = runCatching { JSONObject(call.arguments.ifBlank { "{}" }) }.getOrNull()
            when {
                args == null -> sendResult(call.id, "", MossWireProtocol.toolError("Invalid Live tool arguments."))
                call.name == LiveTextModel.AGENT -> callAgent(call.id, args, asker)
                call.name == LiveTextModel.SCREEN && offersScreen -> try { callScreen(call.id, LiveTextModel.step(args), asker, picture, takenAt) }
                    catch(error: IllegalArgumentException) { sendResult(call.id, "", MossWireProtocol.toolError(error.message ?: "Invalid step.")) }
                else -> sendResult(call.id, "", MossWireProtocol.toolError("Unsupported Live tool."))
            }
        }
        calls.clear()
    }

    private fun failed(event: JSONObject) {
        val message = event.optJSONObject("error")?.optString("message").orEmpty()
        if(HARMLESS in message) return
        if(STUCK in message) throw AudioFailure("PROVIDER_DISCONNECTED", "Live provider lost track of the conversation")
        if(asked && !begun) { asked = false; retry(message) } else Log.w("AudioLive", "provider=${request.profileId} serviceError")
    }

    private fun retry(message: String) {
        if(refused(message)) throw AudioFailure("PROVIDER_BILLING", "Live provider refused to answer")
        if(++failures >= MOST_FAILURES) throw AudioFailure("PROVIDER_REJECTED", "Live provider does not answer")
        again = true
        proceed()
    }

    private fun errorCode(event: JSONObject): String {
        val error = event.optJSONObject("error") ?: event
        return MossWireProtocol.classifyServerError(error.optString("code"), error.optString("type"))
            .let { if(it == "PROVIDER_REJECTED" && refused(error.optString("message"))) "PROVIDER_BILLING" else it }
    }

    override fun sendResult(callId: String, action: String, result: JSONObject) {
        if(action == "stop") return
        // What a tap did is only on the screen once it has stopped moving.
        if(result.optString("state") == "done") settledAt = SystemClock.elapsedRealtime() + SETTLE_MS
        sendText("Result of your call ${action.ifBlank { callId }}. Go on with the user's request, or tell the user what came of it:\n" +
            MossWireProtocol.untrusted("task_result", result.toString()), from = null)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val PHONE = LiveTextModel.PHONE
        /** Questions the service holds, the new one included; it allows only a few pictures. */
        const val KEPT = 3
        const val MAX_RECORD = 4_000
        const val LONGEST_ANSWER_MS = 25_000L
        const val SETTLE_MS = 600L
        const val CHECK_MS = 200L
        const val MOST_FAILURES = 3
        /** Room for one picture; more than that waiting means the connection is not moving. */
        const val MAX_QUEUED_BYTES = 600_000L
        /** 200 ms. */
        val SILENCE = ByteArray(LiveSpeechTurns.BLOCK_BYTES * 5)
        /** The answer was complete before the service heard that nobody wants it. */
        const val HARMLESS = "Cannot cancel"
        const val STUCK = "Turn queue overflow"
        val PAYMENT = listOf("Arrearage", "overdue", "insufficient", "AllocationQuota", "AccessDenied", "Access denied")
    }
}
