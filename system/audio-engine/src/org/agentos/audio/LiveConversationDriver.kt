// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** What the phone lends to a call: its voice, its screen and the user's standing choices about both. */
internal class LivePhone(
    val speech: () -> LiveSpeech,
    val screen: () -> LiveScreenSource,
    /** Why the screen must not be shown to a model right now, apart from the lock screen; null when it may. */
    val screenBlocked: () -> String?,
    val allowLockedRead: () -> Boolean,
    val cue: LiveConnectCuePolicy.Sink?,
)

/**
 * A Live call with a model that answers in text or commands and leaves the talking to the phone. One
 * worker owns the call: the microphone and playback lease, the first words after "Hey Taku", the
 * connection's only retry budget ([LiveLink]), mute, tool calls and the conversation so far. A subclass
 * only speaks its model's protocol.
 *
 * Everything but [start], [live], [finish] and [close] runs on the worker. Other threads hand their work
 * over with [post].
 */
internal abstract class LiveConversationDriver(
    private val context: Context,
    protected val request: AudioRequest,
    private val label: String,
    private val phone: LivePhone,
    private val connectTimeoutMs: Long,
) : AudioDriver {
    private class Work(val generation: Long, val bytes: Int, val run: () -> Unit)
    /**
     * Something the user said or typed, and the only thing that lets a model act for the user: whatever answers
     * it directly carries it along, and an answer to anything else carries none. [final] once its words are
     * known, if the model ever tells them; [said] are those words, null when it was only a noise.
     */
    protected class Turn(val id: String) { var final = false; var ended = false; var said: LiveHistoryTurn? = null }
    /**
     * Ends once, by whichever comes first: an answer before [deadline] (0 = none), the deadline, or the end of the
     * connection. The clock is read under the lock that the end is decided under, so an answer is never late.
     */
    private class Call(val turn: Turn?, val action: String, val event: LiveAudioEvent, private val deadline: Long) {
        private val result = AtomicReference<String?>()
        @Volatile private var withdrawn = false
        var delivered = false
        val pending get() = !withdrawn && result.get() == null
        private val overdue get() = pending && deadline != 0L && SystemClock.elapsedRealtime() >= deadline

        /** As [MossWireProtocol.acceptToolResult]; from [deadline] on refused, also before anybody called [expire]. */
        @Synchronized fun answer(value: String): String? {
            if(withdrawn || overdue) throw AudioFailure("SESSION_CHANGED", "The provider tool call is no longer active")
            return MossWireProtocol.acceptToolResult(result, value)
        }
        /** Whether the call has timed out just now. */
        @Synchronized fun expire(): Boolean = overdue.also { if(it) withdrawn = true }
        /** Whether the call was open until now. */
        @Synchronized fun retire(): Boolean = pending.also { withdrawn = true }
    }

    private val stopped = AtomicBoolean()
    private val finishing = AtomicBoolean()
    private val muted = AtomicBoolean(request.muted)
    private val generation = AtomicLong()
    private val failure = AtomicReference<String?>()
    private val work = ArrayBlockingQueue<Work>(512)
    private val workBytes = AtomicInteger()
    private val calls = ConcurrentHashMap<String, Call>()
    private val answered = ArrayDeque<String>()
    private val cuePolicy = LiveConnectCuePolicy()
    private val privacy by lazy { LiveDevicePrivacy(context, phone.allowLockedRead) }
    private val opening = LiveOpening.of(request, SystemClock.elapsedRealtime())
    private lateinit var sink: AudioDriver.Sink
    private lateinit var speech: LiveSpeech
    private var worker: Thread? = null
    private var link: LiveLink.State = LiveLink.initial(request.muted)
    private var connectDeadline = 0L
    private var opened = false
    private var counter = 0L
    private var heldBlock: LiveSpeech.Block? = null
    /** The microphone is being read. The worker's own view, so nothing said during a mute is read after it. */
    private var hearing = false
    private val notes = ArrayDeque<String>()
    private val history = ArrayDeque<LiveHistoryTurn>(request.history)
    private var historyChars = request.history.sumOf { it.text.length }
    private var lastConfirmedInput = ""

    /** Written only by the worker; [live] reads it to refuse commands before the model is ready. */
    @Volatile protected var connected = false
        private set
    @Volatile protected var connection = 0L
        private set
    /** The user's latest words, until something else is sent to a model that does not tell what it answers. */
    protected var input: Turn? = null
        private set
    protected val capabilities: Set<LiveCapability> = AudioProfiles.live(request.profileId)?.capabilities.orEmpty()
    protected val screen = LiveScreenShare(phone.screen, { if(privacy.deviceLocked()) "DEVICE_LOCKED" else phone.screenBlocked() }, ::emit, ::reachable,
        sharing = request.video == "screen" && LiveCapability.SCREEN_SHARE in capabilities)
    protected val isMuted get() = muted.get()

    protected val io: LiveAudioIo = LiveAudioIo(context, failure, stopped, ::captureAllowed, object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) = this@LiveConversationDriver.emit(event)
        override fun level(level: Float, frames: Int) = sink.level(level, frames)
        override fun upload(bytes: ByteArray, count: Int) = sendAudio(bytes, count)
        override fun uploadBacklog() = audioBacklog()
        override fun localSpeechStarted() = voiceDetected()
        override fun localSpeechMayEnd() = voiceMayEnd()
        override fun speechChanged(active: Boolean) { if(!active) { input?.ended = true; deliverCalls() } }
        override fun remember(turn: LiveOutputTurn) { this@LiveConversationDriver.remember("model", turn.text.toString()) }
    }, playbackAllowed = ::playbackAllowed)

    /** Opens connection [connection]; ends in [ready], [lost] or a thrown [AudioFailure]. Must not block for long. */
    protected abstract fun connect()
    /** Lets go of the current connection, if any. Also called from [close], on any thread. */
    protected abstract fun disconnect()
    /** Sends captured 16 kHz PCM16; false when it was not taken. */
    protected abstract fun sendAudio(bytes: ByteArray, count: Int): Boolean
    protected open fun audioBacklog(): Long = 0L
    /** The connection may take microphone audio from now on, or no longer (muted, on any thread). */
    protected open fun listening(active: Boolean) {}
    /** Whether the connection carries the screen this very moment, for a model whose connection falters without ending. Asked by the worker. */
    protected open fun reachable() = true
    /** The user stopped sharing the screen: pictures already on their way are void. Called on any thread. */
    protected open fun screenWithdrawn() {}
    /** Ready again or for the first time, before anything else is sent. */
    protected open fun introduce() {}
    /** The words after "Hey Taku" follow as the first audio. */
    protected open fun openingWords() {}
    /** Sends what [takeNotes] returns, for a model that would not get it otherwise. As with everything the phone has to say, nobody asked for it. */
    protected open fun sendNotes() {}
    /** Sends [text]; the model answers it. [from] is null for what the phone itself has to say: that answer acts for nobody. */
    protected abstract fun sendText(text: String, from: Turn?)
    /** The result of a call the model made. */
    protected abstract fun sendResult(callId: String, action: String, result: JSONObject)
    /** The model is still answering; nothing else may be asked meanwhile. */
    protected abstract val answering: Boolean
    /** A request was not answered to its end, whether or not it will be made again. Its outage is not over. */
    protected open val owesAnswer: Boolean get() = false
    /** The user waits for an answer of which nothing was heard yet. A lost connection makes the request again. */
    protected open val awaitsAnswer: Boolean get() = false
    /** The user spoke or typed over the answer. */
    protected open fun answerInterrupted() {}
    /** Regular work while connected, about every 10 ms. */
    protected open fun tick(now: Long) {}
    /** The phone's own voice detector heard speech begin. */
    protected open fun voiceDetected() { beginSpeech() }
    protected open fun voiceMayEnd(): Boolean = true
    /** Whether the model reports the user's words; calls then wait for them. */
    protected abstract val transcribes: Boolean

    override fun start(sink: AudioDriver.Sink) {
        this.sink = sink
        worker = Thread({ run() }, "audio-live-$label").also { it.start() }
    }

    override fun live(command: LiveAudioCommand) {
        if(stopped.get()) throw AudioFailure("INPUT_CLOSED", "The live session has closed")
        if(command is LiveAudioCommand.Mute) {
            if(muted.getAndSet(command.muted) == command.muted) return
            if(command.muted) { opening.cancel(); listening(false) }
            return post(ANY) { muteChanged() }
        }
        if(command is LiveAudioCommand.ContextNote) return post(ANY) { note(command.text) }
        if(command is LiveAudioCommand.SetVideo) {
            if(LiveCapability.SCREEN_SHARE !in capabilities) throw AudioFailure("UNSUPPORTED_PROFILE", "This Live Talk model cannot see the screen")
            screen.choose(command.source == "screen")
            if(!screen.shared) screenWithdrawn()
            return post(ANY) { screen.visible() }
        }
        if(command is LiveAudioCommand.RequestKeyframe) return
        if(!connected) throw AudioFailure("LIVE_CONNECTING", "Wait for Live Talk to connect")
        if(command is LiveAudioCommand.ToolResult) {
            val call = calls[command.callId] ?: throw AudioFailure("SESSION_CHANGED", "The provider tool call is no longer active")
            val accepted = call.answer(command.result) ?: return
            post { finishCall(command.callId, call, JSONObject(accepted)) }
            return MossWireProtocol.checkToolResult(command.result)
        }
        post { handle(command) }
    }

    override fun finish() { finishing.set(true); close() }
    override fun close() {
        if(!stopped.compareAndSet(false, true)) return
        generation.incrementAndGet()
        disconnect()
        io.stopNow()
        worker?.interrupt()
    }

    /** Whether the connection the worker is opening or using is still wanted. */
    protected fun current() = !stopped.get() && connection == generation.get()
    private fun captureAllowed() = !muted.get() && current()
    private fun playbackAllowed() = current()

    /** Runs [action] on the worker, unless connection [owner] has been replaced by then. [bytes] counts against the inbound limit. */
    protected fun post(owner: Long = connection, bytes: Int = 0, action: () -> Unit) {
        if(stopped.get() || owner != ANY && owner != generation.get()) return
        if(workBytes.addAndGet(bytes) > MAX_WORK_BYTES || !work.offer(Work(owner, bytes, action))) failure.compareAndSet(null, "QUEUE_BACKLOG")
    }

    /** Connection [owner] ended with [code]; [LiveLink] decides whether another one follows. */
    protected fun lost(owner: Long, code: String) = post(owner) { connectionLost(code) }

    private fun connectionLost(code: String) {
        if(stopped.get() || link is LiveLink.State.Ended) return
        advance(LiveLink.Input.Lost(code, SystemClock.elapsedRealtime()))
    }

    private fun advance(input: LiveLink.Input) {
        val (next, effects) = LiveLink.reduce(link, input)
        link = next
        for(effect in effects) when(effect) {
            is LiveLink.Effect.Reconnecting -> {
                dropConnection()
                emit(LiveAudioEvent.Connection("reconnecting"))
                cue(cuePolicy.connecting(SystemClock.elapsedRealtime()))
            }
            is LiveLink.Effect.Reconnect -> { dropConnection(); openConnection() }
            is LiveLink.Effect.End -> throw AudioFailure(effect.code, "Live Talk did not complete")
        }
    }

    private fun cue(effects: List<LiveConnectCuePolicy.Effect>) {
        phone.cue?.let { sink -> for(effect in effects) runCatching { sink.apply(effect) } }
    }

    private fun openConnection() {
        connected = false
        connection = generation.incrementAndGet()
        if(stopped.get()) return
        val now = SystemClock.elapsedRealtime()
        connectDeadline = LiveLink.attemptDeadline(link, now, connectTimeoutMs)
        emit(LiveAudioEvent.Connection(if(link is LiveLink.State.Reconnecting) "reconnecting" else "connecting"))
        cue(cuePolicy.connecting(now))
        connect()
    }

    private fun dropConnection() {
        connected = false; connectDeadline = 0
        screen.connected(false)
        silence()
        for((id, call) in calls) if(call.retire() && call.delivered) emit(LiveAudioEvent.ToolCancelled(id, "retired"))
        calls.clear(); answered.clear()
        // The next connection is told what was said before. What it makes of that is nobody's request.
        input = null
        hearing = false
        io.dropHeld()
        io.setSpeech(false)
        generation.incrementAndGet()
        disconnect()
    }

    private fun run() {
        var restored = true
        try {
            speech = phone.speech()
            openConnection()
            while(!stopped.get()) {
                failure.get()?.let { throw AudioFailure(it, "Live Talk did not complete") }
                try { step() } catch(error: AudioFailure) {
                    if(link is LiveLink.State.Ended) throw error
                    connectionLost(error.code)
                }
            }
        } catch(_: InterruptedException) {
            if(!stopped.get()) sink.failed("CAPTURE_FAILED")
        } catch(error: Exception) {
            val code = (error as? AudioFailure)?.code ?: "AUDIO_UNAVAILABLE"
            Log.w("AudioLive", "provider=$label failure=$code detail=${error.javaClass.simpleName}")
            cue(cuePolicy.stopped("failed", SystemClock.elapsedRealtime()))
            if(!stopped.get()) {
                sink.live(LiveAudioEvent.Connection("failed"))
                sink.failed(code)
            }
        } finally {
            cue(cuePolicy.stopped(if(finishing.get()) "closed" else "released", SystemClock.elapsedRealtime()))
            stopped.set(true); connected = false
            generation.incrementAndGet()
            disconnect()
            released()
            screen.stop()
            if(::speech.isInitialized) speech.close()
            restored = io.release()
            opening.discard()
            work.clear(); io.clear(); calls.clear(); history.clear(); notes.clear()
            Log.i("AudioLive", "released provider=$label capturedFrames=${io.capturedFrames} uploadedFrames=${io.uploadedFrames} playbackFrames=${io.playbackFrames} restored=$restored")
            if(finishing.get()) sink.completed()
            sink.released(restored)
        }
    }

    /** The call has ended for good; frees what outlives one connection. */
    protected open fun released() {}

    private fun step() {
        work.poll(10, TimeUnit.MILLISECONDS)?.let { item ->
            workBytes.addAndGet(-item.bytes)
            if(item.generation == ANY || item.generation == generation.get()) item.run()
        }
        if(stopped.get()) return
        val now = SystemClock.elapsedRealtime()
        if(!connected) {
            cue(cuePolicy.tick(now) { !opening.waitingForWake && phone.cue?.audible() == true })
            if(LiveLink.expired(connectDeadline, now)) throw AudioFailure("CONNECT_TIMEOUT", "Live Talk did not become ready")
        } else {
            if(hearing) io.capture()
            tick(now)
            for((id, call) in calls) if(call.expire()) {
                if(call.delivered) emit(LiveAudioEvent.ToolCancelled(id, "timeout"))
                finishCall(id, call, TIMED_OUT)
            }
        }
        playSpeech()
        if(connected) io.play()
        if(link is LiveLink.State.Rotating || link is LiveLink.State.Retrying || link is LiveLink.State.Unsettled) advance(LiveLink.Input.Tick(now, quiet(), unheard = awaitsAnswer))
    }

    /** Nobody is talking and nothing is on its way. */
    protected fun quiet() = !io.speaking && io.outputs.isEmpty() && !answering && calls.values.none { it.pending }

    /** The model takes part from now on. Only here does the microphone open, and the first words go out before it. */
    protected fun ready() {
        if(connected) return
        val now = SystemClock.elapsedRealtime()
        if(LiveLink.expired(connectDeadline, now)) throw AudioFailure("CONNECT_TIMEOUT", "Live Talk did not become ready")
        cue(cuePolicy.beforeCapture(now))
        opening.endCapture()
        openMicrophone()
        if(!current()) return
        val readyAt = SystemClock.elapsedRealtime()
        if(LiveLink.expired(connectDeadline, readyAt)) throw AudioFailure("CONNECT_TIMEOUT", "Live Talk did not become ready")
        connected = true; connectDeadline = 0
        advance(LiveLink.Input.Ready(readyAt, owesAnswer))
        io.resumeClock()
        listening(!muted.get())
        if(!opened) { sink.ready(); emit(LiveAudioEvent.Mic(muted.get())); emit(io.duplex.event()) }
        emit(LiveAudioEvent.Connection("connected"))
        cue(cuePolicy.connected())
        introduce()
        screen.connected(true)
        if(opened) return
        opened = true
        val first = opening.take()
        if(first !is LiveOpening.Action.Preroll) return sendText(LiveGreeting.instructions(), from = null)
        if(!captureAllowed()) return
        openingWords()
        io.preroll(first.pcm)
    }

    /**
     * The only way to the microphone, at every ready and whenever a mute ends. A call that connected muted
     * has a route and a player but never recorded; whether it does is asked of the recorder alone.
     */
    private fun openMicrophone() {
        if(io.capturing) io.discardBuffered() else io.start()
        io.resumeClock()
        hearing = io.capturing && !muted.get()
    }

    /** A request was answered to its end, or the user has given it up. */
    protected fun outageOver() = advance(LiveLink.Input.Answered)

    private fun muteChanged() {
        val silent = muted.get()
        hearing = false
        io.dropHeld()
        if(silent) { io.resetVoice(); io.setSpeech(false) } else if(connected) openMicrophone()
        if(connected) listening(!silent)
        emit(LiveAudioEvent.Mic(silent))
    }

    /** The user began to speak: whatever is being said stops. */
    protected fun beginSpeech(): Turn {
        val turn = input?.takeIf { !it.final && !it.ended } ?: newInput()
        interrupt()
        io.setSpeech(true)
        return turn
    }

    /**
     * The user spoke before this connection could listen, so the phone's voice detector never hears it. The words
     * are the user's all the same; what they say from now on is something new.
     */
    protected fun spokenBefore() { newInput().ended = true }

    private fun interrupt() { silence(); answerInterrupted() }

    private fun silence() {
        speech.cancel(); heldBlock = null
        io.stopPlayback("interrupted", null)
    }

    private fun newInput() = Turn("g$connection-input-${++counter}").also { input = it }

    /** The words of [turn] are known. Blank means it was a noise: what the model wanted to do about it is dropped. */
    protected fun heard(turn: Turn, words: String) {
        if(turn.final) return
        turn.final = true
        if(words.isBlank()) {
            calls.values.removeAll { it.turn === turn && !it.delivered }
            if(input === turn) input = null
            return
        }
        lastConfirmedInput = turn.id
        turn.said = remember("user", words)
        emit(LiveAudioEvent.Input(turn.id, words.take(MAX_TEXT), true))
        deliverCalls()
    }

    protected fun partly(turn: Turn, words: String) { if(!turn.final && words.isNotBlank()) emit(LiveAudioEvent.Input(turn.id, words.take(MAX_TEXT), false)) }

    /** The answer to [turn] is over, or something else was sent since: what the model does from now on is not for the user. */
    protected fun releaseInput() { input = null }

    protected fun newReply(from: Turn?) = LiveOutputTurn("g$connection-response-${++counter}", from?.id).also { io.outputs.addLast(it) }

    /** Adds [text] to [reply] and says it. After [last] the reply is complete once it has been played. */
    protected fun say(reply: LiveOutputTurn, text: String, last: Boolean) {
        if(reply.interrupted) return
        if(reply.text.length + text.length > MAX_TEXT) throw AudioFailure("QUEUE_BACKLOG", "The live reply is too long")
        reply.text.append(text)
        if(last && reply.text.isNotBlank()) reply.final = true
        if(reply.text.isNotBlank()) emit(LiveAudioEvent.Output(reply.id, reply.text.toString(), last))
        speech.say(reply.id, text, last)
    }

    protected fun say(text: String, from: Turn?) = say(newReply(from), text, last = true)

    /** Feeds playback a little ahead of the ear, so an interruption has little to take back. */
    private fun playSpeech() {
        while(true) {
            val block = heldBlock ?: speech.poll() ?: return
            heldBlock = null
            block.failure?.let { throw AudioFailure(it, "The phone cannot speak") }
            val reply = io.outputs.firstOrNull { it.id == block.id && !it.interrupted } ?: continue
            if(io.outputs.sumOf { it.pendingBytes } >= SPEECH_AHEAD_BYTES) { heldBlock = block; return }
            if(block.pcm.isNotEmpty()) io.enqueue(reply, block.pcm)
            if(block.last) reply.complete = true
        }
    }

    private fun handle(command: LiveAudioCommand) {
        when(command) {
            is LiveAudioCommand.Text -> {
                interrupt()
                // Notes go first and by themselves: in one message with the user's words they would pass for them.
                releaseInput()
                sendNotes()
                val turn = newInput()
                heard(turn, command.text)
                sendText(command.text, turn)
            }
            is LiveAudioCommand.Result -> {
                val sent = quiet() && command.afterInput == lastConfirmedInput
                if(sent) {
                    sendNotes()
                    sendText("Taku Agent task update. Tell the user briefly, without starting another task:\n" +
                        MossWireProtocol.untrusted("task_result", command.text), from = null)
                }
                emit(LiveAudioEvent.TaskResult(command.offerId, sent))
            }
            else -> Unit
        }
    }

    private fun note(text: String) {
        if(history.any { it.text == text }) return
        remember(CONTEXT_ROLE, text)
        notes.addLast(text)
        while(notes.size > MAX_NOTES) notes.removeFirst()
    }

    /**
     * What happened since the last message, or null when that is nothing or may not be told now. It is due just before
     * something else is sent, as it would prompt an answer alone, and always in a message of its own.
     */
    protected fun takeNotes(): String? {
        if(notes.isEmpty() || privacy.privateReadsBlocked()) return null
        return notes.joinToString("\n") { MossWireProtocol.untrusted("task_progress", it) }.also { notes.clear() }
    }

    /** The conversation so far for a model that does not know it, or null when there is none or it may not be told now. */
    protected fun earlier(limit: Int): String? {
        if(history.isEmpty() || privacy.privateReadsBlocked()) return null
        notes.clear()
        return history.joinToString("\n") { turn ->
            when(turn.role) { "model" -> "You: ${turn.text}"; "user" -> "User: ${turn.text}"; else -> "Task progress: ${turn.text}" }
        }.takeLast(limit)
    }

    /** The phone is locked and the user does not want to hear anything from before on the lock screen. */
    protected val lockedAway get() = privacy.privateReadsBlocked()

    protected fun turns(): List<LiveHistoryTurn> = if(lockedAway) emptyList() else history.toList()

    private fun remember(role: String, text: String): LiveHistoryTurn? {
        if(text.isBlank()) return null
        val turn = LiveHistoryTurn(role, text)
        history.addLast(turn); historyChars += text.length
        while(history.size > 24 || historyChars > MAX_TEXT) historyChars -= history.removeFirst().text.length
        return turn
    }

    /**
     * The model asks Taku Agent for something while it answers [from], or null when it answers no words of the
     * user. A bad call is answered with an error; the call goes on. After [withinMs] nobody waits for the
     * outcome any more; 0 waits as long as the connection lasts.
     */
    protected fun callAgent(id: String, args: JSONObject, from: Turn?, withinMs: Long = 0) {
        if(!acceptCall(id)) return
        val call = MossWireProtocol.basicToolCall(args, textRequired = true) ?: return sendResult(id, "", MossWireProtocol.toolError("Invalid Live tool arguments."))
        val owner = from?.takeUnless { it.final && it.said == null }
        if(owner == null && call.action in MossWireProtocol.USER_ONLY_ACTIONS)
            return sendResult(id, call.action, JSONObject().put("state", "notSent").put("message", "This does not answer a request from the user. Ask the user before acting."))
        val evidence = when { owner == null -> LiveAudioEvent.Tool.NONE; transcribes || owner.said != null -> LiveAudioEvent.Tool.TRANSCRIPT; else -> LiveAudioEvent.Tool.SPEECH }
        calls[id] = Call(owner, call.action, LiveAudioEvent.Tool(id, owner?.id.orEmpty(), call.action, call.text, call.args, evidence),
            if(withinMs == 0L) 0 else SystemClock.elapsedRealtime() + withinMs)
        deliverCalls()
    }

    /** Takes back a call nobody has been told about yet; false when it is too late for that. */
    protected fun withdrawCall(id: String): Boolean = calls[id]?.takeUnless { it.delivered }?.let { calls.remove(id) } != null

    /**
     * The model takes [step] on the screen, going by a picture it was sent under [LiveScreenShare.grant] [seen];
     * [from] as in [callAgent] and [seenAt] as in [LiveAudioEvent.ScreenAction]. Whoever opened the call decides,
     * and answers in time or not at all: after that it is told to stop.
     */
    protected fun callScreen(id: String, step: LiveScreenStep, from: Turn?, seen: Long, seenAt: Long) {
        if(!acceptCall(id)) return
        val refusal = when {
            !request.screenActions -> "This phone cannot be operated or drawn on in this call."
            !screen.visible() -> NOT_SHARED
            screen.grant != seen -> "The screen was not in view all the time since the last picture."
            seenAt <= 0 -> "Nobody can say how old the last picture is."
            else -> null
        }
        if(refusal != null) return sendResult(id, step.action, MossWireProtocol.toolError(refusal))
        val deadline = SystemClock.elapsedRealtime() + SCREEN_ACTION_MS
        val event = LiveAudioEvent.ScreenAction(id, step.action, step.args.toString(), from?.id.orEmpty(), seenAt, deadline)
        calls[id] = Call(from, step.action, event, deadline).also { it.delivered = true }
        // The user can withdraw the screen from another thread since the questions above.
        if(stopped.get() || sink.liveIf(event) { screen.holds(seen) }) return
        calls.remove(id)
        sendResult(id, step.action, MossWireProtocol.toolError(NOT_SHARED))
    }

    private fun acceptCall(id: String): Boolean {
        if(id.isBlank() || calls.containsKey(id)) return false
        if(id.length > MossWireProtocol.CALL_ID_CHARS || calls.values.count { it.pending } >= MossWireProtocol.MAX_PENDING_CALLS) {
            sendResult(id.take(MossWireProtocol.CALL_ID_CHARS), "", MossWireProtocol.toolError("Too many Live tool calls are pending."))
            return false
        }
        return true
    }

    private fun deliverCalls() {
        for(call in calls.values) {
            if(call.delivered || !call.pending) continue
            // A request waits for its words; a wish for silence does not wait for the user to finish.
            if(transcribes && call.turn?.final == false) continue
            if(call.turn != null && call.turn === input && io.speaking && !MossWireProtocol.silentStop(call.action, (call.event as LiveAudioEvent.Tool).args)) continue
            call.delivered = true
            emit(call.event)
        }
    }

    private fun finishCall(id: String, call: Call, result: JSONObject) {
        if(calls[id] !== call) return
        // Kept for a while so that a repeated result is recognised.
        answered.addLast(id)
        while(answered.size > MossWireProtocol.MAX_PENDING_CALLS) calls.remove(answered.removeFirst())
        sendResult(id, call.action, result)
    }

    protected fun emit(event: LiveAudioEvent) {
        if(!stopped.get()) sink.live(event)
    }

    protected companion object {
        /** Work that belongs to the call, not to one connection. */
        const val ANY = -1L
        const val MAX_TEXT = 12_000
        private const val MAX_WORK_BYTES = 1_000_000
        private const val MAX_NOTES = 8
        /** One second of 24 kHz PCM16. */
        private const val SPEECH_AHEAD_BYTES = 48_000
        private const val SCREEN_ACTION_MS = 20_000L
        private const val CONTEXT_ROLE = "context"
        private const val NOT_SHARED = "The screen is not shared right now."
        private val TIMED_OUT = MossWireProtocol.toolError("The phone did not answer in time.")
    }
}
