// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * MOSS-Live full-duplex driver. One lease and one worker own capture, playback and the provider
 * conversation. Barge-in is server driven: local voice activity never stops playback; the provider's
 * `response.audio.stop` does, and the driver answers with `playback.stopped`. Every chunk and turn
 * that actually played is acknowledged so the provider's context matches what the user heard.
 */
internal class MossLiveDriver(private val context: Context, request: AudioRequest,
    /** The engine-wide client (see [LiveConnectHttp.sharedClient]); this driver never shuts it down. */
    private val client: OkHttpClient = LiveConnectHttp.sharedClient(),
    /** Dialing pulse and connected haptic while connecting (see [LiveConnectCuePolicy]); none in host tests by default. */
    private val cueSink: LiveConnectCuePolicy.Sink? = null,
    /** The user's `live.allowLockedReads` audio setting: task status and history may be read to the model while locked. */
    private val allowLockedRead: () -> Boolean = { false },
    /**
     * Android's assistant screenshots switch (`assist_screenshot_enabled`): while it is off the screen is
     * never shared. A share it finds on is stopped, not masked, and does not come back by itself.
     */
    private val screenshotsAllowed: () -> Boolean = { true },
    /** Why the app in front must not be streamed now (see [LiveScreenPolicy]), or null; checked with the lock. */
    private val screenMask: () -> String? = { null }) : AudioDriver {
    private sealed interface Work {
        data class Open(val generation: Long, val socket: WebSocket) : Work
        data class Message(val generation: Long, val json: String) : Work
        data class Binary(val generation: Long, val bytes: ByteArray) : Work
        data class Command(val generation: Long, val command: LiveAudioCommand, val videoRevision: Long = 0L) : Work
        data object MuteChanged : Work
        class Video(val generation: Long, val capture: Long, val source: String, val monotonicUs: Long, val keyFrame: Boolean, val data: ByteArray) : Work
        data class VideoStarted(val generation: Long, val capture: Long, val source: String) : Work
        data class VideoMasked(val generation: Long, val capture: Long, val source: String, val masked: Boolean, val reason: String) : Work
        data class VideoStopped(val generation: Long, val capture: Long, val source: String, val reason: String) : Work
        /** The screen turned off or the keyguard changed: re-check screen-share masking now. */
        data object PrivacyChanged : Work
    }
    private enum class Handshake { Attaching, Mode, Configuring, Updating, Ready }
    private data class InputTurn(val id: String, val text: StringBuilder = StringBuilder(), var final: Boolean = false,
        val startedAt: Long = SystemClock.elapsedRealtime(), var submitted: Boolean = false, var responseRun: String? = null)
    private data class ToolCall(val id: String, val itemId: String, val action: String, val text: String, val args: String,
        val result: AtomicReference<String?> = AtomicReference(null), var delivered: Boolean = false, var sent: Boolean = false,
        var privacyBlocked: Boolean = false,
        /**
         * When a `taku_agent_submit` (async_effect) call arrived, or 0 for a synchronous call. Its result
         * comes when the task ends, so it never counts as an unanswered call that holds off a rotation;
         * it is dropped once the provider's 120 s wait runs out.
         */
        val asyncSince: Long = 0L,
        /** When an async call's result went out (elapsed realtime); it then waits for the provider's confirmation. */
        var sentAt: Long = 0L) {
        val async: Boolean get() = asyncSince != 0L
        val awaited: Boolean get() = result.get() == null && !async
    }
    private class MossTurn(id: String, inputId: String?, val runId: String, val turnId: String) : LiveOutputTurn(id, inputId) {
        var played = false
        var stopReported = false
        /** Stopped or finished playing: kept in [retired] so late provider events never revive it. */
        var retired = false
        /** The reply is in the confirmed history; a later final transcript must not add it again. */
        var remembered = false
    }

    private val stopped = AtomicBoolean()
    private val finishing = AtomicBoolean()
    private val muted = AtomicBoolean(request.muted)
    private val generation = AtomicLong()
    /** Bumped on every mute or unmute, so queued MuteChanged items apply each change once. */
    private val pauseEpoch = AtomicLong()
    /** Worker only: the [pauseEpoch] the last handled MuteChanged applied. */
    private var mutesApplied = 0L
    private val failure = AtomicReference<String?>()
    /** A socket of connection generation `first` reported a retryable loss (`second`); the worker feeds it to [link]. */
    private val lost = AtomicReference<Pair<Long, String>?>()
    /** Provider connection state; see [LiveLink]. Worker only. */
    private var link: LiveLink.State = LiveLink.initial(request.muted)
    private val incomingBytes = AtomicInteger()
    private val work = ArrayBlockingQueue<Work>(256)
    private val calls = ConcurrentHashMap<String, ToolCall>()
    /** Every call id this connection has seen; `response.done` repeats calls that may already be answered. */
    private val seenCalls = LinkedHashSet<String>()
    /** The connect attempt in progress (openConnection until ready or failure), or null once connected. */
    private var timing: ConnectTimingTracker? = null
    /** The last completed connect, completed later by the first shared video keyframe. */
    private var connectedTiming: ConnectTimingTracker? = null
    private val backpressure = MossBackpressure()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var credential: EngineConfig.Control? = null
    /** Written only by the worker; read by [live] to reject commands before the provider is ready. */
    @Volatile private var connected = false
    private var io: LiveAudioIo? = null
    private var outputRate = 48000
    private var worker: Thread? = null
    private lateinit var sink: AudioDriver.Sink
    private var announced = false
    private var handshake = Handshake.Attaching
    /** Provider session kept across mute, reconnect and network loss so the conversation resumes. */
    private var providerSession: String? = null
    private var attachRequested: String? = null
    private var connectionGeneration = 0L
    private var connectDeadline = 0L
    private var inputCounter = 0L
    private var input: InputTurn? = null
    private var output: MossTurn? = null
    private val turns = HashMap<String, MossTurn>()
    /**
     * Turns of this connection that were stopped or finished playing, newest last and bounded by
     * [RETIRED_TURNS_MAX]. Late audio, audio contexts or transcripts for them find the same object, so
     * a stopped reply is never queued again and a played reply's final transcript is recorded once.
     */
    private val retired = LinkedHashMap<String, MossTurn>()
    private var audioContext: PlaybackChunkAck? = null
    private val history = ArrayDeque<LiveHistoryTurn>(request.history)
    private var historyChars = request.history.sumOf { it.text.length }
    /** Codec the provider negotiated for this connection, or null for audio only. */
    @Volatile private var videoCodec: String? = null
    // Odd revisions revoke sharing immediately; only a later explicit enable can clear one.
    private val videoRevision = java.util.concurrent.atomic.AtomicLong()
    private val videoSendLock = Any()
    private fun videoOff() = videoRevision.get() % 2L != 0L
    /** The source the user asked for; it stays wanted while privacy masking withholds it. */
    @Volatile private var videoWanted = "none"
    /** The source chosen earlier in this conversation, restored on a replacement connection; null applies the default. */
    private val initialVideo = request.video?.takeIf { it in MossWireProtocol.VIDEO_SOURCES }
    private var initialVideoApplied = false
    private var videoSending = false
    /** A capture was asked to start and has not reported started yet; only then is a `started` callback accepted. */
    private var videoStarting = false
    /** Token of the capture instance [startVideo] last started; 0 once stopped. Callbacks of any other instance are stale. */
    private var videoCapture = 0L
    private var videoCaptureSeq = 0L
    private var videoMasked = false
    private var videoProtectedMasked = false
    private var awaitingKey = true
    private var privacyCheckedAt = 0L
    /** The reason the share is masked now (lock, protected app), so a change of reason is reported. */
    private var maskedReason: String? = null
    private var handshakeSentAt = 0L
    private var lastPingSentAt = 0L
    private val pings = MossPingClock()
    private var lastRttMs: Int? = null
    /** Maps encoder timestamps onto the 16 kHz microphone sample clock the provider aligns video with. */
    @Volatile private var clockSamples = 0L
    @Volatile private var clockUs = 0L
    @Volatile private var videoCreated = false
    private val video by lazy { videoCreated = true; LiveVideoIo(context, object : LiveVideoIo.Listener {
        override fun started(capture: Long, source: String) { work.offer(Work.VideoStarted(generation.get(), capture, source)) }
        override fun frame(capture: Long, source: String, monotonicUs: Long, keyFrame: Boolean, data: ByteArray) {
            // A full queue drops the frame; video never fails the voice session.
            work.offer(Work.Video(generation.get(), capture, source, monotonicUs, keyFrame, data))
        }
        override fun masked(capture: Long, source: String, masked: Boolean, reason: String) {
            work.offer(Work.VideoMasked(generation.get(), capture, source, masked, reason))
        }
        override fun stopped(capture: Long, source: String, reason: String) { work.offer(Work.VideoStopped(generation.get(), capture, source, reason)) }
    }) }
    /** Video paused by a reconnect (not by privacy masking); resumes once connected again. */
    private var videoReconnecting = false
    private var asyncCheckedAt = 0L
    /** The last confirmed user input; a call of its own response run still belongs to it after the reply ended. */
    private var lastFinalInput: InputTurn? = null
    // A resumed provider session may still hold previously sent screen or tool data.
    private var sentUntrustedContext = false
    /** Worker only. */
    private val cuePolicy = LiveConnectCuePolicy()
    /** A "Hey Taku" call's first words, or the one-time greeting (claimed at open, used at the first ready). */
    private val opening = LiveOpening.of(request, SystemClock.elapsedRealtime())
    private val keyguard by lazy { context.getSystemService(android.app.KeyguardManager::class.java) }
    private val power by lazy { context.getSystemService(android.os.PowerManager::class.java) }
    /**
     * Screen off/on and unlock broadcasts and keyguard changes: masking starts the moment the phone
     * locks or the screen goes dark, not at the next periodic check. Frames are also checked one by one.
     */
    private val privacyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) { privacyChanged() }
    }
    private val keyguardListener = android.app.KeyguardManager.KeyguardLockedStateListener { privacyChanged() }
    private var privacyWatched = false
    private var keyguardWatched = false

    private val listener = object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) = this@MossLiveDriver.emit(event)
        override fun level(level: Float, frames: Int) = sink.level(level, frames)
        override fun uploadBacklog() = socket?.queueSize() ?: 0L
        override fun upload(bytes: ByteArray, count: Int): Boolean {
            if(!connected) return false
            val sent = sendBinary(MossWireProtocol.encodeAudio(bytes, count))
            if(sent) { clockSamples = (io?.uploadedFrames ?: 0L) + count / 2; clockUs = System.nanoTime() / 1000 }
            return sent
        }
        /** The provider decides barge-in; local detection only drives levels and UI hints. */
        override fun localSpeechStarted() = Unit
        override fun localSpeechMayEnd(): Boolean = false
        override fun speechChanged(active: Boolean) { if(!active) deliverTools() }
        override fun remember(turn: LiveOutputTurn) = rememberReply(turn)
        override fun chunkPlayed(ack: PlaybackChunkAck) {
            if(ack.runId.isNotBlank() && ack.turnId.isNotBlank() && ack.chunkId.isNotBlank())
                send(MossWireProtocol.playbackChunkCompleted(ack))
        }
        override fun turnPlayed(turn: LiveOutputTurn) {
            val moss = turn as? MossTurn ?: return
            moss.played = true
            if(moss.runId.isNotBlank() && moss.turnId.isNotBlank()) send(MossWireProtocol.playbackCompleted(moss.runId, moss.turnId))
            retire(moss)
        }
    }

    override fun start(sink: AudioDriver.Sink) {
        this.sink = sink
        watchPrivacy()
        worker = Thread({ run() }, "audio-moss-live").also { it.start() }
    }

    private fun privacyChanged() { if(!stopped.get()) work.offer(Work.PrivacyChanged) }

    private fun watchPrivacy() {
        privacyWatched = runCatching {
            context.registerReceiver(privacyReceiver, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF).apply {
                addAction(android.content.Intent.ACTION_SCREEN_ON); addAction(android.content.Intent.ACTION_USER_PRESENT)
            }, android.content.Context.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        // Needs SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE; without it the broadcasts, the per-frame check and the periodic check still mask.
        keyguardWatched = runCatching { keyguard.addKeyguardLockedStateListener(Runnable::run, keyguardListener) }.isSuccess
    }

    private fun unwatchPrivacy() {
        if(privacyWatched) { privacyWatched = false; runCatching { context.unregisterReceiver(privacyReceiver) } }
        if(keyguardWatched) { keyguardWatched = false; runCatching { keyguard.removeKeyguardLockedStateListener(keyguardListener) } }
    }

    override fun live(command: LiveAudioCommand) {
        if(stopped.get()) throw AudioFailure("INPUT_CLOSED", "The live session has closed")
        if(command is LiveAudioCommand.Mute) {
            if(muted.getAndSet(command.muted) == command.muted) return
            // A mute before the first ready drops the wake capture now: the wake microphone closes, and
            // nothing recorded while muted is ever sent. The call greets once unmuted.
            if(command.muted) opening.cancel()
            pauseEpoch.incrementAndGet()
            generation.incrementAndGet()
            socket?.cancel()
            io?.stopNow()
            offer(Work.MuteChanged)
            return
        }
        val revision = videoRevision.get()
        if(command is LiveAudioCommand.SetVideo && command.source == "none") {
            // Off takes effect here, in every state (connecting, reconnecting, a rotation, a start in
            // flight): the revision revokes every earlier enable, capture and encoding stop now, and no
            // frame is sent after this returns. The worker then tells the provider once connected.
            synchronized(videoSendLock) {
                videoRevision.updateAndGet { if(it % 2L == 0L) it + 1 else it + 2 }
                screenShared = false
                if(videoCreated) video.stop()
            }
            return
        }
        if(muted.get()) throw AudioFailure("MIC_MUTED", "Resume Live Talk before sending input")
        if(!connected) throw AudioFailure("LIVE_CONNECTING", "Wait for Live Talk to connect")
        if(command is LiveAudioCommand.SetVideo && command.source != "none") {
            if(videoCodec == null) throw AudioFailure("VIDEO_UNSUPPORTED", "The provider did not accept a video stream for this connection")
            if(deviceLocked()) throw AudioFailure("DEVICE_LOCKED", "Unlock the device before sharing the screen")
        }
        if(command is LiveAudioCommand.ToolResult) {
            val call = calls[command.callId] ?: throw AudioFailure("SESSION_CHANGED", "The provider tool call is no longer active")
            val accepted = MossWireProtocol.acceptToolResult(call.result, command.result) ?: return
            offer(Work.Command(generation.get(), LiveAudioCommand.ToolResult(command.callId, accepted)))
            MossWireProtocol.checkToolResult(command.result)
            return
        }
        offer(Work.Command(generation.get(), command, videoRevision = revision))
    }

    override fun finish() { finishing.set(true); close() }
    override fun close() {
        if(!stopped.compareAndSet(false, true)) return
        generation.incrementAndGet()
        credential?.close()
        socket?.cancel()
        io?.stopNow()
        worker?.interrupt()
    }

    private fun captureAllowed(): Boolean = !muted.get() && !stopped.get() && connectionGeneration == generation.get()

    private fun offer(item: Work) {
        if(!work.offer(item)) failure.compareAndSet(null, "QUEUE_BACKLOG")
    }

    private fun run() {
        var restored = true
        try {
            if(muted.get()) {
                announced = true
                sink.ready()
                sink.live(LiveAudioEvent.Mic(true))
            } else openConnection()
            while(!stopped.get()) {
                failure.get()?.let { throw AudioFailure(it, "Live Talk did not complete") }
                iterate()
            }
        } catch(_: InterruptedException) {
            if(!stopped.get()) sink.failed("CAPTURE_FAILED")
        } catch(error: Exception) {
            val code = (error as? AudioFailure)?.code ?: "AUDIO_UNAVAILABLE"
            Log.w("AudioLive", "provider=moss-live failure=$code detail=${if(error is AudioFailure) error.message else error.javaClass.simpleName}")
            cue(cuePolicy.stopped("failed", SystemClock.elapsedRealtime()))
            if(!stopped.get()) {
                connectFailed(code)
                sink.failed(code)
            }
        } finally {
            cue(cuePolicy.stopped(if(finishing.get()) "closed" else "released", SystemClock.elapsedRealtime()))
            stopped.set(true)
            connected = false
            generation.incrementAndGet()
            credential?.close()
            socket?.close(1000, null); socket?.cancel(); socket = null
            opening.discard()
            io?.let { restored = it.release() && restored; it.clear() }
            if(videoCreated) video.release()
            unwatchPrivacy()
            screenShared = false
            work.clear(); calls.clear(); history.clear(); turns.clear(); retired.clear()
            // The HTTP client is shared by the engine: its pool and TLS sessions outlive this lease.
            Log.i("AudioLive", "released provider=moss-live monotonicMs=${SystemClock.elapsedRealtime()} capturedFrames=${io?.capturedFrames ?: 0} uploadedFrames=${io?.uploadedFrames ?: 0} playbackFrames=${io?.playbackFrames ?: 0} restored=$restored")
            if(finishing.get()) sink.completed()
            sink.released(restored)
        }
    }

    /** One worker turn. A lost connection is retried inside the driver; anything else, or a retry that ran out, ends the session. */
    private fun iterate() {
        try { step() } catch(error: AudioFailure) {
            if(error.code !in LiveLink.TRANSIENT || stopped.get() || link is LiveLink.State.Ended) throw error
            connectionLost(error.code)
        }
    }

    private fun step() {
        lost.getAndSet(null)?.let { (owner, code) -> if(owner == connectionGeneration) connectionLost(code) }
        val item = work.poll(10, TimeUnit.MILLISECONDS)
        val timer = StepTimer()
        if(videoOff() && (videoWanted != "none" || videoReconnecting)) {
            videoReconnecting = false
            stopVideo("")
        }
        if(item != null) { handle(item); timer.mark(item.javaClass.simpleName) }
        if(stopped.get()) return
        if(!connected) connectingTurn()
        if(!connected && connectDeadline != 0L && SystemClock.elapsedRealtime() >= connectDeadline)
            throw AudioFailure("CONNECT_TIMEOUT", "Live Talk did not become ready")
        if(connected && !muted.get() && connectionGeneration == generation.get()) {
            io?.capture(); timer.mark("capture")
            io?.play(); timer.mark("play")
            val now = SystemClock.elapsedRealtime()
            if(now - privacyCheckedAt >= PRIVACY_CHECK_MS) { privacyCheckedAt = now; checkPrivacy(); timer.mark("privacy") }
            if(now - lastPingSentAt >= PING_INTERVAL_MS) {
                lastPingSentAt = now
                if(runCatching { send(MossWireProtocol.ping(now)) }.getOrDefault(false)) pings.sent(now)
                timer.mark("ping")
            }
        }
        val now = SystemClock.elapsedRealtime()
        if(link is LiveLink.State.Rotating || link is LiveLink.State.Retrying) { link(LiveLink.Input.Tick(now, quietForReconnect())); timer.mark("link") }
        if(connected && !muted.get() && now - asyncCheckedAt >= ASYNC_CHECK_MS) { asyncCheckedAt = now; expireAsyncCalls(now); timer.mark("async") }
        timer.report()
    }

    /**
     * Names what made one worker turn slow enough to starve microphone reads (the capture clock allows
     * 250 ms), so a field log shows the blocking step next to the `captureGap` it caused.
     */
    private class StepTimer {
        private val started = SystemClock.elapsedRealtime()
        private var at = started
        private var slowest: String? = null
        private var slowestMs = 0L

        fun mark(phase: String) {
            val now = SystemClock.elapsedRealtime()
            if(now - at > slowestMs) { slowestMs = now - at; slowest = phase }
            at = now
        }

        fun report() {
            val total = SystemClock.elapsedRealtime() - started
            if(total > SLOW_STEP_MS) Log.w("AudioLive", "provider=moss-live slowStep ms=$total phase=$slowest phaseMs=$slowestMs")
        }
    }

    /** Feeds [input] to the connection state machine and carries out what it decides. */
    private fun link(input: LiveLink.Input) {
        val (next, effects) = LiveLink.reduce(link, input)
        if(next != link) Log.i("AudioLive", "provider=moss-live link=$next")
        link = next
        for(effect in effects) when(effect) {
            is LiveLink.Effect.Reconnecting -> {
                dropConnection()
                if(!stopped.get()) {
                    sink.live(LiveAudioEvent.Connection("reconnecting", lastRttMs))
                    cue(cuePolicy.connecting(SystemClock.elapsedRealtime()))
                }
            }
            is LiveLink.Effect.Reconnect -> { dropConnection(); openConnection() }
            is LiveLink.Effect.End -> throw AudioFailure(effect.code, "Live Talk could not stay connected")
        }
    }

    private fun connectionLost(code: String) {
        Log.w("AudioLive", "provider=moss-live connectionLost code=$code link=$link")
        link(LiveLink.Input.Lost(code, SystemClock.elapsedRealtime()))
    }

    /** Nobody is speaking or being answered: a provider rotation can switch connections unnoticed. */
    private fun quietForReconnect(): Boolean {
        val audio = io ?: return true
        return !audio.speaking && output == null && audio.outputs.isEmpty() &&
            input.let { it == null || it.final || it.text.isEmpty() } && calls.values.none { it.awaited }
    }

    /**
     * Retires the current provider connection while the audio route, the echo canceller and the
     * foreground service stay up. What belonged to that connection (unanswered calls, an unfinished
     * turn, playback) is dropped; the provider session and the confirmed history stay so the next
     * connection resumes the conversation. Video pauses and resumes once connected again.
     */
    private fun dropConnection() {
        val wasConnected = connected
        connected = false; connectDeadline = 0
        // Not connected, so this sends nothing; Live Talk still learns the video paused.
        if(videoSending || videoStarting) { stopVideo("RECONNECTING", masked = true); videoReconnecting = true }
        // Retire the connection before anything that could reach it: from here send()/sendBinary()
        // return false instead of throwing, so playback ACKs below can never cut this cleanup short,
        // and the old socket's own failure callback is ignored.
        generation.incrementAndGet()
        // Calls next: ending speech below delivers held calls, and none may go to a retiring connection.
        calls.clear(); seenCalls.clear(); input = null; lastFinalInput = null
        if(wasConnected) io?.let { audio -> audio.stopPlayback("interrupted", output); audio.setSpeech(false) }
        output = null; audioContext = null; turns.clear(); retired.clear()
        handshake = Handshake.Attaching
        backpressure.resetVideo()
        socket?.cancel(); socket = null
    }

    /** [resumeRejected] reopens inside the same connect attempt after the provider refused the saved session. */
    private fun openConnection(resumeRejected: Boolean = false) {
        if(stopped.get() || muted.get()) return
        backpressure.resetVideo()
        pings.reset()
        connected = false
        handshake = Handshake.Attaching
        connectionGeneration = generation.incrementAndGet()
        val current = connectionGeneration
        // A reconnect inside an outage never outlives the outage's budget (see [LiveLink.attemptDeadline]).
        connectDeadline = LiveLink.attemptDeadline(link, SystemClock.elapsedRealtime(), CONNECT_TIMEOUT_MS)
        val tracker = timing?.takeIf { resumeRejected }?.retry() ?: ConnectTimingTracker().also { it.mark("start") }
        timing = tracker
        if(!stopped.get()) {
            sink.live(LiveAudioEvent.Connection(if(link is LiveLink.State.Reconnecting) "reconnecting" else "connecting"))
            cue(cuePolicy.connecting(SystemClock.elapsedRealtime()))
        }
        val operation = EngineConfig.Control(JSONObject().put("op", "mossCredential"))
        credential = operation
        tracker.mark("credentialStart")
        val key = try { awaitCredential(operation, current) } finally { credential = null }
        if(key == null) return
        tracker.mark("credentialEnd")
        if(stopped.get() || current != generation.get()) return
        // The tag routes this call's DNS/TCP/TLS/upgrade events to this attempt's tracker only.
        val request = Request.Builder().url(MossWireProtocol.ENDPOINT).header("Authorization", "Bearer $key")
            .tag(ConnectTimingTracker::class.java, tracker).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if(stopped.get() || current != generation.get()) webSocket.cancel()
                else offer(Work.Open(current, webSocket))
            }
            override fun onMessage(webSocket: WebSocket, text: String) = receive(current, text.length) { Work.Message(current, text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive(current, bytes.size) { Work.Binary(current, bytes.toByteArray()) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code ?: 0
                val body = LiveConnectHttp.failureBody(response)
                val code = MossWireProtocol.classifyHttpError(status, body)
                Log.w("AudioLive", "provider=moss-live wsFailure http=$status code=$code err=${t.javaClass.simpleName}")
                socketEnded(current, code)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                socketEnded(current, when(code) { 1008 -> "PROVIDER_REJECTED"; 1013 -> "PROVIDER_RATE_LIMITED"; else -> "NETWORK_FAILED" })
            }
        })
        // OkHttp runs DNS/TCP/TLS/upgrade on its dispatcher; this worker is idle until the socket opens,
        // so it prepares the audio route meanwhile; a rejected-resume reconnect reuses what is already prepared.
        if(!muted.get() && io == null && !stopped.get() && current == generation.get()) {
            val audio = LiveAudioIo(context, failure, stopped, ::captureAllowed, listener, outputRate).also { io = it }
            prepareAudio(audio, tracker)
            tracker.put("audioParallel", true)
        }
    }

    /**
     * Reads the provider credential on its own thread: the broker may take seconds (5 s socket timeout),
     * and meanwhile the worker keeps the dialing rhythm going.
     * Returns null when the attempt was superseded (close, mute, a newer connection). Every way out
     * closes [operation], so a read still pending ends with it. A broker failure is rethrown as is.
     */
    private fun awaitCredential(operation: EngineConfig.Control, current: Long): String? {
        val result = java.util.concurrent.CompletableFuture<String>()
        Thread({
            try { result.complete(operation.use { it.execute().getString("key") }) } catch(error: Throwable) { result.completeExceptionally(error) }
        }, "audio-moss-credential").also { it.isDaemon = true }.start()
        try {
            while(true) {
                if(stopped.get() || current != generation.get()) return null
                // The connect deadline covers the credential read too, so a slow broker cannot stretch a retry budget.
                if(connectDeadline != 0L && SystemClock.elapsedRealtime() >= connectDeadline)
                    throw AudioFailure("CONNECT_TIMEOUT", "Live Talk did not become ready")
                try { return result.get(CREDENTIAL_POLL_MS, TimeUnit.MILLISECONDS) }
                catch(_: java.util.concurrent.TimeoutException) { connectingTurn() }
                catch(error: java.util.concurrent.ExecutionException) {
                    if(stopped.get() || current != generation.get()) return null
                    throw error.cause ?: error
                }
            }
        } finally {
            // Also when connectingTurn() failed or the worker was interrupted.
            operation.close()
        }
    }

    /** Called on the OkHttp thread: a retryable loss goes to the worker's state machine, the rest ends the session. */
    private fun socketEnded(owner: Long, code: String) {
        if(stopped.get() || owner != generation.get()) return
        if(code in LiveLink.TRANSIENT) lost.compareAndSet(null, owner to code) else failure.compareAndSet(null, code)
    }

    private fun prepareAudio(audio: LiveAudioIo, tracker: ConnectTimingTracker?) {
        val began = SystemClock.elapsedRealtime()
        audio.prepare()
        tracker?.put("audioPrepareMs", SystemClock.elapsedRealtime() - began)
        audio.routeMs?.let { tracker?.put("routeMs", it) }
        audio.recordAecMs?.let { tracker?.put("recordAecMs", it) }
        audio.trackMs?.let { tracker?.put("trackMs", it) }
    }

    /** Publishes a failed connect's breakdown (status keeps it after Closed) and logs it once. */
    private fun connectFailed(code: String) {
        val tracker = timing ?: return
        timing = null
        tracker.put("ok", false); tracker.put("failure", code); tracker.mark("failed")
        Log.i("AudioLive", "connectTiming provider=moss-live ${tracker.line()}")
        sink.live(LiveAudioEvent.Connection("failed", lastRttMs, timings = tracker.snapshot()))
    }

    private fun receive(current: Long, size: Int, item: () -> Work) {
        if(stopped.get() || current != generation.get()) return
        if(size > 1_048_576 || incomingBytes.addAndGet(size) > 1_048_576) {
            failure.compareAndSet(null, "QUEUE_BACKLOG")
            return
        }
        if(!work.offer(item())) {
            incomingBytes.addAndGet(-size)
            failure.compareAndSet(null, "QUEUE_BACKLOG")
        }
    }

    private fun handle(item: Work) {
        when(item) {
            is Work.Open -> if(item.generation == generation.get()) {
                socket = item.socket
                attachRequested = providerSession
                handshakeSentAt = SystemClock.elapsedRealtime()
                timing?.mark("attachSent", handshakeSentAt)
                if(!stopped.get()) sink.live(LiveAudioEvent.Connection("handshaking"))
                send(MossWireProtocol.attachSession(providerSession))
            }
            is Work.Message -> {
                incomingBytes.addAndGet(-item.json.length)
                if(item.generation == generation.get()) handleEvent(MossWireProtocol.parse(item.json))
            }
            is Work.Binary -> {
                incomingBytes.addAndGet(-item.bytes.size)
                if(item.generation == generation.get()) handleAudio(item.bytes)
            }
            is Work.Command -> if(item.generation == generation.get()) {
                if(item.command is LiveAudioCommand.SetVideo) {
                    val revision = item.videoRevision
                    if(!videoRevision.compareAndSet(revision, if(revision % 2L == 0L) revision else revision + 1)) return
                }
                handleCommand(item.command)
            }
            // Every capture callback must come from the instance startVideo() last started; a stopped or
            // replaced instance (same source, same connection) is stale and changes nothing.
            is Work.Video -> if(item.generation == generation.get() && item.capture == videoCapture) sendVideo(item)
            // Only the start still wanted counts: a reconnect, masking or a switch that stopped it
            // meanwhile turns a late `started` into nothing.
            is Work.VideoStarted -> if(item.generation == generation.get() && item.capture == videoCapture && !videoOff() && videoStarting && item.source == videoWanted && !videoMasked &&
                connected) {
                videoStarting = false
                videoSending = true
                videoProtectedMasked = false
                synchronized(videoSendLock) { screenShared = !videoOff() }
                awaitingKey = true
                send(MossWireProtocol.videoState(item.source, true))
                video.requestKeyframe()
                emit(LiveAudioEvent.Video(item.source, true, masked = false, reason = "", phase = "active"))
                Log.i("AudioLive", "provider=moss-live videoActive source=${item.source}")
            }
            is Work.VideoMasked -> if(item.generation == generation.get() && item.capture == videoCapture && !videoOff() && item.source == videoWanted && videoSending) {
                videoProtectedMasked = item.masked
                synchronized(videoSendLock) { screenShared = !videoOff() && !item.masked }
                if(item.masked) {
                    runCatching { send(MossWireProtocol.videoState(item.source, false)) }
                    emit(LiveAudioEvent.Video(item.source, false, masked = true, reason = item.reason, phase = "masked"))
                } else {
                    runCatching { send(MossWireProtocol.videoState(item.source, true)) }
                    awaitingKey = true
                    video.requestKeyframe()
                    emit(LiveAudioEvent.Video(item.source, true, masked = false, reason = "", phase = "active"))
                }
            }
            is Work.VideoStopped -> if(item.generation == generation.get() && item.capture == videoCapture && item.source == videoWanted) {
                stopVideo(item.reason)
            }
            Work.PrivacyChanged -> if(connected && !muted.get()) { privacyCheckedAt = SystemClock.elapsedRealtime(); checkPrivacy() }
            Work.MuteChanged -> {
                // Epoch first, then the flag: live() sets the flag before bumping the epoch. A pause and a
                // resume both queued before this runs are applied here together; the second item finds
                // nothing new and must not tear down the connection this one opens.
                val epoch = pauseEpoch.get()
                if(epoch == mutesApplied) return
                mutesApplied = epoch
                cue(cuePolicy.idle("muted", SystemClock.elapsedRealtime()))
                videoReconnecting = false; lastFinalInput = null; backpressure.resetVideo()
                stopVideo("MIC_MUTED")
                connected = false; connectDeadline = 0
                socket?.close(1000, null); socket?.cancel(); socket = null
                io?.let { audio ->
                    audio.stopPlayback("interrupted", output)
                    audio.setSpeech(false)
                    if(!audio.release()) throw AudioFailure("RESTORE_FAILED", "Live audio route could not be restored")
                    audio.clear()
                }
                io = null
                input = null; output = null; audioContext = null; turns.clear(); retired.clear(); calls.clear(); seenCalls.clear()
                // Every handled change revoked the connection: the link always passes through Paused, so
                // retry, rotation and outage budget of the old connection never carry into the new one.
                link(LiveLink.Input.Mute)
                if(!muted.get()) link(LiveLink.Input.Unmute)
                if(muted.get()) {
                    if(!announced) { announced = true; sink.ready() }
                    sink.live(LiveAudioEvent.Mic(true))
                } else openConnection()
            }
        }
    }

    private fun handleEvent(event: MossWireProtocol.Event) {
        when(event) {
            is MossWireProtocol.Event.SessionAttached -> {
                if(handshake != Handshake.Attaching) return
                if(handshakeSentAt > 0L) lastRttMs = (SystemClock.elapsedRealtime() - handshakeSentAt).coerceIn(1L, 60_000L).toInt()
                timing?.mark("attached")
                // A rejected resume yields a fresh session: replay the confirmed conversation as context.
                val resumed = attachRequested != null && event.sessionId == attachRequested
                providerSession = event.sessionId
                handshake = Handshake.Mode
                send(MossWireProtocol.mediaMode())
                handshake = Handshake.Configuring
                timing?.mark("configureSent")
                send(MossWireProtocol.mediaConfigure(48000))
                if(resumed) Log.i("AudioLive", "provider=moss-live resumed session")
            }
            is MossWireProtocol.Event.MediaConfigured -> {
                if(handshake != Handshake.Configuring) return
                if(event.error != null) throw AudioFailure("PROVIDER_REJECTED", "Live provider rejected the audio format")
                outputRate = event.outputSampleRate
                videoCodec = event.videoCodec
                timing?.mark("configured")
                Log.i("AudioLive", "provider=moss-live mediaConfigured rate=$outputRate codec=${videoCodec ?: "none"} playback=${event.playback.ifBlank { "none" }}")
                handshake = Handshake.Updating
                timing?.mark("updateSent")
                send(MossWireProtocol.sessionUpdate(if (privateReadsBlocked()) emptyList() else history.toList()))
            }
            is MossWireProtocol.Event.SessionUpdated -> {
                if(handshake != Handshake.Updating) return
                if(event.error != null) throw AudioFailure("PROVIDER_REJECTED", "Live provider rejected the session")
                timing?.mark("updated")
                handshake = Handshake.Ready
                ready()
            }
            is MossWireProtocol.Event.Failure -> {
                if(handshake == Handshake.Attaching && attachRequested != null) {
                    // The saved provider session cannot be resumed; open a fresh one that replays the
                    // confirmed conversation in its instructions.
                    // Provider codes and messages are remote text: only the local classification is logged.
                    Log.i("AudioLive", "provider=moss-live resume rejected mapped=${MossWireProtocol.classifyServerError(event.code, event.type)}")
                    providerSession = null; attachRequested = null
                    socket?.cancel(); socket = null
                    openConnection(resumeRejected = true)
                    return
                }
                if(event.code in RECOVERABLE || (connected && event.code in RECOVERABLE_ACTIVE)) {
                    // Provider messages may quote request content; only the code is logged.
                    Log.w("AudioLive", "provider=moss-live recoverable error code=${event.code}")
                    // A reply cut at the 2 s commentary ceiling ends that turn only, never the conversation.
                    if(event.code == "playback_timeout") output?.let { stopTurn(it.runId, it.turnId) }
                    return
                }
                val mapped = MossWireProtocol.classifyServerError(event.code, event.type)
                Log.w("AudioLive", "provider=moss-live serverError mapped=$mapped")
                // Provider messages may quote request content: the failure (logged by run()) carries only a local message.
                throw AudioFailure(mapped, "Live provider rejected the session")
            }
            is MossWireProtocol.Event.Pong -> pings.received(event.clientTimestamp, SystemClock.elapsedRealtime())?.let { rtt ->
                lastRttMs = rtt
                emitConnection("connected")
            }
            is MossWireProtocol.Event.Closing -> {
                Log.i("AudioLive", "provider=moss-live closing reconnect=${event.reconnect}")
                // The provider retires connections (about every 60 min): switch at the next quiet moment.
                link(LiveLink.Input.ProviderClosing(event.reconnect, SystemClock.elapsedRealtime()))
            }
            else -> if(connected && !muted.get()) conversation(event)
        }
    }

    private fun emitConnection(phase: String, timings: Map<String, Any?>? = null) {
        val queued = socket?.queueSize() ?: 0L
        val quality = MossWireProtocol.connectionQuality(lastRttMs, queued, backpressure.videoPaused)
        emit(LiveAudioEvent.Connection(phase, lastRttMs, quality, queued, timings))
    }

    /** What runs while the provider is not ready, also while the worker waits for the credential: the dialing rhythm. */
    private fun connectingTurn() {
        // No dialing pulse while the wake microphone may still be recording the user's first words.
        cue(cuePolicy.tick(SystemClock.elapsedRealtime()) { !opening.waitingForWake && cueSink?.audible() == true })
    }

    /**
     * A handshake that completes at or after this attempt's deadline times it out instead of connecting.
     * Returns the clock value it checked, so the caller can commit readiness at exactly that time.
     */
    private fun checkConnectDeadline(now: Long = SystemClock.elapsedRealtime()): Long {
        if(LiveLink.expired(connectDeadline, now))
            throw AudioFailure("CONNECT_TIMEOUT", "Live Talk did not become ready")
        return now
    }

    private fun ready() {
        checkConnectDeadline()
        // The dialing pulse stops before anything below can start the microphone.
        cue(cuePolicy.beforeCapture(SystemClock.elapsedRealtime()))
        val tracker = timing
        val waitStart = SystemClock.elapsedRealtime()
        val audio = io ?: LiveAudioIo(context, failure, stopped, ::captureAllowed, listener, outputRate).also { io = it }
        if(!audio.prepared) prepareAudio(audio, tracker)
        // The track was prepared at 48 kHz while the network connected; only a 24 kHz answer rebuilds it.
        audio.reconfigureOutputRate(outputRate)
        val captureStart = SystemClock.elapsedRealtime()
        // The first ready ends the wake capture right before this call's own microphone starts; its
        // audio waits in [opening] until this connection is really ready, so a ready that gives up below keeps it.
        opening.endCapture()
        // A reconnect keeps the recorder running; what it buffered while the pulse played is dropped.
        if(audio.capturing) { if(cuePolicy.beats > 0) Log.i("AudioLive", "provider=moss-live connectCue discardBuffered bytes=${audio.discardBuffered()}") }
        else audio.startCapture()
        val audioDone = SystemClock.elapsedRealtime()
        tracker?.put("audioWaitMs", audioDone - waitStart)
        tracker?.put("audioIoStartMs", ((tracker.value("audioPrepareMs") as? Long) ?: 0L) + (audioDone - captureStart))
        if(!captureAllowed()) return
        // Preparing the audio route can block; the attempt may have run out meanwhile.
        checkConnectDeadline()
        // A pause or a newer connection that revoked this one while the mic state was sent: not ready.
        if(!send(MossWireProtocol.micState(true))) return
        // The driver and the link accept readiness at one instant: the deadline is checked at the time
        // passed to Ready, after the last send, so neither can accept a handshake the other refuses.
        val readyAt = checkConnectDeadline()
        connected = true; connectDeadline = 0
        link(LiveLink.Input.Ready(readyAt))
        lastPingSentAt = readyAt
        if(runCatching { send(MossWireProtocol.ping(readyAt)) }.getOrDefault(false)) pings.sent(readyAt)
        // Every call starts without sharing. Only a session Live Talk reopens within the same call restores
        // the source the user chose earlier (request.video); an off since then always wins.
        if(!initialVideoApplied) {
            initialVideoApplied = true
            val codec = videoCodec
            val source = initialVideo ?: "none"
            if(!videoOff() && videoWanted == "none" && source != "none" && codec != null) {
                val mask = maskReason()
                when {
                    // Turned off since the user chose to share: the share ends, it is not restored.
                    !screenshotsAllowed() -> emit(LiveAudioEvent.Video("none", false, reason = "SCREENSHOTS_OFF", phase = "error"))
                    mask != null -> {
                        videoWanted = source
                        videoMasked = true
                        maskedReason = mask
                        emit(LiveAudioEvent.Video(source, false, masked = true, reason = mask, phase = "masked"))
                    }
                    else -> { videoWanted = source; startVideo(source, codec) }
                }
            }
        }
        // Video paused by a reconnect resumes once connected again.
        if(videoReconnecting) {
            videoReconnecting = false
            if(videoWanted != "none") checkPrivacy(resume = true)
        }
        audio.resumeClock()
        if(!announced) { announced = true; sink.ready() }
        sink.live(LiveAudioEvent.Mic(false))
        sink.live(audio.duplex.event())
        if(tracker != null) {
            timing = null
            tracker.put("ok", true); tracker.mark("ready")
            connectedTiming = tracker
            Log.i("AudioLive", "connectTiming provider=moss-live ${tracker.line()}")
        }
        emitConnection("connected", tracker?.snapshot())
        cue(cuePolicy.connected())
        when(val first = opening.take()) {
            is LiveOpening.Action.Preroll -> audio.preroll(first.pcm)
            LiveOpening.Action.Greet -> send(LiveGreeting.moss())
            LiveOpening.Action.None -> Unit
        }
        Log.i("AudioLive", "provider=moss-live ready monotonicMs=${SystemClock.elapsedRealtime()} outputRate=$outputRate")
    }

    private fun conversation(event: MossWireProtocol.Event) {
        val audio = io ?: return
        when(event) {
            is MossWireProtocol.Event.SpeechStarted -> {
                Log.i("AudioLive", "provider=moss-live speech active=${event.active}")
                if(event.active && (input?.final != false)) newInput()
                audio.setSpeech(event.active)
            }
            is MossWireProtocol.Event.InputTranscript -> {
                if(event.text.isEmpty()) return
                val turn = input?.takeUnless { it.final } ?: newInput()
                turn.text.setLength(0)
                appendText(turn.text, event.text)
                if(event.final) {
                    Log.i("AudioLive", "provider=moss-live inputFinal len=${event.text.length}")
                    finalizeInput()
                } else emit(LiveAudioEvent.Input(turn.id, event.text, false))
            }
            is MossWireProtocol.Event.AudioStarted -> {
                Log.i("AudioLive", "provider=moss-live audioStart hasTurn=${event.turnId.isNotBlank()}")
                turn(event.runId, event.turnId)
            }
            is MossWireProtocol.Event.AudioContext -> {
                // Real MOSS-Live servers may omit turn_id and/or chunk_id (empty string); tolerate
                // missing ids instead of killing the session, and skip chunk-level ack when chunk_id is blank.
                val effectiveRunId = event.runId.ifBlank { output?.runId.orEmpty() }
                if(effectiveRunId.isBlank()) {
                    Log.w("AudioLive", "provider=moss-live ignoring audio context without run_id")
                    return
                }
                val activeTurn = turn(effectiveRunId, event.turnId)
                val effectiveTurnId = event.turnId.ifBlank { activeTurn?.turnId.orEmpty() }
                audioContext = PlaybackChunkAck(effectiveRunId, effectiveTurnId, event.chunkId)
            }
            is MossWireProtocol.Event.OutputTranscript -> {
                // A played reply's final transcript may arrive after playback ended: it belongs to that same turn.
                val turn = findTurn(event.runId, event.turnId, transcript = true) ?: turn(event.runId, event.turnId) ?: return
                if(turn.interrupted) return
                turn.text.setLength(0)
                appendText(turn.text, event.text)
                emit(LiveAudioEvent.Output(turn.id, turn.text.toString(), event.final))
                if(event.final) {
                    Log.i("AudioLive", "provider=moss-live outputFinal len=${event.text.length}")
                    turn.final = true
                    // Playback may already have finished; record the reply the user heard.
                    if(turn.played) rememberReply(turn)
                }
            }
            is MossWireProtocol.Event.AudioDone -> {
                Log.i("AudioLive", "provider=moss-live audioDone hasTurn=${event.turnId.isNotBlank()}")
                findTurn(event.runId, event.turnId)?.complete = true
            }
            is MossWireProtocol.Event.AudioStop -> {
                Log.i("AudioLive", "provider=moss-live audioStop hasTurn=${event.turnId.isNotBlank()} reason=${event.reason.ifBlank { "none" }}")
                stopTurn(event.runId, event.turnId)
            }
            is MossWireProtocol.Event.Interrupted -> {
                Log.i("AudioLive", "provider=moss-live interrupted hasRun=${event.runId.isNotBlank()} reason=${event.reason.ifBlank { "none" }}")
                if(event.runId.isNotBlank()) stopTurn(event.runId, event.turnId)
                else output?.let { stopTurn(it.runId, it.turnId) }
            }
            is MossWireProtocol.Event.ResponseEnded -> {
                val turn = findTurn(event.runId, event.turnId)
                Log.i("AudioLive", "provider=moss-live responseEnded status=${event.status.ifBlank { "none" }} hadAudio=${turn != null && turn.startFrame >= 0}")
                input?.let { owner ->
                    if(owner.final && (turn?.inputId == owner.id ||
                        turn == null && (owner.responseRun == null || owner.responseRun == event.runId))) input = null
                }
                turn?.let {
                    it.complete = true
                    if(output === it) output = null
                    // A reply that produced no audio has nothing left to acknowledge.
                    if(it.startFrame < 0 && it.pendingBytes == 0) retire(it)
                }
            }
            is MossWireProtocol.Event.ToolCall -> toolCall(event)
            is MossWireProtocol.Event.ToolCalls -> event.calls.forEach(::toolCall)
            is MossWireProtocol.Event.ItemCreated -> calls[event.callId]?.takeIf { it.sent }?.let {
                if(input?.id == it.itemId) input = null
                send(MossWireProtocol.responseCreate(it.id))
                calls.remove(it.id)
                // The provider holds this tool output now; Live Talk counts results it carried as reported.
                if (it.privacyBlocked) emit(LiveAudioEvent.ToolCancelled(it.id, "UNLOCK_REQUIRED"))
                else emit(LiveAudioEvent.ToolDelivered(it.id))
            }
            is MossWireProtocol.Event.ToolCancelRequested -> {
                // The provider stopped waiting for this call. The Taku task itself keeps running; Live
                // Talk reports its outcome through a task update instead. The reason is already the
                // local classification (MossWireProtocol.classifyCancelReason), never provider text.
                Log.i("AudioLive", "provider=moss-live asyncCancel reason=${event.reason} revision=${event.revision}")
                calls[event.callId]?.takeIf { it.async }?.let { dropAsync(it, event.reason) }
            }
            // The action name of an unknown event is remote text: only its length is logged.
            is MossWireProtocol.Event.Ignored -> Log.i("AudioLive", "provider=moss-live ignored unknownAction len=${event.action.length}")
            else -> Unit
        }
    }

    private fun handleAudio(bytes: ByteArray) {
        if(!connected || muted.get()) return
        val audio = io ?: return
        val ack = audioContext
        audioContext = null
        val turn = if(ack != null) findTurn(ack.runId, ack.turnId) ?: turn(ack.runId, ack.turnId) else output
        if(turn == null) {
            Log.w("AudioLive", "provider=moss-live dropping audio frame without active turn bytes=${bytes.size}")
            return
        }
        val pcm = MossWireProtocol.decodeAudio(bytes)
        // A chunk for a reply the user already cut off is acknowledged unplayed by playback.stopped;
        // one for a reply that already ended is late and never plays again.
        if(turn.interrupted || turn.retired) return
        audio.enqueue(turn, pcm, ack)
    }

    private fun stopTurn(runId: String, turnId: String) {
        val turn = findTurn(runId, turnId) ?: return
        if(turn.stopReported) return
        val playing = io?.outputs?.contains(turn) == true
        val playedMs = if(playing) io?.stopPlayback("interrupted", turn) ?: 0L else 0L
        turn.interrupted = true
        // Flushing playback also drops every later queued reply; each one is reported stopped unheard.
        for(other in turns.values.toList()) if(other === turn || other.interrupted) {
            if(other.stopReported) continue
            other.stopReported = true
            retire(other)
            if(other.runId.isNotBlank() && other.turnId.isNotBlank()) send(MossWireProtocol.playbackStopped(other.runId, other.turnId, if(other === turn) playedMs else 0L))
        }
    }

    /**
     * The live or retired turn for these ids. Without a turn id a retired turn of the same run is matched
     * only when it was stopped (everything later in that run is stale), or for a [transcript], which
     * may complete a reply after its playback ended.
     */
    private fun findTurn(runId: String, turnId: String, transcript: Boolean = false): MossTurn? {
        if(runId.isBlank()) return output
        val key = key(runId, turnId)
        return turns[key] ?: retired[key] ?: turns.values.firstOrNull { it.runId == runId } ?:
            if(turnId.isBlank()) retired.values.lastOrNull { it.runId == runId && (transcript || it.interrupted) } else null
    }

    /** Moves [turn] out of the live turns; it stays findable for late events. */
    private fun retire(turn: MossTurn) {
        val key = key(turn.runId, turn.turnId)
        if(turns[key] === turn) turns.remove(key)
        turn.retired = true
        retired.remove(key); retired[key] = turn
        while(retired.size > RETIRED_TURNS_MAX) retired.remove(retired.keys.first())
        if(output === turn) output = null
    }

    /** Records a reply the user heard in the confirmed history, once per turn. */
    private fun rememberReply(turn: LiveOutputTurn) {
        val moss = turn as? MossTurn
        if(moss != null) { if(moss.remembered) return; moss.remembered = true }
        remember("model", turn.text.toString())
    }

    private fun turn(runId: String, turnId: String): MossTurn? {
        if(runId.isBlank()) return output
        findTurn(runId, turnId)?.let { return it }
        if(turns.size >= 64) throw AudioFailure("QUEUE_BACKLOG", "Live reply history exceeds capacity")
        input?.let { if(it.final && it.responseRun == null) it.responseRun = runId }
        val turn = MossTurn("m$connectionGeneration-$runId-$turnId", input?.id, runId, turnId)
        turns[key(runId, turnId)] = turn
        output = turn
        io?.outputs?.addLast(turn)
        return turn
    }

    private fun toolCall(event: MossWireProtocol.Event.ToolCall) {
        // Without a correlation ID no tool response can be addressed: the call is dropped, the session goes on.
        if(event.callId.isBlank()) { Log.w("AudioLive", "provider=moss-live toolCall without call_id"); return }
        // Every other bad call is answered with an error for that call only; none ends the session.
        fun reject(message: String, state: String = "failed") {
            send(MossWireProtocol.toolOutput(event.callId, JSONObject().put("state", state).put("message", message)))
        }
        val async = event.name == MossWireProtocol.SUBMIT_TOOL_NAME
        if(calls.containsKey(event.callId) || !seenCalls.add(event.callId)) return
        if(seenCalls.size > 256) seenCalls.remove(seenCalls.first())
        if(event.callId.length > MossWireProtocol.CALL_ID_CHARS) return reject("Invalid Live tool call id.")
        if(event.name != MossWireProtocol.TOOL_NAME && !async) return reject("Unsupported Live tool.")
        val args = try { JSONObject(event.arguments.ifBlank { "{}" }) } catch(_: org.json.JSONException) {
            return reject("Invalid Live tool arguments.")
        }
        // taku_agent_submit carries no action: it is always a submit.
        val action = if(async) "submit" else args.optString("action")
        val text = (args.opt("text") as? String).orEmpty()
        if(args.has("text") && args.opt("text") !is String || action !in MossWireProtocol.TOOL_ACTIONS || (text.isBlank() && action !in MossWireProtocol.TEXT_OPTIONAL_ACTIONS) ||
            text.length > MossWireProtocol.TOOL_TEXT_CHARS || args.has("taskId") && (args.opt("taskId") as? String)?.length?.let { it <= 128 } != true)
            return reject("Invalid Live tool arguments.")
        if(action == "history" && listOf("scope", "threadId").any { key ->
            args.has(key) && (args.opt(key) as? String)?.let { it.isNotBlank() && it.length <= 128 } != true
        }) return reject("Invalid history scope or conversation ID.")
        // The model may only turn sharing off; only the user turns it on.
        if(action == "video" && args.opt("videoSource") !in MossWireProtocol.MODEL_VIDEO_SOURCES)
            return reject("Only the user can turn screen sharing on, from the Live Talk screen. You can only turn it off (videoSource=none).")
        if(calls.size >= MossWireProtocol.MAX_PENDING_CALLS) return reject("Too many Live tool calls are pending.")
        // The user input this call answers, or null when it is not the user's request (it came from a
        // response to a task result, a note or the shared screen); such a call reaches Live Talk with
        // an empty input id, and never for an action that acts for the user.
        val turn = callOwner(event.runId)
        Log.i("AudioLive", "provider=moss-live toolCall action=$action async=$async mode=${event.executionMode.ifBlank { "none" }} hasOwner=${turn != null}")
        if(turn == null && action in MossWireProtocol.USER_ONLY_ACTIONS)
            return reject("This call does not answer a request from the user. Ask the user before acting.", "notSent")
        if(action == "submit") {
            val owner = turn!!
            if(owner.submitted || SystemClock.elapsedRealtime() - owner.startedAt > 15_000)
                return reject("Ask the user for a fresh instruction before starting a task.")
            owner.submitted = true
        }
        val forwarded = JSONObject()
        args.opt("taskId")?.let { if(it is String && it.isNotBlank()) forwarded.put("taskId", it) }
        if(action == "history") {
            args.opt("scope")?.let { if(it is String) forwarded.put("scope", it) }
            args.opt("threadId")?.let { if(it is String) forwarded.put("threadId", it) }
            args.opt("cursor")?.let { if(it is String && it.isNotBlank() && it.length <= 128) forwarded.put("cursor", it) }
            args.opt("limit")?.let { if(it is Number && it.toDouble() == it.toInt().toDouble() && it.toInt() in 1..50) forwarded.put("limit", it.toInt()) }
        }
        if(args.opt("attachScreen") == true && action == "submit") forwarded.put("attachScreen", true)
        args.opt("optionIndex")?.let { if(it is Number && it.toDouble() == it.toInt().toDouble() && it.toInt() in 0..31) forwarded.put("optionIndex", it.toInt()) }
        if(action == "video") forwarded.put("videoSource", "none")
        if(action == "stop" && args.opt("silent") == true) forwarded.put("silent", true)
        // Live Talk answers an async call only when its task ends (or asks the user something).
        if(async) {
            forwarded.put("async", true)
            // The provider's task and revision: a revision of a task already delegated changes that task.
            event.taskId.takeIf { it.isNotBlank() && it.length <= 128 }?.let { forwarded.put("asyncTask", it); forwarded.put("revision", event.revision.coerceAtLeast(1)) }
        }
        calls[event.callId] = ToolCall(event.callId, turn?.id.orEmpty(), action, text, forwarded.toString(),
            asyncSince = if(async) SystemClock.elapsedRealtime().coerceAtLeast(1L) else 0L)
        deliverTools()
    }

    /** See [MossWireProtocol.callOwner]; a call with a run id binds an input without a response run to that run. */
    private fun callOwner(runId: String): InputTurn? {
        val current = input
        val last = lastFinalInput
        val id = MossWireProtocol.callOwner(current?.let { MossWireProtocol.InputClaim(it.id, it.responseRun) },
            last?.let { MossWireProtocol.InputClaim(it.id, it.responseRun) }, runId, output?.runId, sentUntrustedContext) ?: return null
        val owner = if(current?.id == id) current else last ?: return null
        if(runId.isNotBlank() && owner.responseRun == null) owner.responseRun = runId
        return owner
    }

    private fun handleCommand(command: LiveAudioCommand) {
        if(muted.get()) return
        if(!connected) {
            if(command is LiveAudioCommand.Result) emit(LiveAudioEvent.TaskResult(command.offerId, false))
            return
        }
        when(command) {
            is LiveAudioCommand.Text -> {
                // MOSS-Live has no user text input; short typed text goes in commentary, while longer
                // messages persist the complete text via ordered thinking parts before a short commentary cue.
                if(command.text.length > 12000) throw AudioFailure("QUEUE_BACKLOG", "Live transcript exceeds capacity")
                output?.let { stopTurn(it.runId, it.turnId) }
                if(MossWireProtocol.typedUserEvents(command.text).all { send(it) }) {
                    val turn = newInput()
                    appendText(turn.text, command.text)
                    finalizeInput()
                }
            }
            is LiveAudioCommand.Result -> {
                // Server-driven turn-taking: announce at any quiet gap, not only right after the confirming input.
                // Upstream api.mosi.cn omits turn_id/chunk_id on session.commentary.append replies and enforces a
                // hard 2.0 s unacked-audio ceiling (playback_timeout after 15 s) even under playback="server".
                // Persist the full result via session.thinking.append first for follow-up turns,
                // then prompt an ultra-short one-sentence spoken announcement that finishes cleanly inside 2.0 s.
                val audio = io
                val readyToAnnounce = audio != null && !audio.speaking && output == null && audio.outputs.isEmpty()
                if(readyToAnnounce) {
                    input = null
                    sentUntrustedContext = true
                }
                val sent = readyToAnnounce &&
                    MossWireProtocol.thinkingParts(MossWireProtocol.untrusted("task_result", command.text))
                        .all { send(it) } &&
                    send(MossWireProtocol.taskResultCommentary(command.text))
                Log.i("AudioLive", "provider=moss-live taskResult sent=$sent speaking=${audio?.speaking == true} hasOutput=${output != null} outputs=${audio?.outputs?.size ?: -1}")
                emit(LiveAudioEvent.TaskResult(command.offerId, sent))
            }
            is LiveAudioCommand.ToolResult -> calls[command.callId]?.let { call ->
                call.sent = true
                call.sentAt = SystemClock.elapsedRealtime()
                // The device can lock between the Home-side check and this worker sending the reply.
                call.privacyBlocked = (call.action == "status" || call.action == "history") && privateReadsBlocked()
                val result = if (call.privacyBlocked)
                    JSONObject().put("state", "blocked").put("code", "UNLOCK_REQUIRED")
                        .put("message", "Unlock the phone to read task status or conversation history.")
                else JSONObject(command.result)
                if(call.async || call.action == "status" || call.action == "history") {
                    sentUntrustedContext = true
                    if(input?.id == call.itemId) input = null
                }
                send(MossWireProtocol.toolOutput(call.id, result))
            }
            is LiveAudioCommand.SetVideo -> setVideo(command.source)
            is LiveAudioCommand.RequestKeyframe -> if(videoSending) video.requestKeyframe()
            is LiveAudioCommand.ContextNote -> {
                Log.i("AudioLive", "provider=moss-live contextNote len=${command.text.length}")
                // A note may be longer than one append; every part reaches the model in order.
                sentUntrustedContext = true
                MossWireProtocol.thinkingParts(MossWireProtocol.untrusted("task_progress", command.text)).all { send(it) }
            }
            is LiveAudioCommand.Mute -> Unit
        }
    }

    private fun privateReadsBlocked() = deviceLocked() && !allowLockedRead()

    private fun deviceLocked(): Boolean = keyguard.isKeyguardLocked || !power.isInteractive

    /** Why the shared screen is masked now: locked or dark first, then a protected or unknown app in front. */
    private fun maskReason(): String? = if(deviceLocked()) "DEVICE_LOCKED" else screenMask()

    private fun setVideo(source: String) {
        if(source == videoWanted && (source == "none" || videoSending || videoMasked)) return
        if(videoWanted != "none") stopVideo("")
        if(source == "none") return
        val codec = videoCodec ?: run { emit(LiveAudioEvent.Video(source, false, reason = "VIDEO_UNSUPPORTED", phase = "error")); return }
        if(!screenshotsAllowed()) { emit(LiveAudioEvent.Video("none", false, reason = "SCREENSHOTS_OFF", phase = "error")); return }
        if(deviceLocked()) { emit(LiveAudioEvent.Video(source, false, masked = true, reason = "DEVICE_LOCKED", phase = "masked")); return }
        videoWanted = source
        // A protected app in front: the share is on but masked until the user leaves it.
        screenMask()?.let { reason -> videoMasked = true; maskedReason = reason; emit(LiveAudioEvent.Video(source, false, masked = true, reason = reason, phase = "masked")); return }
        startVideo(source, codec)
    }

    private fun startVideo(source: String, codec: String) {
        if(videoOff()) return
        screenShared = false
        videoMasked = false
        maskedReason = null
        videoProtectedMasked = false
        videoSending = false
        videoStarting = true
        awaitingKey = true
        emit(LiveAudioEvent.Video(source, false, masked = false, reason = "", phase = "switching"))
        // The default share starts inside ready(), before the connect is published: mark the same tracker.
        (connectedTiming ?: timing)?.takeIf { !it.has("videoStart") }?.mark("videoStart")
        videoCapture = ++videoCaptureSeq
        // Checked and started under the lock live() turns sharing off with: a start either lands
        // before that off's stop on the video thread, or does not happen at all.
        val started = synchronized(videoSendLock) { if(videoOff()) false else { video.start(source, codec, videoCapture); true } }
        if(!started) { videoStarting = false; videoCapture = 0L; return }
        Log.i("AudioLive", "provider=moss-live video source=$source codec=$codec")
    }

    /** Stops capture and tells the provider; [reason] empty means a plain user switch. */
    private fun stopVideo(reason: String, masked: Boolean = false) {
        backpressure.resetVideo()
        val source = videoWanted
        if(source == "none" && !videoSending && !videoStarting) return
        videoStarting = false
        videoCapture = 0L
        video.stop()
        screenShared = false
        if(videoSending && connected) runCatching { send(MossWireProtocol.videoState(source, false)) }
        videoSending = false
        videoProtectedMasked = false
        if(!masked) videoWanted = "none"
        videoMasked = masked
        maskedReason = if(masked) reason else null
        val phase = when {
            masked -> "masked"
            reason.isNotBlank() && reason != "MIC_MUTED" -> "error"
            else -> "off"
        }
        emit(LiveAudioEvent.Video(if(masked) source else "none", false, masked, reason, phase))
    }

    /**
     * Assistant screenshots turned off: the share stops for good. Locked or dark screen, or a protected or
     * unknown app in front: frames are withheld at once and the wanted source resumes once that clears.
     * [resume] restarts a share a reconnect paused.
     */
    private fun checkPrivacy(resume: Boolean = false) {
        if(videoWanted == "none") return
        if(!screenshotsAllowed()) { stopVideo("SCREENSHOTS_OFF"); return }
        val mask = maskReason()
        when {
            mask != null && (!videoMasked || resume) -> stopVideo(mask, masked = true)
            mask != null && mask != maskedReason -> {
                maskedReason = mask
                emit(LiveAudioEvent.Video(videoWanted, false, masked = true, reason = mask, phase = "masked"))
            }
            mask == null && (videoMasked || resume) && !videoReconnecting -> videoCodec?.let { startVideo(videoWanted, it) }
        }
    }

    private fun sendVideo(frame: Work.Video) {
        if(videoOff() || !videoSending || frame.source != videoWanted || videoMasked || videoProtectedMasked) return
        // Every frame is checked against the lock, the screen state, the app in front and the assistant
        // screenshots switch; any of them masks or stops the share at once.
        if(maskReason() != null || !screenshotsAllowed()) { privacyCheckedAt = SystemClock.elapsedRealtime(); checkPrivacy(); return }
        if(awaitingKey && !frame.keyFrame) return
        val ws = socket ?: return
        when(backpressure.video(ws.queueSize(), frame.keyFrame, SystemClock.elapsedRealtime())) {
            MossBackpressure.Video.SKIP -> return
            MossBackpressure.Video.PAUSE -> {
                send(MossWireProtocol.videoState(frame.source, false))
                emit(LiveAudioEvent.Video(frame.source, false, masked = false, reason = "NETWORK_THROTTLED", phase = "paused"))
                emitConnection("connected")
                return
            }
            MossBackpressure.Video.RESUME -> {
                send(MossWireProtocol.videoState(frame.source, true))
                emit(LiveAudioEvent.Video(frame.source, true, masked = false, reason = "", phase = "active"))
                emitConnection("connected")
                awaitingKey = true
                video.requestKeyframe()
                if(!frame.keyFrame) return
            }
            MossBackpressure.Video.SEND -> Unit
        }
        awaitingKey = false
        val samples = MossWireProtocol.captureSamples(clockSamples, clockUs, frame.monotonicUs)
        val packet = MossWireProtocol.encodeVideo(frame.source, samples, frame.keyFrame, frame.data).toByteString()
        val sent = synchronized(videoSendLock) { !videoOff() && ws.send(packet) }
        if(!sent) return
        sentUntrustedContext = true
        // The first shared keyframe completes the connect breakdown without ever delaying readiness.
        connectedTiming?.takeIf { it.has("videoStart") && frame.keyFrame }?.let { tracker ->
            connectedTiming = null
            tracker.mark("videoFirstKey")
            tracker.put("update", "video")
            emitConnection("connected", tracker.snapshot())
        }
    }

    private fun send(text: String): Boolean {
        val current = connectionGeneration
        if(stopped.get() || current != generation.get()) return false
        val ws = socket ?: throw AudioFailure("NETWORK_FAILED", "Live Talk is not connected")
        // A stalled uplink is a network problem: the link reconnects (NETWORK_FAILED is transient) and the call goes on.
        if(!backpressure.audioAllowed(ws.queueSize())) throw AudioFailure("NETWORK_FAILED", "Live uploads are backlogged")
        val accepted = ws.send(text)
        if(!accepted && !stopped.get() && current == generation.get()) throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        return accepted
    }

    private fun sendBinary(frame: ByteArray): Boolean {
        val current = connectionGeneration
        if(stopped.get() || current != generation.get()) return false
        val ws = socket ?: throw AudioFailure("NETWORK_FAILED", "Live Talk is not connected")
        if(!backpressure.audioAllowed(ws.queueSize())) throw AudioFailure("NETWORK_FAILED", "Live microphone uploads are backlogged")
        val accepted = ws.send(frame.toByteString())
        if(!accepted && !stopped.get() && current == generation.get()) throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        return accepted
    }

    private fun cue(effects: List<LiveConnectCuePolicy.Effect>) {
        for(effect in effects) {
            when(effect) {
                is LiveConnectCuePolicy.Effect.Beat -> Log.i("AudioLive", "provider=moss-live connectCue beat=${effect.n}")
                is LiveConnectCuePolicy.Effect.Silence -> Log.i("AudioLive", "provider=moss-live connectCue ${effect.reason} beats=${effect.beats} waitedMs=${effect.waitedMs}")
                LiveConnectCuePolicy.Effect.ConnectedTick -> Log.i("AudioLive", "provider=moss-live connectCue connectedTick")
            }
            cueSink?.let { sink -> runCatching { sink.apply(effect) } }
        }
    }

    private fun emit(event: LiveAudioEvent) {
        val terminal = event is LiveAudioEvent.Playback && event.state != "speaking" || event is LiveAudioEvent.Speech && !event.active
        if(!stopped.get() && (terminal || !muted.get() && connectionGeneration == generation.get())) sink.live(event)
    }

    /**
     * Async calls the provider no longer waits for (its 120 s limit), and results it never confirmed
     * within [ASYNC_CONFIRM_MS] (Live Talk has announced those as ordinary updates by then), are dropped.
     */
    private fun expireAsyncCalls(now: Long) {
        for(call in calls.values.toList()) if(call.async) when {
            call.sent && call.sentAt != 0L && now - call.sentAt >= ASYNC_CONFIRM_MS -> dropAsync(call, "unconfirmed")
            now - call.asyncSince >= MossWireProtocol.ASYNC_TOOL_MS -> dropAsync(call, "timed out")
        }
    }

    /** Forgets an unanswered async call and tells Live Talk to report its task as an ordinary update. */
    private fun dropAsync(call: ToolCall, reason: String) {
        if(calls.remove(call.id, call)) emit(LiveAudioEvent.ToolCancelled(call.id, reason))
    }

    private fun deliverTools() {
        if(muted.get()) return
        // A silent stop on a final transcript goes at once, without waiting for the user's speech to be reported over.
        val speaking = io?.speaking == true
        val confirmed = MossWireProtocol.deliverable(input?.id, input?.final == true, lastFinalInput?.id)
        // A call that is not the user's request (empty input id) waits for no transcript.
        for(call in calls.values) if(!call.delivered && (call.itemId.isEmpty() ||
            call.itemId in confirmed && (!speaking || MossWireProtocol.silentStop(call.action, call.args)))) {
            call.delivered = true
            emit(LiveAudioEvent.Tool(call.id, call.itemId, call.action, call.text, call.args))
        }
    }

    private fun key(runId: String, turnId: String) = "$runId\u0000$turnId"
    private fun newInput(): InputTurn = InputTurn("m$connectionGeneration-input-${++inputCounter}").also { input = it }
    private fun appendText(target: StringBuilder, text: String) {
        if(target.length + text.length > 12000) throw AudioFailure("QUEUE_BACKLOG", "Live transcript exceeds capacity")
        target.append(text)
    }
    private fun remember(role: String, text: String) {
        if(text.isBlank()) return
        history.addLast(LiveHistoryTurn(role, text)); historyChars += text.length
        while(history.size > 24 || historyChars > 12000) historyChars -= history.removeFirst().text.length
    }
    private fun finalizeInput() {
        val turn = input ?: return
        if(turn.final || turn.text.isBlank()) return
        turn.final = true
        lastFinalInput = turn
        remember("user", turn.text.toString())
        emit(LiveAudioEvent.Input(turn.id, turn.text.toString(), true))
        io?.setSpeech(false)
        deliverTools()
    }

    companion object {
        /**
         * The single Live Talk lease is sharing an unmasked screen right now; a screen snapshot for a
         * delegated task is allowed only then.
         */
        @Volatile var screenShared = false
            private set
        private const val PRIVACY_CHECK_MS = 100L
        /** A worker turn longer than this is logged with its slowest phase (capture tolerates 250 ms). */
        private const val SLOW_STEP_MS = 150L
        private const val PING_INTERVAL_MS = 5_000L
        /** How often unanswered async calls are checked for expiry. */
        private const val ASYNC_CHECK_MS = 500L
        /** Longest wait for the provider to confirm an async result; Live Talk falls back after 10 s. */
        private const val ASYNC_CONFIRM_MS = 12_000L
        private const val CREDENTIAL_POLL_MS = 20L
        /** One connect attempt, from credential read to ready. */
        private const val CONNECT_TIMEOUT_MS = 20_000L
        /** Stopped or played turns remembered per connection so late events for them are recognised. */
        private const val RETIRED_TURNS_MAX = 64
        /** Request-level rejections that leave the conversation usable. */
        private val RECOVERABLE = setOf("unknown_call_id", "tool_task_conflict", "unknown_tool_task", "unsupported_control",
            "invalid_playback_ack", "unknown_run", "unknown_turn", "unknown_chunk")
        /** Per-request rejections that official MOSS-Live docs specify leave an active session intact. */
        private val RECOVERABLE_ACTIVE = setOf("invalid_public_request", "invalid_event_id", "playback_timeout")
    }
}
