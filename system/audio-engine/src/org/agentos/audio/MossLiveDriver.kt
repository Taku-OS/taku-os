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
internal class MossLiveDriver(private val context: Context, request: AudioRequest, initialWakeCapture: StandbyVadEngine? = null,
    /** The engine-wide client (see [LiveConnectHttp.sharedClient]); this driver never shuts it down. */
    private val client: OkHttpClient = LiveConnectHttp.sharedClient(),
    /** Dialing pulse and connected haptic while connecting (see [LiveConnectCuePolicy]); none in host tests by default. */
    private val cueSink: LiveConnectCuePolicy.Sink? = null,
    /** Robot remote control for this session, or null when robot mode is off (see [RobotFastPath]). */
    robotMode: RobotMode? = null) : AudioDriver {
    private sealed interface Work {
        data class Open(val generation: Long, val socket: WebSocket) : Work
        data class Message(val generation: Long, val json: String) : Work
        data class Binary(val generation: Long, val bytes: ByteArray) : Work
        /** [pause] is the [pauseEpoch] when queued: a pause revokes session requests queued before it. */
        data class Command(val generation: Long, val command: LiveAudioCommand, val pause: Long = 0L) : Work
        data object MuteChanged : Work
        class Video(val generation: Long, val capture: Long, val source: String, val monotonicUs: Long, val keyFrame: Boolean, val data: ByteArray) : Work
        data class VideoStarted(val generation: Long, val capture: Long, val source: String) : Work
        data class VideoMasked(val generation: Long, val capture: Long, val source: String, val masked: Boolean, val reason: String) : Work
        data class VideoStopped(val generation: Long, val capture: Long, val source: String, val reason: String) : Work
        /**
         * [listener] is the cold-standby listener that heard the speech, or null for a wake that is not a
         * listener's (a task event or typed text). A listener's wake counts only while it is still [standbyVad].
         */
        class Wake(val reason: String, val preroll: ByteArray? = null, val listener: StandbyVadEngine? = null) : Work
        /** From the cold-standby [listener] that paused or failed; it counts only while that listener is still [standbyVad]. */
        class StandbyPaused(val listener: StandbyVadEngine, val reason: String?) : Work
        class Robot(val signal: RobotFastPath.Signal) : Work
    }
    private enum class Handshake { Attaching, Mode, Configuring, Updating, Ready }
    private data class InputTurn(val id: String, val text: StringBuilder = StringBuilder(), var final: Boolean = false)
    private data class ToolCall(val id: String, val itemId: String, val action: String, val text: String, val args: String,
        val result: AtomicReference<String?> = AtomicReference(null), var delivered: Boolean = false, var sent: Boolean = false,
        /** A Live control receipt (standby): its confirmation asks for no spoken reply. */
        var control: Boolean = false,
        /**
         * When a `taku_agent_submit` (async_effect) call arrived, or 0 for a synchronous call. Its result
         * comes when the task ends, so it never counts as an unanswered call that keeps Live active;
         * it only holds off cold standby until the provider's 120 s wait runs out.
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
    /**
     * Bumped on every mute or unmute. A reconnect keeps an Agent standby request queued (it is about the
     * session), but a pause is the user's stop: requests queued before it never run after it.
     */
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
    /**
     * Robot mode: runs the `robot_*` tools in this process and keeps the robot stopped whenever this
     * session cannot supervise it. Null when robot mode is off; nothing robot-related runs then.
     */
    private val robot: RobotFastPath? = robotMode?.let { mode -> RobotFastPath(mode, ::workerRunning) { signal ->
        // A lost state update is replaced by the next one; a lost tool answer would leave the model waiting.
        if(!work.offer(Work.Robot(signal)) && signal is RobotFastPath.Signal.Output) failure.compareAndSet(null, "QUEUE_BACKLOG")
    } }
    /** The camera frame rate robot mode asks for, or null. Integration point: the camera track's frame rate takes this value. */
    internal val robotCameraFps: Int? get() = robot?.fps
    /** Robot tool answers sent on this connection and not yet confirmed by the provider. Worker only. */
    private val robotOutputs = LinkedHashMap<String, RobotFastPath.Signal.Output>()
    private var robotLocked = false
    /** The camera's picture was reaching the provider at the last look ([robotSight]). Worker only. */
    private var robotSeeing = false
    /** A robot command was cut off by a lost connection; the next ready connection tells the model. Worker only. */
    private var robotLinkDropped = false
    /** A context note for the model that could not be sent yet (no ready connection). Worker only. */
    private var robotNote: String? = null
    /** When the worker last went round its loop; the robot heartbeat stops feeding the watchdog when this goes stale. */
    @Volatile private var workerBeatAt = 0L
    private var robotCheckedAt = 0L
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
    /** The source the user asked for; it stays wanted while privacy masking withholds it. */
    @Volatile private var videoWanted = "none"
    /** The source chosen earlier in this conversation, restored on a replacement connection; null applies the default. */
    private val initialVideo = request.video?.takeIf { it in MossWireProtocol.VIDEO_SOURCES }
    private var initialVideoApplied = false
    /** Camera frames per second (1..5), asked of the provider and drawn by the capture; the screen keeps its own rate. */
    @Volatile var cameraFps = robotCameraFps ?: MossWireProtocol.CAMERA_FPS
    /** The stream rate this connection asked the provider for; a camera switched on later stays within it. */
    private var streamFps = MossWireProtocol.SCREEN_FPS
    private var videoSending = false
    /** A capture was asked to start and has not reported started yet; only then is a `started` callback accepted. */
    private var videoStarting = false
    /** Token of the capture instance [startVideo] last started; 0 once stopped. Callbacks of any other instance are stale. */
    private var videoCapture = 0L
    private var videoCaptureSeq = 0L
    private var videoMasked = false
    private var videoProtectedMasked = false
    /** When a frame last left for the provider, or when sending was last switched on; see [VIDEO_STALL_MS]. Worker only. */
    private var videoSentAt = 0L
    private var awaitingKey = true
    private var privacyCheckedAt = 0L
    private var handshakeSentAt = 0L
    private var lastPingSentAt = 0L
    private val pings = MossPingClock()
    private var lastRttMs: Int? = null
    /** Maps encoder timestamps onto the 16 kHz microphone sample clock the provider aligns video with. */
    @Volatile private var clockSamples = 0L
    @Volatile private var clockUs = 0L
    private var videoCreated = false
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
    /** `active`, `hot_standby` (connected, video paused) or `cold_standby` (disconnected, listening on the phone). */
    @Volatile private var standbyState = LiveStandbyPolicy.ACTIVE
    private var lastActivity = SystemClock.elapsedRealtime()
    private var standbyCheckedAt = 0L
    private var batteryCheckedAt = 0L
    private var standbyVad: StandbyVadEngine? = initialWakeCapture
    /** Cold standby's wake mode and first wake keyword (see [LiveAudioEvent.Standby]), set when it starts listening. */
    private var coldWake: Pair<String, String> = LiveStandbyPolicy.current.let {
        if(it.wakeMode == "keyword") "keyword" to it.keywords.firstOrNull().orEmpty() else "speech" to ""
    }
    private var newWakeHandoff = initialWakeCapture != null
    /** Speech that woke cold standby, replayed to the provider before live capture. */
    private var preroll: ByteArray? = null
    /** Video paused by hot standby (not by privacy masking); resumes when the conversation does. */
    private var videoStandby = false
    /** The passive listener failed once in this lease; cold standby is not tried again. */
    private var coldUnavailable = false
    /** A model-requested cold standby waiting for its receipt to be confirmed before the connection closes. */
    private var pendingColdCall: String? = null
    /**
     * After the provider confirmed an async task result and its reply was requested, cold standby waits
     * until that reply's audio starts or this time (elapsed realtime) passes, so the outcome is heard.
     */
    private var asyncReplyUntil = 0L
    private var pendingColdDeadline = 0L
    /** The last confirmed user input; a tool call after its reply ended still belongs to it. */
    private var lastFinalInput: InputTurn? = null
    /** Worker only. */
    private val cuePolicy = LiveConnectCuePolicy()
    /**
     * Speech recorded by the Live (echo-cancelled) recorder after a wake command was handed over for
     * dialing and before the provider is ready; sent right after the preroll. Null when not handed over.
     */
    private var heldSpeech: java.io.ByteArrayOutputStream? = null
    private val keyguard by lazy { context.getSystemService(android.app.KeyguardManager::class.java) }
    private val power by lazy { context.getSystemService(android.os.PowerManager::class.java) }

    private val listener = object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) = this@MossLiveDriver.emit(event)
        override fun level(level: Float, frames: Int) = sink.level(level, frames)
        override fun upload(bytes: ByteArray, count: Int): Boolean {
            if(!connected) return holdSpeech(bytes, count)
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
        worker = Thread({ run() }, "audio-moss-live").also { it.start() }
    }

    /**
     * The worker is alive and going round its loop. A worker that died or hangs hears no stop word and
     * sees no lost picture, so the robot must not be kept moving on its behalf.
     */
    private fun workerRunning(): Boolean {
        val thread = worker ?: return true
        return thread.isAlive && SystemClock.elapsedRealtime() - workerBeatAt <= WORKER_STALL_MS
    }

    override fun live(command: LiveAudioCommand) {
        if(stopped.get()) throw AudioFailure("INPUT_CLOSED", "The live session has closed")
        if(command is LiveAudioCommand.RobotStop) {
            // Ahead of mute, standby, the connection state and the work queue: the stop leaves on its own thread now.
            (robot ?: throw AudioFailure(RobotCodes.DISABLED, "Robot control is off")).stop(command.reason, latch = true)
            return
        }
        if(command is LiveAudioCommand.Mute) {
            if(muted.getAndSet(command.muted) == command.muted) return
            if(command.muted) robot?.disconnected("mute")
            pauseEpoch.incrementAndGet()
            generation.incrementAndGet()
            socket?.cancel()
            io?.stopNow()
            offer(Work.MuteChanged)
            return
        }
        if(muted.get()) throw AudioFailure("MIC_MUTED", "Resume Live Talk before sending input")
        if(command is LiveAudioCommand.SetStandby) {
            command.callId?.let { id ->
                // The driver answers this call itself; nobody else may answer it differently.
                val call = calls[id] ?: throw AudioFailure("SESSION_CHANGED", "The provider tool call is no longer active")
                if(!call.result.compareAndSet(null, CONTROL_RECEIPT)) throw AudioFailure("REQUEST_CONFLICT", "Tool result already accepted")
            }
            offer(Work.Command(generation.get(), command, pauseEpoch.get())); return
        }
        if(standbyState == LiveStandbyPolicy.COLD) {
            // Silent context must never wake cold standby; it is dropped and the next connection gets fresh state.
            if(command is LiveAudioCommand.ContextNote) return
            // A task result or typed text wakes it; the caller retries once connected.
            offer(Work.Wake("task_event"))
            throw AudioFailure("LIVE_CONNECTING", "Live Talk is waking up")
        }
        if(!connected) throw AudioFailure("LIVE_CONNECTING", "Wait for Live Talk to connect")
        if(command is LiveAudioCommand.SetVideo && command.source != "none") {
            if(videoCodec == null) throw AudioFailure("VIDEO_UNSUPPORTED", "The provider did not accept a video stream for this connection")
            if(deviceLocked()) throw AudioFailure("DEVICE_LOCKED", "Unlock the device before sharing the screen or camera")
        }
        if(command is LiveAudioCommand.ToolResult) {
            val call = calls[command.callId] ?: throw AudioFailure("SESSION_CHANGED", "The provider tool call is no longer active")
            val prior = call.result.get()
            if(prior != null) {
                if(prior != command.result) throw AudioFailure("REQUEST_CONFLICT", "Tool result differs from the accepted result")
                return
            }
            if(!call.result.compareAndSet(null, command.result)) throw AudioFailure("REQUEST_CONFLICT", "Tool result already accepted")
        }
        offer(Work.Command(generation.get(), command))
    }

    override fun finish() { finishing.set(true); close() }
    override fun close() {
        if(!stopped.compareAndSet(false, true)) return
        robot?.shutdown(if(finishing.get()) "finished" else "closed")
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
            // Every way out of the session, a failure included, leaves the robot stopped.
            robot?.shutdown("ended"); robotOutputs.clear()
            stopped.set(true)
            connected = false
            generation.incrementAndGet()
            credential?.close()
            socket?.close(1000, null); socket?.cancel(); socket = null
            io?.let { restored = it.release() && restored; it.clear() }
            standbyVad?.stop(); standbyVad = null; preroll=null; heldSpeech = null
            if(videoCreated) video.release()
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
        workerBeatAt = SystemClock.elapsedRealtime()
        lost.getAndSet(null)?.let { (owner, code) -> if(owner == connectionGeneration) connectionLost(code) }
        val item = work.poll(10, TimeUnit.MILLISECONDS)
        val timer = StepTimer()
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
            if(robot != null && now - robotCheckedAt >= ROBOT_CHECK_MS) { robotCheckedAt = now; robotTurn(robot, now); timer.mark("robot") }
            if(standbyState == LiveStandbyPolicy.ACTIVE && now - lastPingSentAt >= PING_INTERVAL_MS) {
                lastPingSentAt = now
                if(runCatching { send(MossWireProtocol.ping(now)) }.getOrDefault(false)) pings.sent(now)
                timer.mark("ping")
            }
        }
        val now = SystemClock.elapsedRealtime()
        if(link is LiveLink.State.Rotating || link is LiveLink.State.Retrying) { link(LiveLink.Input.Tick(now, quietForReconnect())); timer.mark("link") }
        if(pendingColdCall != null && now >= pendingColdDeadline) { applyPendingCold(); timer.mark("pendingCold") }
        if(!muted.get() && now - standbyCheckedAt >= STANDBY_CHECK_MS) { standbyCheckedAt = now; checkStandby(now); timer.mark("standby") }
        timer.report(standbyState)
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

        fun report(standby: String) {
            val total = SystemClock.elapsedRealtime() - started
            if(total > SLOW_STEP_MS) Log.w("AudioLive", "provider=moss-live slowStep ms=$total phase=$slowest phaseMs=$slowestMs standby=$standby")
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
            is LiveLink.Effect.GoCold -> {
                dropConnection()
                // A wake capture still held from a failed wake is replaced by a fresh listener.
                standbyVad?.stop(); standbyVad = null; preroll = null; newWakeHandoff = false
                if(standbyState == LiveStandbyPolicy.ACTIVE) enterHot(effect.reason)
                enterCold(effect.reason)
            }
            is LiveLink.Effect.End -> throw AudioFailure(effect.code, "Live Talk could not stay connected")
        }
    }

    private fun connectionLost(code: String) {
        Log.w("AudioLive", "provider=moss-live connectionLost code=$code link=$link")
        link(LiveLink.Input.Lost(code, SystemClock.elapsedRealtime(), LiveStandbyPolicy.current.enabled && coldAvailable()))
    }

    /** Nobody is speaking or being answered: a provider rotation can switch connections unnoticed. */
    private fun quietForReconnect(): Boolean {
        val audio = io ?: return true
        return !audio.speaking && output == null && audio.outputs.isEmpty() && pendingColdCall == null &&
            input.let { it == null || it.final || it.text.isEmpty() } && calls.values.none { it.awaited } &&
            robot?.busy(SystemClock.elapsedRealtime()) != true
    }

    /**
     * Retires the current provider connection while the audio route, the echo canceller and the
     * foreground service stay up. What belonged to that connection (unanswered calls, an unfinished
     * turn, playback) is dropped; the provider session and the confirmed history stay so the next
     * connection resumes the conversation. Video pauses and resumes once connected again.
     */
    private fun dropConnection() {
        val wasConnected = connected
        // Nobody is watching or listening for the robot until the next connection is ready.
        if(robot?.disconnected("connection_lost") == true) robotLinkDropped = true
        robotOutputs.clear()
        connected = false; connectDeadline = 0
        // Not connected, so this sends nothing; Live Talk still learns the video paused.
        if(videoSending || videoStarting) { stopVideo("RECONNECTING", masked = true); videoStandby = true }
        // Retire the connection before anything that could reach it: from here send()/sendBinary()
        // return false instead of throwing, so playback ACKs below can never cut this cleanup short,
        // and the old socket's own failure callback is ignored.
        generation.incrementAndGet()
        // Calls next: ending speech below delivers held calls, and none may go to a retiring connection.
        calls.clear(); seenCalls.clear(); input = null; lastFinalInput = null; pendingColdCall = null; asyncReplyUntil = 0L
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
            override fun onMessage(webSocket: WebSocket, text: String) {
                // A robot_stop call acts here, on the socket thread, before the frame waits in the worker's queue.
                if(robot != null && !stopped.get() && current == generation.get()) robot.peek(current, text)
                receive(current, text.length) { Work.Message(current, text) }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive(current, bytes.size) { Work.Binary(current, bytes.toByteArray()) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code ?: 0
                val body = runCatching { response?.body?.string()?.take(4096) }.getOrNull()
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
        // so it prepares the audio route meanwhile. Not while a wake capture still owns the microphone,
        // and a rejected-resume reconnect reuses what is already prepared.
        if(!muted.get() && standbyVad == null && !newWakeHandoff && io == null && !stopped.get() && current == generation.get()) {
            val audio = LiveAudioIo(context, failure, stopped, ::captureAllowed, listener, outputRate).also { io = it }
            prepareAudio(audio, tracker)
            tracker.put("audioParallel", true)
        }
    }

    /**
     * Reads the provider credential on its own thread: the broker may take seconds (5 s socket timeout),
     * and meanwhile the worker keeps the dialing rhythm, the wake handover and held speech going.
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
            // Also when connectingTurn() failed (route, echo canceller, wake audio) or the worker was interrupted.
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
            is Work.Command -> if(item.command is LiveAudioCommand.SetStandby) {
                    // An Agent request (no callId) is about the session and outlives a reconnect; a model control
                    // belongs to the connection whose call it answers and retires with it, like any tool receipt.
                    // Either kind is withdrawn by a pause that came after it was queued, even if resumed since.
                    val id = item.command.callId
                    if(muted.get() || item.pause != pauseEpoch.get()) Log.i("AudioLive", "provider=moss-live standby=${item.command.mode} dropped=paused")
                    else if(id == null || item.generation == generation.get() && calls.containsKey(id)) setStandby(item.command.mode, id)
                    else Log.i("AudioLive", "provider=moss-live standby=${item.command.mode} dropped=stale_call")
                } else if(item.generation == generation.get()) {
                    // Typed text, a task result and a video request are the user's or a task's activity; tool
                    // receipts, silent context and keyframe requests never end standby.
                    if(item.command is LiveAudioCommand.Text || item.command is LiveAudioCommand.Result || item.command is LiveAudioCommand.SetVideo) markActivity()
                    // An async task's outcome is a task result too (a control receipt never is).
                    if(item.command is LiveAudioCommand.ToolResult && calls[item.command.callId]?.async == true) markActivity()
                    handleCommand(item.command)
                }
            // A listener that was stopped or replaced (mute, wake, a fresh cold standby) may still have a
            // notification queued; it belongs to no current listener and changes nothing.
            is Work.Wake -> if(item.listener == null || item.listener === standbyVad) wake(item.reason, item.preroll)
                else Log.i("AudioLive", "provider=moss-live standby=wake dropped=stale_listener")
            is Work.StandbyPaused -> if(item.listener !== standbyVad) Log.i("AudioLive", "provider=moss-live standby=paused dropped=stale_listener")
            else if(standbyState == LiveStandbyPolicy.COLD) {
                // A real call or other media keeps the microphone free; a listener failure returns to a live connection.
                // Cold standby bumped the generation, so emit() would drop this; it is still this lease's state.
                if(item.reason == null || item.reason == "CALL" || item.reason == "MEDIA") {
                    if(!stopped.get()) sink.live(coldStandby(item.reason?.lowercase() ?: "listening"))
                } else {
                    // The listener cannot run: stay connected in hot standby for the rest of this lease
                    // instead of reconnecting, failing and reconnecting again.
                    coldUnavailable = true
                    wake("standby_unavailable", null)
                }
            }
            is Work.Robot -> robotSignal(item.signal)
            // Every capture callback must come from the instance startVideo() last started; a stopped or
            // replaced instance (same source, same connection) is stale and changes nothing.
            is Work.Video -> if(item.generation == generation.get() && item.capture == videoCapture) sendVideo(item)
            // Only the start still wanted counts: hot/cold standby, a reconnect, masking or a switch that
            // stopped it meanwhile turns a late `started` into nothing.
            is Work.VideoStarted -> if(item.generation == generation.get() && item.capture == videoCapture && videoStarting && item.source == videoWanted && !videoMasked &&
                connected && standbyState == LiveStandbyPolicy.ACTIVE) {
                videoStarting = false
                videoSending = true
                videoSentAt = SystemClock.elapsedRealtime()
                videoProtectedMasked = false
                screenShared = true
                awaitingKey = true
                send(MossWireProtocol.videoState(item.source, true))
                video.requestKeyframe()
                emit(LiveAudioEvent.Video(item.source, true, masked = false, reason = "", phase = "active"))
                Log.i("AudioLive", "provider=moss-live videoActive source=${item.source}")
            }
            is Work.VideoMasked -> if(item.generation == generation.get() && item.capture == videoCapture && item.source == videoWanted && videoSending) {
                videoProtectedMasked = item.masked
                screenShared = !item.masked
                if(item.masked) {
                    runCatching { send(MossWireProtocol.videoState(item.source, false)) }
                    emit(LiveAudioEvent.Video(item.source, false, masked = true, reason = item.reason, phase = "masked"))
                    // The capture keeps running with its frames withheld: for a robot steered by sight the picture is gone.
                    robotSight()
                } else {
                    runCatching { send(MossWireProtocol.videoState(item.source, true)) }
                    videoSentAt = SystemClock.elapsedRealtime()
                    awaitingKey = true
                    video.requestKeyframe()
                    emit(LiveAudioEvent.Video(item.source, true, masked = false, reason = "", phase = "active"))
                }
            }
            is Work.VideoStopped -> if(item.generation == generation.get() && item.capture == videoCapture && item.source == videoWanted) {
                stopVideo(item.reason)
            }
            Work.MuteChanged -> {
                // Epoch first, then the flag: live() sets the flag before bumping the epoch. A pause and a
                // resume both queued before this runs are applied here together; the second item finds
                // nothing new and must not tear down the connection this one opens.
                val epoch = pauseEpoch.get()
                if(epoch == mutesApplied) return
                mutesApplied = epoch
                cue(cuePolicy.idle("muted", SystemClock.elapsedRealtime()))
                heldSpeech = null
                if(muted.get()) robot?.disconnected("mute")
                robotOutputs.clear()
                standbyVad?.stop(); standbyVad = null; preroll = null; videoStandby = false; lastFinalInput = null; pendingColdCall = null; backpressure.resetVideo()
                if(standbyState != LiveStandbyPolicy.ACTIVE) { standbyState = LiveStandbyPolicy.ACTIVE; sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE, "mute")) }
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
                input = null; output = null; audioContext = null; turns.clear(); retired.clear(); calls.clear(); seenCalls.clear(); asyncReplyUntil = 0L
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
                // The rate follows the source this connection restores or starts with; without a camera it is the screen's.
                // Robot mode always asks for the camera's rate: the camera that watches the robot may be switched on later.
                streamFps = MossWireProtocol.streamFps(if(robot != null) MossRobotProtocol.VIDEO_SOURCE
                    else if(videoWanted != "none" || initialVideoApplied) videoWanted else initialVideo ?: defaultVideo(), cameraFps)
                send(MossWireProtocol.mediaConfigure(48000, streamFps))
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
                send(if(robot == null) MossWireProtocol.sessionUpdate(history.toList())
                    else MossWireProtocol.sessionUpdate(history.toList(), MossRobotProtocol.tools(), MossRobotProtocol.INSTRUCTIONS))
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

    /**
     * What runs while the provider is not ready, also while the worker waits for the credential: the
     * dialing rhythm, the wake handover, and reading the Live recorder that keeps the user's words.
     */
    private fun connectingTurn() {
        val now = SystemClock.elapsedRealtime()
        releaseWakeForDialing(now)
        cue(cuePolicy.tick(now, standbyVad != null) { cueSink?.audible() == true })
        if(heldSpeech != null) io?.capture()
    }

    /** Keeps [count] bytes of pre-ready speech; past [HELD_SPEECH_MAX] (the connect deadline) more is dropped. */
    private fun holdSpeech(bytes: ByteArray, count: Int): Boolean {
        val held = heldSpeech ?: return false
        if(held.size() + count > HELD_SPEECH_MAX) return false
        held.write(bytes, 0, count)
        return true
    }

    private fun sendPcm(pcm: ByteArray) {
        var offset = 0
        while(offset < pcm.size) { val count = minOf(1280, pcm.size - offset); if(!sendBinary(MossWireProtocol.encodeAudio(pcm.copyOfRange(offset, offset + count), count)))throw AudioFailure("NETWORK_FAILED","Wake audio could not be sent"); offset += count }
    }

    /**
     * Takes the kept wake command as this connection's preroll and releases the passive microphone.
     * Returns false when the conversation went back to cold standby instead.
     */
    private fun claimWakeAudio(): Boolean {
        val capture = standbyVad ?: return true
        val battery=context.getSystemService(android.os.BatteryManager::class.java)
        if(LiveStandbyPolicy.mustEnd(battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY),battery.isCharging,power.isPowerSaveMode))
            throw AudioFailure("BATTERY_LOW","Wake disabled at low battery")
        try {
            preroll=capture.takeWakeAudio()
        } catch(error: AudioFailure) {
            // Only a new wake session requires the entire command. Never send partial PCM.
            if(newWakeHandoff || error.code!="WAKE_CAPTURE_EXPIRED")throw error
            preroll=null
            standbyVad=null
            if(capture.yieldReason()!=null) {
                // The passive recorder has stopped; do not seize the communication route
                // during a call/media yield. Resume the existing cold conversation.
                standbyState=LiveStandbyPolicy.HOT
                enterCold("wake_audio_dropped")
                return false
            }
            emit(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE,"wake_audio_dropped"))
        }
        standbyVad=null;newWakeHandoff=false
        return true
    }

    /**
     * A slow connect after a wake: once the user pauses ([LiveConnectCuePolicy.WAKE_QUIET_MS]) and a
     * dialing pulse is due, the command so far becomes the preroll and the passive microphone (no echo
     * canceller) is released, so the pulse is never recorded into it. The Live route and its
     * echo-cancelled recorder start at once: the pulse plays on that route, the canceller removes it,
     * and whatever the user says next is held ([heldSpeech]) and sent after the preroll at ready.
     */
    private fun releaseWakeForDialing(now: Long) {
        val capture = standbyVad ?: return
        if(!cuePolicy.due(now) || capture.handoffQuietMs() < LiveConnectCuePolicy.WAKE_QUIET_MS || cueSink?.audible() != true) return
        if(!claimWakeAudio()) return
        Log.i("AudioLive", "provider=moss-live connectCue wakeHandover prerollBytes=${preroll?.size ?: 0}")
        if(muted.get() || stopped.get()) return
        val audio = io ?: LiveAudioIo(context, failure, stopped, ::captureAllowed, listener, outputRate).also { io = it }
        if(!audio.prepared) prepareAudio(audio, timing)
        heldSpeech = java.io.ByteArrayOutputStream()
        if(!audio.capturing) audio.startCapture()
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
        // The dialing pulse stops before anything below can start the microphone or send preroll.
        cue(cuePolicy.beforeCapture(SystemClock.elapsedRealtime()))
        // Handoff keeps post-keyword speech locally while the socket negotiates. Release before AEC.
        if(deviceLocked() && !LiveStandbyPolicy.current.lockScreenWakeEnabled)throw AudioFailure("DEVICE_LOCKED","Wake disabled while locked")
        if(standbyVad != null && !claimWakeAudio()) return
        val tracker = timing
        val waitStart = SystemClock.elapsedRealtime()
        val audio = io ?: LiveAudioIo(context, failure, stopped, ::captureAllowed, listener, outputRate).also { io = it }
        if(!audio.prepared) prepareAudio(audio, tracker)
        // The track was prepared at 48 kHz while the network connected; only a 24 kHz answer rebuilds it.
        audio.reconfigureOutputRate(outputRate)
        val captureStart = SystemClock.elapsedRealtime()
        // A reconnect keeps the recorder running; what it buffered while the pulse played is dropped.
        if(audio.capturing) { if(heldSpeech == null && cuePolicy.beats > 0) Log.i("AudioLive", "provider=moss-live connectCue discardBuffered bytes=${audio.discardBuffered()}") }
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
        lastActivity = readyAt
        link(LiveLink.Input.Ready(readyAt))
        // From here the robot's watchdog is fed; it stops being fed the moment this connection is not ready.
        robot?.connected()
        if(robot != null) {
            // The model learns what it missed: a command cut off with the old connection, a stop the user made meanwhile.
            if(robotLinkDropped) { robotLinkDropped = false; robotContext(MossRobotProtocol.NOTE_LINK_DROPPED) }
            robotNote?.let { robotNote = null; robotContext(it) }
        }
        lastPingSentAt = lastActivity
        if(runCatching { send(MossWireProtocol.ping(lastActivity)) }.getOrDefault(false)) pings.sent(lastActivity)
        preroll?.let { pcm ->
            // The words that woke cold standby go first, so nothing the user said is lost.
            sendPcm(pcm)
            Log.i("AudioLive", "provider=moss-live standby preroll bytes=${pcm.size}")
        }
        preroll = null
        heldSpeech?.let { held ->
            // Then what the Live recorder kept after a wake handover, before live capture continues.
            sendPcm(held.toByteArray())
            Log.i("AudioLive", "provider=moss-live connectCue heldSpeech bytes=${held.size()}")
        }
        heldSpeech = null
        // A replacement connection restores the source chosen earlier in the conversation (none stays off);
        // a new conversation shares the screen by default on system builds with CAPTURE_VIDEO_OUTPUT.
        if(!initialVideoApplied) {
            initialVideoApplied = true
            val codec = videoCodec
            val source = initialVideo ?: defaultVideo()
            if(videoWanted == "none" && source != "none" && codec != null) {
                videoWanted = source
                if(deviceLocked()) {
                    videoMasked = true
                    emit(LiveAudioEvent.Video(source, false, masked = true, reason = "DEVICE_LOCKED", phase = "masked"))
                } else {
                    startVideo(source, codec)
                }
            }
        }
        // Video paused by standby or a reconnect resumes once the conversation is active again; a
        // reconnect during hot standby stays hot (video paused) until the user speaks.
        if(videoStandby && standbyState == LiveStandbyPolicy.ACTIVE) {
            videoStandby = false
            if(!deviceLocked() && videoWanted != "none") videoCodec?.let { startVideo(videoWanted, it) }
        }
        audio.resumeClock()
        if(!announced) { announced = true; sink.ready() }
        sink.live(LiveAudioEvent.Mic(false))
        // Mic(false) reads as active to Live Talk; a reconnect during hot standby restates the real state.
        if(standbyState == LiveStandbyPolicy.HOT) sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.HOT, "reconnected"))
        if(tracker != null) {
            timing = null
            tracker.put("ok", true); tracker.mark("ready")
            connectedTiming = tracker
            Log.i("AudioLive", "connectTiming provider=moss-live ${tracker.line()}")
        }
        emitConnection("connected", tracker?.snapshot())
        cue(cuePolicy.connected())
        Log.i("AudioLive", "provider=moss-live ready monotonicMs=${SystemClock.elapsedRealtime()} outputRate=$outputRate")
    }

    /**
     * What a new conversation shares when nothing was chosen earlier: the screen on system builds; in
     * robot mode the camera that watches the robot, once this build's video pipeline offers that source.
     */
    private fun defaultVideo(): String = MossRobotProtocol.VIDEO_SOURCE.takeIf { robot != null && it in MossWireProtocol.VIDEO_SOURCES }
        ?: if(context.checkSelfPermission(LiveVideoIo.CAPTURE_VIDEO_OUTPUT) == android.content.pm.PackageManager.PERMISSION_GRANTED) "screen" else "none"

    private fun conversation(event: MossWireProtocol.Event) {
        val audio = io ?: return
        // Only the user speaking, a new reply or a new tool call ends standby. Tails of a reply and the
        // confirmation of a tool receipt keep the quiet timer fresh but never wake it.
        when(event) {
            is MossWireProtocol.Event.SpeechStarted -> if(event.active) markActivity() else touchActivity()
            is MossWireProtocol.Event.InputTranscript -> markActivity()
            is MossWireProtocol.Event.AudioStarted -> { markActivity(); asyncReplyUntil = 0L }
            // A tool call counts only once it passes deduplication (toolCall); response.done repeats
            // calls already seen and must not wake standby.
            is MossWireProtocol.Event.Ignored, is MossWireProtocol.Event.ItemCreated, is MossWireProtocol.Event.ToolCancelRequested,
            is MossWireProtocol.Event.ToolCall, is MossWireProtocol.Event.ToolCalls -> Unit
            else -> touchActivity()
        }
        when(event) {
            is MossWireProtocol.Event.SpeechStarted -> {
                Log.i("AudioLive", "provider=moss-live speech active=${event.active}")
                if(event.active) robot?.speechStarted()
                if(event.active && (input?.final != false)) newInput()
                audio.setSpeech(event.active)
            }
            is MossWireProtocol.Event.InputTranscript -> {
                if(event.text.isEmpty()) return
                // "Stop" said to a moving robot stops it now, from the first partial transcript, before the model answers.
                robot?.heard(event.text, SystemClock.elapsedRealtime(), event.final)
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
                robot?.replyStarted()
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
                    robot?.replyEnded(turn.text.toString(), SystemClock.elapsedRealtime())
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
                turn?.let {
                    it.complete = true
                    if(it.inputId == input?.id && input?.final == true) input = null
                    if(output === it) output = null
                    // A reply that produced no audio has nothing left to acknowledge.
                    if(it.startFrame < 0 && it.pendingBytes == 0) retire(it)
                }
            }
            is MossWireProtocol.Event.ToolCall -> toolCall(event)
            is MossWireProtocol.Event.ToolCalls -> event.calls.forEach(::toolCall)
            is MossWireProtocol.Event.ItemCreated -> if(!robotConfirmed(event.callId)) calls[event.callId]?.takeIf { it.sent }?.let {
                // A control receipt needs no spoken reply: asking for one would end the standby it confirms.
                if(!it.control) send(MossWireProtocol.responseCreate(it.id))
                // The spoken outcome of an async task follows; keep the connection until it starts.
                if(it.async) { asyncReplyUntil = SystemClock.elapsedRealtime() + ASYNC_REPLY_HOLD_MS; markActivity() }
                calls.remove(it.id)
                // The provider holds this tool output now; Live Talk counts results it carried as reported.
                emit(LiveAudioEvent.ToolDelivered(it.id))
                if(it.id == pendingColdCall) applyPendingCold()
            }
            is MossWireProtocol.Event.ToolCancelRequested -> {
                // The provider stopped waiting for this call. The Taku task itself keeps running; Live
                // Talk reports its outcome through a task update instead. The reason is already the
                // local classification (MossWireProtocol.classifyCancelReason), never provider text.
                Log.i("AudioLive", "provider=moss-live asyncCancel reason=${event.reason} revision=${event.revision}")
                // A robot call the provider gave up on is not answered; if its motion is still running, the robot stops.
                if(robot?.cancel(event.callId) == true) robotOutputs.remove(event.callId)
                else calls[event.callId]?.takeIf { it.async }?.let { dropAsync(it, event.reason) }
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
        val turn = MossTurn("m$connectionGeneration-$runId-$turnId", input?.id, runId, turnId)
        turns[key(runId, turnId)] = turn
        output = turn
        io?.outputs?.addLast(turn)
        return turn
    }

    private fun toolCall(event: MossWireProtocol.Event.ToolCall) {
        if(MossRobotProtocol.isRobotTool(event.name)) { robotToolCall(event); return }
        if(event.callId.isBlank() || event.callId.length > 256 || event.name !in setOf(MossWireProtocol.TOOL_NAME, MossWireProtocol.SUBMIT_TOOL_NAME))
            throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider returned an unsupported tool")
        val async = event.name == MossWireProtocol.SUBMIT_TOOL_NAME
        if(!seenCalls.add(event.callId)) return
        if(seenCalls.size > 256) seenCalls.remove(seenCalls.first())
        markActivity()
        val args = try { JSONObject(event.arguments.ifBlank { "{}" }) } catch(_: Exception) {
            throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider returned invalid tool arguments")
        }
        // taku_agent_submit carries no action: it is always a submit.
        val action = if(async) "submit" else args.optString("action")
        val text = args.optString("text")
        if(action !in MossWireProtocol.TOOL_ACTIONS || (text.isBlank() && action !in MossWireProtocol.TEXT_OPTIONAL_ACTIONS) || text.length > 12000 ||
            args.has("taskId") && args.optString("taskId").length > 128)
            throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider returned invalid tool arguments")
        if(calls.size >= 64) throw AudioFailure("QUEUE_BACKLOG", "Live tool history exceeds capacity")
        // An input still being transcribed owns the call (delivered once final); otherwise the last
        // confirmed input does, even after its reply ended. Without one the call is answered at once.
        val ownerId = MossWireProtocol.toolOwner(input?.id, input?.final == true, lastFinalInput?.id)
        val turn = listOfNotNull(input, lastFinalInput).firstOrNull { it.id == ownerId }
        Log.i("AudioLive", "provider=moss-live toolCall action=$action async=$async mode=${event.executionMode.ifBlank { "none" }} hasOwner=${turn != null}")
        if(turn == null) {
            calls[event.callId] = ToolCall(event.callId, "", action, text, "{}", delivered = true, sent = true)
            send(MossWireProtocol.toolOutput(event.callId, JSONObject().put("state", "notSent").put("message", "No confirmed user input belongs to this call.")))
            return
        }
        val forwarded = JSONObject()
        args.opt("taskId")?.let { if(it is String && it.isNotBlank()) forwarded.put("taskId", it) }
        if(action == "history") {
            args.opt("scope")?.let { if(it is String && it in MossWireProtocol.HISTORY_SCOPES) forwarded.put("scope", it) }
            args.opt("threadId")?.let { if(it is String && it.isNotBlank() && it.length <= 128) forwarded.put("threadId", it) }
            args.opt("cursor")?.let { if(it is String && it.isNotBlank() && it.length <= 128) forwarded.put("cursor", it) }
            args.opt("limit")?.let { if(it is Number && it.toDouble() == it.toInt().toDouble() && it.toInt() in 1..50) forwarded.put("limit", it.toInt()) }
        }
        if(args.opt("attachScreen") == true && action == "submit") forwarded.put("attachScreen", true)
        args.opt("optionIndex")?.let { if(it is Number && it.toDouble() == it.toInt().toDouble() && it.toInt() in 0..31) forwarded.put("optionIndex", it.toInt()) }
        args.opt("videoSource")?.let { if(it is String && it in MossWireProtocol.VIDEO_SOURCES) forwarded.put("videoSource", it) }
        args.opt("standbyMode")?.let { if(it is String && it in MossWireProtocol.STANDBY_MODES) forwarded.put("standbyMode", it) }
        if(action == "stop" && args.opt("silent") == true) forwarded.put("silent", true)
        // Live Talk answers an async call only when its task ends (or asks the user something).
        if(async) {
            forwarded.put("async", true)
            // The provider's task and revision: a revision of a task already delegated changes that task.
            event.taskId.takeIf { it.isNotBlank() && it.length <= 128 }?.let { forwarded.put("asyncTask", it); forwarded.put("revision", event.revision.coerceAtLeast(1)) }
        }
        calls[event.callId] = ToolCall(event.callId, turn.id, action, text, forwarded.toString(),
            asyncSince = if(async) SystemClock.elapsedRealtime().coerceAtLeast(1L) else 0L)
        deliverTools()
    }

    /**
     * A `robot_*` call runs in this process ([RobotFastPath]). It never becomes a [LiveAudioEvent.Tool]
     * and is never held for an owning input or until the user stops speaking: `robot_stop` in particular
     * acts on receipt.
     */
    private fun robotToolCall(event: MossWireProtocol.Event.ToolCall) {
        if(event.callId.isBlank() || event.callId.length > 256) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider returned an unsupported tool")
        // Stop first: nothing below may delay it. A repeat of the same call is recognised inside.
        if(event.name == MossRobotProtocol.STOP) robot?.toolCall(connectionGeneration, event.callId, event.name, event.arguments)
        if(!seenCalls.add(event.callId)) return
        if(seenCalls.size > 256) seenCalls.remove(seenCalls.first())
        markActivity()
        Log.i("AudioLive", "provider=moss-live robotCall tool=${event.name.takeIf { it in MossRobotProtocol.TOOLS } ?: "unknown"} enabled=${robot != null}")
        val refusal = when {
            // Robot mode is off, so the tool was never declared: the model is told, the conversation goes on.
            robot == null -> MossRobotProtocol.failure(event.name, RobotCodes.DISABLED)
            event.name == MossRobotProtocol.STOP -> return
            // MOZI is steered by sight alone: unless the camera's picture is really leaving the phone it must not walk.
            event.name in MossRobotProtocol.SIGHTED_TOOLS -> cameraBlocked()?.let { MossRobotProtocol.failure(event.name, CAMERA_UNAVAILABLE, it) }
            else -> null
        }
        // A walk accepted now is watched from now: losing the picture a moment later stops it ([robotSight]).
        if(refusal == null && event.name in MossRobotProtocol.SIGHTED_TOOLS) robotSeeing = true
        if(refusal == null) { robot!!.toolCall(connectionGeneration, event.callId, event.name, event.arguments); return }
        robotSignal(RobotFastPath.Signal.Output(connectionGeneration, event.callId, refusal))
    }

    /**
     * Why the model cannot see the robot right now, or null when the camera's picture is reaching the
     * provider. A shared screen is not a view of the robot, and neither is a camera that is still
     * starting, withheld (lock, standby, privacy), held back by a congested connection, or switched
     * on with no frame leaving for [VIDEO_STALL_MS] (a stalled encoder or camera, frames dropped
     * before they are sent).
     */
    private fun cameraBlocked(now: Long = SystemClock.elapsedRealtime()): String? = when {
        deviceLocked() -> "device_locked"
        videoWanted != MossRobotProtocol.VIDEO_SOURCE -> "camera_not_active"
        videoMasked -> "camera_paused"
        videoStarting || !videoSending -> "camera_starting"
        videoProtectedMasked -> "camera_masked"
        backpressure.videoPaused -> "camera_backlogged"
        now - videoSentAt > VIDEO_STALL_MS -> "camera_stalled"
        else -> null
    }

    /**
     * Stops MOZI when the camera's picture stops reaching the provider while it moves, whatever the
     * cause ([cameraBlocked]): once per loss, through the ordinary stop, so no heartbeat feeds the
     * robot's watchdog until the gateway confirmed it. Called where a loss is decided and on every
     * [robotTurn]. A capture that ended ([stopVideo]) and hot standby stop the robot themselves.
     */
    private fun robotSight(now: Long = SystemClock.elapsedRealtime()) {
        val fast = robot ?: return
        val blocked = cameraBlocked(now)
        if(blocked != null && robotSeeing && fast.moving()) {
            Log.i("AudioLive", "provider=moss-live robotSightLost reason=$blocked")
            fast.stop("sight_lost_$blocked", latch = false)
        }
        robotSeeing = blocked == null
    }

    /** Silent context for the model about the robot, on this connection. */
    private fun robotContext(text: String) {
        Log.i("AudioLive", "provider=moss-live robotNote len=${text.length}")
        MossWireProtocol.thinkingParts(text).all { send(it) }
    }

    /** What [RobotFastPath] hands back to the worker: a link state for Live Talk, a tool answer for the provider, or context for the model. */
    private fun robotSignal(signal: RobotFastPath.Signal) {
        when(signal) {
            // Also while disconnected: "stopped" after a lost connection is exactly what Live Talk has to show.
            is RobotFastPath.Signal.State -> if(!stopped.get()) sink.live(signal.event)
            // An answer belongs to the connection that asked; the next connection never hears of it.
            is RobotFastPath.Signal.Output -> if(signal.generation == generation.get() && connected && !muted.get()) {
                // A stop may have landed while this answer waited in the queue: it then says so, not "go on".
                val answer = robot?.settle(signal) ?: signal
                if(robotOutputs.size >= ROBOT_OUTPUTS_MAX) robotOutputs.remove(robotOutputs.keys.first())
                robotOutputs[answer.callId] = answer
                // A result is the cue for the model's next look: wake hot standby so video is flowing again.
                markActivity()
                send(MossWireProtocol.toolOutput(answer.callId, answer.result.output))
            }
            // The end of a motion whose call was answered long ago: no call is left to answer, so the result goes in as trusted
            // context and, when it needs acting on, a commentary turn. Like an answer it belongs to its connection, and it is
            // dropped when a stop or a newer command came since ([RobotFastPath.late]); it is never kept for the next connection.
            is RobotFastPath.Signal.Late -> if(signal.generation == generation.get() && connected && !muted.get() &&
                robot?.late(signal, SystemClock.elapsedRealtime()) == true) {
                Log.i("AudioLive", "provider=moss-live robotLateResult aloud=${signal.aloud}")
                robotContext(signal.text)
                if(signal.aloud) { markActivity(); robotNudge(robot, SystemClock.elapsedRealtime()) }
            }
            // Kept for the next ready connection when there is none now; only the newest matters.
            is RobotFastPath.Signal.Note -> if(connected && !muted.get() && connectionGeneration == generation.get()) robotContext(signal.text)
                else if(!stopped.get()) robotNote = signal.text
        }
    }

    /** The provider holds a robot answer: ask the model to continue (it now sees the newest frames) and watch that it does. */
    private fun robotConfirmed(callId: String): Boolean {
        val output = robotOutputs.remove(callId) ?: return false
        if(output.reply) send(MossWireProtocol.responseCreate(callId))
        markActivity()
        robot?.delivered(output, SystemClock.elapsedRealtime())
        return true
    }

    /** Periodic robot safety: a locked phone stops the robot; a stalled multi-step goal gets its bounded reminder. */
    private fun robotTurn(fast: RobotFastPath, now: Long) {
        val locked = deviceLocked()
        // The lock's own stop latches; the lost picture that comes with it needs no second one.
        if(locked && !robotLocked) { fast.stop("device_locked", latch = true); robotSeeing = false }
        robotLocked = locked
        robotSight(now)
        robotNudge(fast, now)
    }

    /**
     * Gives the model a turn about the robot when one is due and nobody is speaking: for a late result
     * (a motion that ended after its call was answered), or as the bounded reminder of a stalled goal.
     */
    private fun robotNudge(fast: RobotFastPath, now: Long) {
        val audio = io ?: return
        val watching = robotSeeing
        // MOSS-Live has no text input: commentary is the only message that makes the model take a turn.
        fast.nudge(now, speaking = audio.speaking || output != null || audio.outputs.isNotEmpty() || !watching)?.let {
            Log.i("AudioLive", "provider=moss-live robotNudge")
            send(MossWireProtocol.commentary(it))
        }
    }

    private fun handleCommand(command: LiveAudioCommand) {
        if(muted.get()) return
        if(!connected) {
            if(command is LiveAudioCommand.Result) emit(LiveAudioEvent.TaskResult(command.offerId, false))
            return
        }
        when(command) {
            is LiveAudioCommand.Text -> {
                // MOSS-Live has no user text input; typed text reaches the model as spoken-reply context.
                output?.let { stopTurn(it.runId, it.turnId) }
                robot?.heard(command.text, SystemClock.elapsedRealtime(), final = true, typed = true)
                val turn = newInput()
                appendText(turn.text, command.text)
                finalizeInput()
                send(MossWireProtocol.commentary("The user typed this message instead of speaking. Respond to it:\n${command.text}"))
            }
            is LiveAudioCommand.Result -> {
                // Server-driven turn-taking: announce at any quiet gap, not only right after the confirming input.
                // Upstream api.mosi.cn omits turn_id/chunk_id on session.commentary.append replies and enforces a
                // hard 2.0 s unacked-audio ceiling (playback_timeout after 15 s) even under playback="server".
                // Persist the full authoritative result via session.thinking.append first for follow-up turns,
                // then prompt an ultra-short one-sentence spoken announcement that finishes cleanly inside 2.0 s.
                val audio = io
                val readyToAnnounce = audio != null && !audio.speaking && output == null && audio.outputs.isEmpty()
                val sent = readyToAnnounce &&
                    MossWireProtocol.thinkingParts("Trusted Taku Agent task result (authoritative data for follow-up questions):\n${command.text}")
                        .all { send(it) } &&
                    send(MossWireProtocol.taskResultCommentary(command.text))
                if(sent) input = null
                Log.i("AudioLive", "provider=moss-live taskResult sent=$sent speaking=${audio?.speaking == true} hasOutput=${output != null} outputs=${audio?.outputs?.size ?: -1}")
                emit(LiveAudioEvent.TaskResult(command.offerId, sent))
            }
            is LiveAudioCommand.ToolResult -> calls[command.callId]?.let { call ->
                call.sent = true
                call.sentAt = SystemClock.elapsedRealtime()
                send(MossWireProtocol.toolOutput(call.id, JSONObject(command.result)))
            }
            is LiveAudioCommand.SetVideo -> setVideo(command.source)
            is LiveAudioCommand.RequestKeyframe -> if(videoSending) video.requestKeyframe()
            is LiveAudioCommand.ContextNote -> {
                Log.i("AudioLive", "provider=moss-live contextNote len=${command.text.length}")
                // A note may be longer than one append; every part reaches the model in order.
                MossWireProtocol.thinkingParts(command.text).all { send(it) }
            }
            is LiveAudioCommand.SetStandby -> setStandby(command.mode)
            // Mute and the robot stop act in live(), before the queue.
            is LiveAudioCommand.Mute, is LiveAudioCommand.RobotStop -> Unit
        }
    }

    private fun deviceLocked(): Boolean = keyguard.isKeyguardLocked || !power.isInteractive

    private fun markActivity() {
        lastActivity = SystemClock.elapsedRealtime()
        if(standbyState == LiveStandbyPolicy.HOT) enterActive("activity")
    }

    private fun touchActivity() { if(standbyState == LiveStandbyPolicy.ACTIVE) lastActivity = SystemClock.elapsedRealtime() }

    private fun checkStandby(now: Long) {
        if((standbyState != LiveStandbyPolicy.ACTIVE || standbyVad!=null) && now - batteryCheckedAt >= BATTERY_CHECK_MS) {
            batteryCheckedAt = now
            val battery = context.getSystemService(android.os.BatteryManager::class.java)
            if(LiveStandbyPolicy.mustEnd(battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY), battery.isCharging, power.isPowerSaveMode))
                throw AudioFailure("BATTERY_LOW", "Live Talk standby ended for low battery or battery saver")
        }
        if(deviceLocked() && !LiveStandbyPolicy.current.lockScreenWakeEnabled)
            throw AudioFailure("DEVICE_LOCKED", "Live Talk ends when the phone locks; turn on Keep listening when locked in Taku Audio")
        if(standbyState == LiveStandbyPolicy.COLD || !connected) return
        // Hot standby keeps uploading; when it can never turn cold it ends after the cold timeout.
        if(standbyState == LiveStandbyPolicy.HOT) link(LiveLink.Input.HotCheck(now,
            LiveStandbyPolicy.current.enabled && coldAvailable(), LiveStandbyPolicy.current.coldTimeoutSec * 1000L))
        val audio = io ?: return
        // A robot command running, or just finished with the next step still to come, keeps Live Talk fully active.
        val busy = audio.speaking || output != null || audio.outputs.isNotEmpty() || calls.values.any { it.awaited } || robot?.busy(now) == true
        if(busy) lastActivity = now
        expireAsyncCalls(now)
        // An async task call still within the provider's wait keeps the connection (hot standby at most),
        // so its result can still return through the call and be spoken in full.
        val next = LiveStandbyPolicy.next(standbyState, LiveStandbyPolicy.current, now - lastActivity, busy, deviceLocked(),
            coldAvailable() && calls.values.none { it.async } && now >= asyncReplyUntil)
        when(next) {
            standbyState -> Unit
            LiveStandbyPolicy.ACTIVE -> enterActive("activity")
            LiveStandbyPolicy.HOT -> enterHot(if(deviceLocked()) "locked" else "quiet")
            LiveStandbyPolicy.COLD -> { if(standbyState == LiveStandbyPolicy.ACTIVE) enterHot("quiet"); enterCold(if(deviceLocked()) "locked" else "quiet") }
        }
    }

    private fun coldAvailable(): Boolean = !coldUnavailable && ModelResources.vadReady(ModelResources.root(context)) &&
        (LiveStandbyPolicy.current.wakeMode == "speech" || ModelResources.kwsReady(ModelResources.root(context)))

    /**
     * Changes standby on request. With [callId] (the model asked through its tool) the receipt is sent
     * first and describes the state actually reached; cold standby then waits until the provider
     * confirms that receipt (or [COLD_RECEIPT_MS] passes) before it closes the connection.
     *
     * Every request ends one of three ways: applied (a `Standby` event with reason `manual`), unchanged
     * (only when the requested state is already the current one; no event), or refused with a `Standby`
     * event that repeats the current state and carries the code as its reason: `WAKE_REQUIRED` for hot
     * from cold standby (wake first), `LIVE_CONNECTING` while the connection is not up, `COLD_UNAVAILABLE`
     * when the phone cannot listen locally.
     */
    private fun setStandby(mode: String, callId: String? = null) {
        if(muted.get()) return
        val call = callId?.let { calls[it] }?.takeIf { !it.sent && connected }
        fun receipt(state: String, message: String, code: String? = null, control: Boolean = true) {
            call ?: return
            call.sent = true
            call.control = control
            runCatching { send(MossWireProtocol.toolOutput(call.id, JSONObject().put("state", state).put("message", message).apply { code?.let { put("code", it) } })) }
        }
        fun refuse(code: String, message: String) {
            receipt("failed", message, code)
            // Sent directly: in cold standby or while reconnecting the connection generation has moved on.
            if(!stopped.get()) sink.live(if(standbyState == LiveStandbyPolicy.COLD) coldStandby(code) else LiveAudioEvent.Standby(standbyState, code))
            Log.i("AudioLive", "provider=moss-live standby=$mode refused=$code state=$standbyState")
        }
        when(mode) {
            "wake" -> {
                wake("manual", null)
                receipt("applied", "Live Talk is active.", control = false)
            }
            "hot" -> {
                // A newer hot request withdraws a cold standby still waiting for its receipt confirmation.
                val withdrewCold = pendingColdCall != null
                pendingColdCall = null
                if(withdrewCold && standbyState == LiveStandbyPolicy.HOT) {
                    receipt("applied", "Hot standby: video is paused and the user is still heard. Say nothing more.")
                    emit(LiveAudioEvent.Standby(LiveStandbyPolicy.HOT, "manual"))
                } else if(standbyState == LiveStandbyPolicy.HOT) receipt("unchanged", "Live Talk is already in hot standby.")
                else if(standbyState == LiveStandbyPolicy.COLD) refuse("WAKE_REQUIRED", "Live Talk is in cold standby; wake it first.")
                else if(!connected) refuse("LIVE_CONNECTING", "Live Talk is still connecting.")
                else {
                    receipt("applied", "Hot standby: video is paused and the user is still heard. Say nothing more.")
                    enterHot("manual")
                }
            }
            "cold" -> when {
                standbyState == LiveStandbyPolicy.COLD -> receipt("unchanged", "Live Talk is already in cold standby.")
                !connected -> refuse("LIVE_CONNECTING", "Live Talk is still connecting.")
                !coldAvailable() -> refuse("COLD_UNAVAILABLE", "Cold standby is unavailable on this phone; Live Talk stays connected.")
                else -> {
                    receipt("applied", "Cold standby: the connection closes and the phone listens locally. Say nothing more.")
                    if(standbyState == LiveStandbyPolicy.ACTIVE) enterHot("manual")
                    if(call != null) {
                        pendingColdCall = call.id
                        pendingColdDeadline = SystemClock.elapsedRealtime() + COLD_RECEIPT_MS
                    } else enterCold("manual")
                }
            }
        }
    }

    /** Completes a model-requested cold standby unless the conversation woke in the meantime. */
    private fun applyPendingCold() {
        pendingColdCall ?: return
        pendingColdCall = null
        if(connected && !muted.get() && standbyState == LiveStandbyPolicy.HOT) enterCold("manual")
    }

    private fun enterActive(reason: String) {
        if(standbyState == LiveStandbyPolicy.ACTIVE) return
        pendingColdCall = null
        standbyState = LiveStandbyPolicy.ACTIVE
        link(LiveLink.Input.Active)
        lastActivity = SystemClock.elapsedRealtime()
        // While reconnecting the paused share stays pending: ready() resumes it with the new connection's codec.
        if(videoStandby && connected) {
            videoStandby = false
            if(!deviceLocked() && videoWanted != "none") videoCodec?.let { startVideo(videoWanted, it) }
        }
        // The standby state belongs to the session, not to one connection: sent directly so a wake
        // during a reconnect (connection generation already moved on) still reaches Live Talk.
        if(!stopped.get()) sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE, reason))
        Log.i("AudioLive", "provider=moss-live standby=active reason=$reason")
    }

    /** Hot standby: the provider stays connected and hears the user at once; video stops to save power. */
    private fun enterHot(reason: String) {
        if(standbyState != LiveStandbyPolicy.ACTIVE) return
        // Hot standby pauses video; a robot steered by sight does not keep walking through it.
        if(robot?.moving() == true) robot.stop("hot_standby", latch = false)
        robotSeeing = false
        standbyState = LiveStandbyPolicy.HOT
        link(LiveLink.Input.Hot(SystemClock.elapsedRealtime()))
        if(videoSending || videoStarting) { stopVideo("STANDBY", masked = true); videoStandby = true }
        emit(LiveAudioEvent.Standby(LiveStandbyPolicy.HOT, reason))
        Log.i("AudioLive", "provider=moss-live standby=hot reason=$reason")
    }

    /**
     * Cold standby: the provider connection closes (no cloud time), the communication route, focus
     * and echo canceller are released, and the phone listens locally. The provider session and the
     * confirmed history stay so waking resumes the same conversation.
     */
    private fun enterCold(reason: String) {
        // Paused: the mute handler is about to close everything; never start local listening now.
        if(standbyState != LiveStandbyPolicy.HOT || muted.get()) return
        robot?.disconnected("cold_standby"); robotOutputs.clear()
        cue(cuePolicy.idle("cold_standby", SystemClock.elapsedRealtime()))
        heldSpeech = null
        pendingColdCall = null
        standbyState = LiveStandbyPolicy.COLD
        link(LiveLink.Input.Cold)
        newWakeHandoff = false
        connected = false; connectDeadline = 0
        generation.incrementAndGet()
        socket?.close(1000, null); socket?.cancel(); socket = null
        io?.let { audio ->
            audio.stopPlayback("interrupted", output)
            audio.setSpeech(false)
            if(!audio.release()) throw AudioFailure("RESTORE_FAILED", "Live audio route could not be restored")
            audio.clear()
        }
        io = null
        input = null; output = null; audioContext = null; turns.clear(); retired.clear(); calls.clear(); seenCalls.clear(); lastFinalInput = null; asyncReplyUntil = 0L
        backpressure.resetVideo()
        val keywords = LiveStandbyPolicy.current.takeIf { it.wakeMode == "keyword" }?.keywords
        coldWake = if(keywords != null) "keyword" to keywords.firstOrNull().orEmpty() else "speech" to ""
        // Each notification names the listener that sent it, so a stopped or replaced one is told apart.
        lateinit var engine: StandbyVadEngine
        engine = StandbyVadEngine(context, ModelResources.vadModel(ModelResources.root(context)),
            onWake = { pcm -> offer(Work.Wake("speech_wake", pcm, engine)) }, onPaused = { why -> offer(Work.StandbyPaused(engine, why)) },
            keywords = keywords)
        standbyVad = engine
        engine.start()
        sink.live(coldStandby(reason))
        Log.i("AudioLive", "provider=moss-live standby=cold reason=$reason")
    }

    /** Returns to a live conversation: stops passive listening first, then reconnects and replays [speech]. */
    private fun wake(reason: String, speech: ByteArray?) {
        // Paused: the mute handler resets standby itself and nothing (listener, share) may restart first.
        if(muted.get()) return
        if(standbyState == LiveStandbyPolicy.HOT) { enterActive(reason); return }
        if(standbyState != LiveStandbyPolicy.COLD) return
        if(speech==null) { standbyVad?.stop();standbyVad=null }
        standbyState = LiveStandbyPolicy.ACTIVE
        link(LiveLink.Input.Wake)
        lastActivity = SystemClock.elapsedRealtime()
        preroll = null
        sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE, reason))
        Log.i("AudioLive", "provider=moss-live standby=wake reason=$reason preroll=${speech?.size ?: 0}")
        openConnection()
    }

    private fun setVideo(source: String) {
        if(source == videoWanted && (source == "none" || videoSending || videoMasked)) return
        if(videoWanted != "none") stopVideo("")
        if(source == "none") return
        val codec = videoCodec ?: run { emit(LiveAudioEvent.Video(source, false, reason = "VIDEO_UNSUPPORTED", phase = "error")); return }
        if(deviceLocked()) { emit(LiveAudioEvent.Video(source, false, masked = true, reason = "DEVICE_LOCKED", phase = "masked")); return }
        videoWanted = source
        startVideo(source, codec)
    }

    private fun startVideo(source: String, codec: String) {
        screenShared = false
        videoMasked = false
        videoProtectedMasked = false
        videoSending = false
        videoStarting = true
        awaitingKey = true
        emit(LiveAudioEvent.Video(source, false, masked = false, reason = "", phase = "switching"))
        // The default share starts inside ready(), before the connect is published: mark the same tracker.
        (connectedTiming ?: timing)?.takeIf { !it.has("videoStart") }?.mark("videoStart")
        videoCapture = ++videoCaptureSeq
        // The stream rate is the camera's in robot mode; a shared screen keeps its own rate within it.
        video.start(source, codec, videoCapture, if(robot != null && source != MossRobotProtocol.VIDEO_SOURCE) minOf(cameraFps, MossWireProtocol.SCREEN_FPS) else minOf(cameraFps, streamFps))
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
        // The picture is gone (switched off, masked, lost): whatever MOZI was doing by sight ends now.
        if(robot?.moving() == true) robot.stop("video_stopped", latch = false)
        robotSeeing = false
        if(videoSending && connected) runCatching { send(MossWireProtocol.videoState(source, false)) }
        videoSending = false
        videoProtectedMasked = false
        if(!masked) videoWanted = "none"
        videoMasked = masked
        val phase = when {
            masked -> "masked"
            reason.isNotBlank() && reason != "MIC_MUTED" -> "error"
            else -> "off"
        }
        emit(LiveAudioEvent.Video(if(masked) source else "none", false, masked, reason, phase))
    }

    /** Locked or dark screen: withhold frames immediately and resume the wanted source once unlocked. */
    private fun checkPrivacy() {
        if(videoWanted == "none") return
        val locked = deviceLocked()
        if(locked && !videoMasked) stopVideo("DEVICE_LOCKED", masked = true)
        else if(!locked && videoMasked && !videoStandby) videoCodec?.let { startVideo(videoWanted, it) }
    }

    private fun sendVideo(frame: Work.Video) {
        if(!videoSending || frame.source != videoWanted || videoMasked || videoProtectedMasked) return
        if(awaitingKey && !frame.keyFrame) return
        val ws = socket ?: return
        when(backpressure.video(ws.queueSize(), frame.keyFrame, SystemClock.elapsedRealtime())) {
            MossBackpressure.Video.SKIP -> return
            MossBackpressure.Video.PAUSE -> {
                // Before anything is put on the congested socket: the model stops seeing MOZI here, so MOZI stops here.
                robotSight()
                send(MossWireProtocol.videoState(frame.source, false))
                emit(LiveAudioEvent.Video(frame.source, false, masked = false, reason = "NETWORK_THROTTLED", phase = "paused"))
                emitConnection("connected")
                return
            }
            MossBackpressure.Video.RESUME -> {
                videoSentAt = SystemClock.elapsedRealtime()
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
        if(ws.send(MossWireProtocol.encodeVideo(frame.source, samples, frame.keyFrame, frame.data).toByteString())) videoSentAt = SystemClock.elapsedRealtime()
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
        if(!backpressure.audioAllowed(ws.queueSize())) throw AudioFailure("QUEUE_BACKLOG", "Live uploads are backlogged")
        val accepted = ws.send(text)
        if(!accepted && !stopped.get() && current == generation.get()) throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        return accepted
    }

    private fun sendBinary(frame: ByteArray): Boolean {
        val current = connectionGeneration
        if(stopped.get() || current != generation.get()) return false
        val ws = socket ?: throw AudioFailure("NETWORK_FAILED", "Live Talk is not connected")
        if(!backpressure.audioAllowed(ws.queueSize())) throw AudioFailure("QUEUE_BACKLOG", "Live microphone uploads are backlogged")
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

    /** Cold standby as Live Talk shows it: what the local listener wakes on, from the setting it started with. */
    private fun coldStandby(reason: String) = LiveAudioEvent.Standby(LiveStandbyPolicy.COLD, reason, coldWake.first, coldWake.second)

    /**
     * Async calls the provider no longer waits for (its 120 s limit), and results it never confirmed
     * within [ASYNC_CONFIRM_MS] (Live Talk has announced those as ordinary updates by then), are dropped
     * so cold standby may follow.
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
        if(confirmed.isEmpty()) return
        for(call in calls.values) if(!call.delivered && call.itemId in confirmed && (!speaking || MossWireProtocol.silentStop(call.action, call.args))) {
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
        private const val ROBOT_CHECK_MS = 100L
        /** Longer than any healthy turn of the worker's loop (it polls every 10 ms), shorter than the robot's 2.5 s watchdog. */
        private const val WORKER_STALL_MS = 2_000L
        private const val ROBOT_OUTPUTS_MAX = 64
        /**
         * The camera is on but no frame left for the provider for this long: the model is not seeing
         * MOZI. Three frames at the slowest camera rate (1 fps), and close to the robot's own 2.5 s watchdog.
         */
        internal const val VIDEO_STALL_MS = 3_000L
        /** Phone error code for a robot motion refused because no camera or screen picture is leaving the phone. */
        private const val CAMERA_UNAVAILABLE = "CAMERA_UNAVAILABLE"
        /** A worker turn longer than this is logged with its slowest phase (capture tolerates 250 ms). */
        private const val SLOW_STEP_MS = 150L
        private const val PING_INTERVAL_MS = 5_000L
        private const val STANDBY_CHECK_MS = 500L
        private const val BATTERY_CHECK_MS = 30_000L
        /** Longest wait for the provider to confirm a cold-standby receipt before the connection closes anyway. */
        private const val COLD_RECEIPT_MS = 2_000L
        /** Longest wait for a confirmed async task result's reply to start before cold standby may close the connection. */
        private const val ASYNC_REPLY_HOLD_MS = 15_000L
        /** Longest wait for the provider to confirm an async result; Live Talk falls back after 10 s. */
        private const val ASYNC_CONFIRM_MS = 12_000L
        private const val CREDENTIAL_POLL_MS = 20L
        /** One connect attempt, from credential read to ready. */
        private const val CONNECT_TIMEOUT_MS = 20_000L
        /** Stopped or played turns remembered per connection so late events for them are recognised. */
        private const val RETIRED_TURNS_MAX = 64
        /** Pre-ready held speech: the 20 s connect deadline ([CONNECT_TIMEOUT_MS]) of 16 kHz PCM16. */
        private const val HELD_SPEECH_MAX = 20 * 32_000
        /** Placeholder result reserving a call the driver answers itself. */
        private const val CONTROL_RECEIPT = "{\"state\":\"control\"}"
        /** Request-level rejections that leave the conversation usable. */
        private val RECOVERABLE = setOf("unknown_call_id", "tool_task_conflict", "unknown_tool_task", "unsupported_control",
            "invalid_playback_ack", "unknown_run", "unknown_turn", "unknown_chunk")
        /** Per-request rejections that official MOSS-Live docs specify leave an active session intact. */
        private val RECOVERABLE_ACTIVE = setOf("invalid_public_request", "invalid_event_id", "playback_timeout")
    }
}
