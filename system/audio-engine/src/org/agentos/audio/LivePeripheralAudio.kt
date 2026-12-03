// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.util.Log
import java.io.IOException
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * The microphone, speaker and camera of an external board, in place of the phone's own, for one
 * Live Talk lease (`taku-live-peripheral/1`, see [LivePeripheralProtocol]). The phone keeps the
 * conversation; this only moves media. Microphone blocks arrive in provider format and go to
 * [LiveAudioListener.upload]; replies are sent one turn at a time and the board's receipts, issued
 * when audio has left its speaker, drive the same callbacks [LiveAudioIo] makes from its own
 * playback position. Losing the link ends the session: it never falls back to the phone's microphone.
 */
internal class LivePeripheralAudio(
    private val config: LivePeripheralConfig,
    private val failure: AtomicReference<String?>,
    private val stopped: AtomicBoolean,
    private val allowed: () -> Boolean,
    private val listener: LiveAudioListener,
    private val outputSampleRate: Int,
    /** The provider accepted H.264, the only codec a board sends. */
    private val video: Boolean,
    private val camera: Camera,
) : LiveAudioDevice {
    /** The board's camera, reported on the driver's worker thread. */
    interface Camera {
        fun started()
        /** One encoded frame; [captureSamples] is its capture time on the board's microphone sample clock. */
        fun frame(captureSamples: Long, keyFrame: Boolean, data: ByteArray)
        fun stopped(reason: String)
    }

    private class Chunk(val id: String, val bytes: ByteArray, val ack: PlaybackChunkAck?)
    private class Reply(val turn: LiveOutputTurn, val name: String) {
        val queued = ArrayDeque<Chunk>()
        val sent = HashMap<String, Chunk>()
        var begun = false
        var ended = false
    }

    override val outputs = ArrayDeque<LiveOutputTurn>()
    override var speaking = false
        private set
    override var capturedFrames = 0L
        private set
    override var uploadedFrames = 0L
        private set
    override var playbackFrames = 0L
        private set
    override val active get() = socket != null && !closed.get()

    private val closed = AtomicBoolean()
    private val inbound = LinkedBlockingQueue<LivePeripheralSocket.Message>(INBOUND_CAPACITY)
    @Volatile private var socket: LivePeripheralSocket? = null
    private var reader: Thread? = null
    private val replies = IdentityHashMap<LiveOutputTurn, Reply>()
    private val names = HashMap<String, Reply>()
    private var counter = 0L
    /** Reply audio accepted from the provider that has not left the board's speaker yet. */
    private var unplayedBytes = 0
    private var stopping = false
    private var stoppedMs: Long? = null
    private var boardCamera = false
    private var cameraWanted = false
    private var lastMedia = 0L
    private var meterFrames = 0
    private var meterSquares = 0.0

    override fun start() {
        val link = LivePeripheralSocket.connect(config, CONNECT_TIMEOUT_MS)
        socket = link
        val ready = try {
            link.sendText(LivePeripheralProtocol.hello(outputSampleRate, video))
            when(val first = link.read(CONNECT_TIMEOUT_MS)) {
                is LivePeripheralSocket.Message.Text -> LivePeripheralProtocol.parse(first.text)
                else -> throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "The Live peripheral did not announce its devices")
            }
        } catch(error: IOException) {
            throw AudioFailure("PERIPHERAL_UNAVAILABLE", "The Live peripheral did not become ready (${error.javaClass.simpleName})")
        }
        if(ready is LivePeripheralProtocol.Event.Failure) {
            Log.w("AudioLive", "peripheral refused code=${ready.code.take(40)}")
            throw AudioFailure(if(ready.code == "RESOURCE_BUSY") "PERIPHERAL_BUSY" else "PERIPHERAL_UNAVAILABLE", "The Live peripheral could not open its devices")
        }
        if(ready !is LivePeripheralProtocol.Event.Ready) throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "The Live peripheral did not announce its devices")
        boardCamera = video && ready.camera && "h264" in ready.videoCodecs
        if(!allowed()) { stopNow(); return }
        reader = Thread({ receive(link) }, "audio-live-peripheral").also { it.isDaemon = true; it.start() }
        send(LivePeripheralProtocol.mic(true))
        resumeClock()
        Log.i("AudioLive", "peripheralReady device=${ready.device.take(40)} aec=${ready.aec} camera=$boardCamera outputRate=$outputSampleRate")
    }

    private fun receive(link: LivePeripheralSocket) {
        try {
            while(!closed.get()) {
                val message = link.read() ?: break
                if(!inbound.offer(message)) { if(!closed.get()) failure.compareAndSet(null, "QUEUE_BACKLOG"); return }
            }
        } catch(_: IOException) {
        }
        if(!closed.get() && !stopped.get()) failure.compareAndSet(null, "PERIPHERAL_LINK_LOST")
    }

    override fun stopNow() {
        closed.set(true)
        socket?.close()
    }

    override fun resumeClock() { lastMedia = now() }

    /** Handles everything the board has sent: microphone blocks, camera frames and playback receipts. */
    override fun capture() {
        if(!active) return
        // The board streams microphone blocks continuously (silence while it guards against echo).
        if(now() - lastMedia > SILENT_LINK_MS) throw AudioFailure("PERIPHERAL_LINK_LOST", "The Live peripheral stopped sending audio")
        repeat(DRAIN_LIMIT) { handle(inbound.poll() ?: return) }
    }

    private fun handle(message: LivePeripheralSocket.Message) {
        when(message) {
            is LivePeripheralSocket.Message.Binary -> when(val media = LivePeripheralProtocol.media(message.bytes)) {
                is LivePeripheralProtocol.Media.Audio -> {
                    lastMedia = now()
                    capturedFrames += media.samples
                    val pcm = media.frame.copyOfRange(1, media.frame.size)
                    meter(pcm)
                    if(allowed() && listener.upload(pcm, pcm.size)) uploadedFrames += media.samples
                }
                is LivePeripheralProtocol.Media.Video -> if(cameraWanted)
                    camera.frame(media.captureSamples, media.keyFrame, media.frame.copyOfRange(LivePeripheralProtocol.VIDEO_HEADER, media.frame.size))
            }
            is LivePeripheralSocket.Message.Text -> when(val event = LivePeripheralProtocol.parse(message.text)) {
                is LivePeripheralProtocol.Event.ChunkPlayed -> names[event.turn]?.sent?.remove(event.chunk)?.let { chunk ->
                    unplayedBytes -= chunk.bytes.size
                    playbackFrames += chunk.bytes.size / 2
                    chunk.ack?.let(listener::chunkPlayed)
                }
                // A reply that finishes while it is being stopped is reported as stopped, like the phone's own playback.
                is LivePeripheralProtocol.Event.PlaybackDone -> if(!stopping) names[event.turn]?.let(::finish)
                is LivePeripheralProtocol.Event.PlaybackStopped -> if(stopping) stoppedMs = event.playedMs
                is LivePeripheralProtocol.Event.VideoState -> if(cameraWanted) {
                    if(event.enabled) camera.started()
                    else { cameraWanted = false; camera.stopped(event.reason.ifBlank { "CAMERA_UNAVAILABLE" }) }
                }
                is LivePeripheralProtocol.Event.Failure -> {
                    Log.w("AudioLive", "peripheral error code=${event.code.take(40)}")
                    throw AudioFailure("PERIPHERAL_FAILED", "The Live peripheral reported a device failure")
                }
                is LivePeripheralProtocol.Event.Ready, is LivePeripheralProtocol.Event.Pong -> Unit
            }
        }
    }

    private fun meter(pcm: ByteArray) {
        for(i in 0 until pcm.size / 2) {
            val sample = ((pcm[i * 2].toInt() and 255) or (pcm[i * 2 + 1].toInt() shl 8)).toShort().toDouble()
            meterSquares += sample * sample
        }
        meterFrames += pcm.size / 2
        if(meterFrames < 1600) return
        val level = ((20 * log10(maxOf(sqrt(meterSquares / meterFrames), 1.0) / 32768) + 60) / 60).toFloat().coerceIn(0f, 1f)
        if(allowed()) listener.level(level, meterFrames)
        meterFrames = 0; meterSquares = 0.0
    }

    override fun setSpeech(active: Boolean) {
        if(speaking == active) return
        speaking = active
        listener.emit(LiveAudioEvent.Speech(active))
        listener.speechChanged(active)
    }

    override fun enqueue(turn: LiveOutputTurn, bytes: ByteArray, ack: PlaybackChunkAck?) {
        if(bytes.size % 2 != 0) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live PCM is not aligned")
        if(!active) throw AudioFailure("PLAYBACK_FAILED", "Live output is unavailable")
        if(unplayedBytes + bytes.size > outputSampleRate * 2 * 8) throw AudioFailure("QUEUE_BACKLOG", "Live playback exceeds eight seconds")
        if(bytes.isEmpty() && ack == null) return
        if(turn !in outputs) outputs.addLast(turn)
        val reply = replies.getOrPut(turn) { Reply(turn, "t${++counter}").also { names[it.name] = it } }
        reply.queued.addLast(Chunk("c${++counter}", bytes, ack))
        unplayedBytes += bytes.size
        turn.pendingBytes += bytes.size
    }

    /** Sends the oldest reply to the board; the next one starts only after the board reports this one done. */
    override fun play() {
        if(!allowed() || !active) return
        while(true) {
            val turn = outputs.peekFirst() ?: return
            val reply = replies[turn]
            if(reply == null || !reply.begun && reply.queued.isEmpty()) {
                // No audio yet. A reply that completed without any is done here; the board never heard of it.
                if(!turn.complete) return
                outputs.removeFirst()
                reply?.let(::forget)
                if(!turn.interrupted) {
                    listener.emit(LiveAudioEvent.ResponseDone(turn.id, turn.inputId ?: ""))
                    if(turn.final) listener.remember(turn)
                }
                continue
            }
            if(!reply.begun) { reply.begun = true; send(LivePeripheralProtocol.playbackBegin(reply.name)) }
            while(true) {
                val chunk = reply.queued.pollFirst() ?: break
                reply.sent[chunk.id] = chunk
                send(LivePeripheralProtocol.playbackChunk(reply.name, chunk.id, chunk.bytes.size))
                sendBinary(chunk.bytes)
                turn.pendingBytes -= chunk.bytes.size
                if(turn.startFrame < 0) turn.startFrame = 0
                if(!turn.speaking && chunk.bytes.isNotEmpty()) {
                    turn.speaking = true
                    listener.emit(LiveAudioEvent.Playback(turn.id, "speaking"))
                    Log.i("AudioLive", "peripheralFirstChunk responseId=${turn.id}")
                }
            }
            if(turn.complete && !reply.ended) { reply.ended = true; send(LivePeripheralProtocol.playbackEnd(reply.name)) }
            return
        }
    }

    /** The board played a whole reply. */
    private fun finish(reply: Reply) {
        val turn = reply.turn
        forget(reply)
        outputs.remove(turn)
        if(turn.interrupted) return
        if(turn.speaking) {
            listener.emit(LiveAudioEvent.Playback(turn.id, "stopped"))
            listener.turnPlayed(turn)
        } else listener.emit(LiveAudioEvent.ResponseDone(turn.id, turn.inputId ?: ""))
        if(turn.final) listener.remember(turn)
    }

    private fun forget(reply: Reply) {
        for(chunk in reply.queued) unplayedBytes -= chunk.bytes.size
        for(chunk in reply.sent.values) unplayedBytes -= chunk.bytes.size
        replies.remove(reply.turn)
        names.remove(reply.name)
    }

    override fun stopPlayback(state: String, current: LiveOutputTurn?): Long {
        val audible = outputs.firstOrNull { it.speaking && !it.interrupted } ?: current
        val playing = outputs.peekFirst()?.let(replies::get)?.takeIf { it.begun }
        var playedMs = 0L
        if(playing != null && active) {
            // The board acknowledges the chunks it finished, then says how far into the next one it got.
            stopping = true; stoppedMs = null
            try {
                send(LivePeripheralProtocol.playbackStop(playing.name))
                val deadline = now() + STOP_TIMEOUT_MS
                while(stoppedMs == null && active && failure.get() == null) {
                    val wait = deadline - now()
                    if(wait <= 0) break
                    inbound.poll(wait, TimeUnit.MILLISECONDS)?.let(::handle)
                }
            } finally { stopping = false }
            if(stoppedMs == null) Log.w("AudioLive", "peripheral playbackStop unanswered")
            if(playing.turn === audible) playedMs = stoppedMs ?: 0L
            Log.i("AudioLive", "peripheralPlaybackStop state=$state playedMs=$playedMs")
        }
        for(turn in outputs) {
            turn.pendingBytes = 0
            if(!turn.interrupted) {
                turn.interrupted = true
                if(turn.speaking) listener.emit(LiveAudioEvent.Playback(turn.id, state))
            }
        }
        current?.interrupted = true
        clear()
        return playedMs
    }

    override fun clear() { outputs.clear(); replies.clear(); names.clear(); unplayedBytes = 0 }

    /** Asks the board for its camera; the answer arrives through [Camera]. */
    fun startCamera() {
        if(!boardCamera || !active) { cameraWanted = false; camera.stopped(if(video) "CAMERA_UNAVAILABLE" else "VIDEO_UNSUPPORTED"); return }
        cameraWanted = true
        send(LivePeripheralProtocol.video(true))
    }

    fun stopCamera() {
        if(!cameraWanted) return
        cameraWanted = false
        if(active) runCatching { send(LivePeripheralProtocol.video(false)) }
    }

    fun requestKeyframe() { if(cameraWanted && active) send(LivePeripheralProtocol.keyframe()) }

    override fun release(): Boolean {
        stopNow()
        reader?.let { thread -> runCatching { thread.join(RELEASE_JOIN_MS) } }
        reader = null; socket = null
        inbound.clear()
        cameraWanted = false
        return true
    }

    private fun send(text: String) = transmit { it.sendText(text) }
    private fun sendBinary(bytes: ByteArray) = transmit { it.sendBinary(bytes) }

    private inline fun transmit(write: (LivePeripheralSocket) -> Unit) {
        val link = socket?.takeUnless { closed.get() } ?: return
        try { write(link) } catch(_: IOException) {
            if(!closed.get()) throw AudioFailure("PERIPHERAL_LINK_LOST", "The Live peripheral link closed")
        }
    }

    private fun now() = System.nanoTime() / 1_000_000

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val INBOUND_CAPACITY = 1024
        const val DRAIN_LIMIT = 64
        /** Microphone blocks are 40 ms apart; this long without one means the link is gone. */
        const val SILENT_LINK_MS = 3_000L
        const val STOP_TIMEOUT_MS = 500L
        const val RELEASE_JOIN_MS = 500L
    }
}
