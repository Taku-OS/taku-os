// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

/** What the engine asks of the process that hosts the native peer. Nothing asked after [release] has any effect. */
interface PeerWorker {
    fun prepare(spec: PeerSpec, media: SharedMedia)
    fun createOffer(deadlineMs: Long)
    fun setAnswer(sdp: String)
    fun send(message: DataFrame)
    fun publish(frame: FrameHandle)
    fun sampleStats()
    /** Closes the peer, if the process is still there, and lets go of the process. Called exactly once. */
    fun release()
    /** Ends a process that no longer answers. */
    fun kill()
}

/** What comes back. Calls arrive on the events thread. */
interface PeerWorkerEvents {
    fun onFrameClock(apartMs: Long)
    fun onLocalOffer(sdp: String)
    fun onIceState(state: IceState)
    fun onChannelOpen()
    fun onData(message: DataFrame)
    fun onDataSent(bytes: Int)
    fun onFrameReleased(id: Long)
    fun onStats(stats: PeerStats)
    fun onAudioStarved(starvedMs: Long)
    fun onFailed(reason: CloseReason, detail: String?)
}

/**
 * The engine's side of a peer that lives in another process. It owns the shared memory, the bounds on
 * what may be queued, and the single end of the session: a request, a failure and the death of the
 * process all release the same things, once, and the owner hears about it once.
 */
class IsolatedPeerTransport(
    private val media: SharedMedia,
    connect: (PeerWorkerEvents) -> PeerWorker,
    /** The events thread. Also runs deadlines. */
    private val post: (delayMs: Long, task: () -> Unit) -> Unit,
) : WebRtcPeerTransport {
    private enum class State { NEW, PREPARED, OFFERING, OFFERED, CLOSED }

    private val lock = Any()
    private var state = State.NEW
    private var closedBy = CloseReason.REQUESTED
    private var channelOpen = false
    private var unsentBytes = 0
    private lateinit var events: PeerEvents
    private val gate = FrameGate(media) { frame -> worker.publish(frame) }
    private val worker: PeerWorker = connect(Incoming())

    override val audio: ExternalAudioSink get() = media
    override val video: VideoTrackPublisher get() = gate

    override fun prepare(spec: PeerSpec, events: PeerEvents) {
        require(spec.audio.sampleRate == media.sampleRate) { "The peer and its audio must share one sample rate" }
        val closed = synchronized(lock) {
            check(!::events.isInitialized) { "A peer transport serves one connection" }
            this.events = events
            (state == State.CLOSED).also { if(!it) state = State.PREPARED }
        }
        // The call was hung up while it was being set up. The owner still hears about its end once.
        if(closed) post(0) { events.onClosed(closedBy, null) } else worker.prepare(spec, media)
    }

    override fun createOffer(deadlineMs: Long) {
        if(!advance(State.PREPARED, State.OFFERING)) return
        worker.createOffer(deadlineMs)
        // The worker keeps the deadline itself; this one only fires when it is stuck in native code.
        post(deadlineMs + WORKER_GRACE_MS) {
            if(synchronized(lock) { state == State.OFFERING }) { worker.kill(); finish(CloseReason.OFFER_TIMEOUT, "worker did not answer") }
        }
    }

    override fun setAnswer(sdp: String) {
        if(synchronized(lock) { state == State.OFFERED }) worker.setAnswer(sdp)
    }

    override fun send(message: DataFrame): SendResult {
        if(message.bytes.size > DataFrame.MAX_BYTES) return SendResult.TOO_LARGE
        synchronized(lock) {
            if(!channelOpen) return SendResult.NOT_OPEN
            if(unsentBytes + message.bytes.size > MAX_UNSENT_BYTES) return SendResult.BACKPRESSURE
            unsentBytes += message.bytes.size
        }
        worker.send(message)
        return SendResult.ACCEPTED
    }

    override fun sampleStats() {
        if(synchronized(lock) { state != State.NEW && state != State.CLOSED }) worker.sampleStats()
    }

    override fun close(reason: CloseReason) = finish(reason, null)

    private fun advance(from: State, to: State): Boolean = synchronized(lock) { (state == from).also { if(it) state = to } }

    private fun finish(reason: CloseReason, detail: String?) {
        val prepared = synchronized(lock) {
            if(state == State.CLOSED) return
            val prepared = state != State.NEW
            state = State.CLOSED
            closedBy = reason
            channelOpen = false
            prepared
        }
        // Permissions go first: nothing queued may leave the phone while the rest is being torn down.
        media.setActive(false)
        gate.close()
        worker.release()
        if(prepared) post(0) { events.onClosed(reason, detail) }
    }

    private inner class Incoming : PeerWorkerEvents {
        private inline fun live(deliver: PeerEvents.() -> Unit) {
            if(synchronized(lock) { state != State.NEW && state != State.CLOSED }) events.deliver()
        }

        override fun onFrameClock(apartMs: Long) = live { onFrameClock(apartMs) }
        override fun onLocalOffer(sdp: String) { if(advance(State.OFFERING, State.OFFERED)) events.onLocalOffer(sdp) }
        override fun onIceState(state: IceState) = live { onIceState(state) }
        override fun onChannelOpen() {
            synchronized(lock) { channelOpen = state != State.CLOSED }
            live { onChannelOpen() }
        }
        override fun onData(message: DataFrame) = live { onData(message) }
        override fun onDataSent(bytes: Int) { synchronized(lock) { unsentBytes -= bytes } }
        override fun onFrameReleased(id: Long) = gate.acknowledge(id)
        override fun onStats(stats: PeerStats) = live { onStats(stats) }
        override fun onAudioStarved(starvedMs: Long) = live { onAudioStarved(starvedMs) }
        override fun onFailed(reason: CloseReason, detail: String?) = finish(reason, detail)
    }

    private companion object {
        const val WORKER_GRACE_MS = 1_000L
        const val MAX_UNSENT_BYTES = 256 * 1024
    }
}
