// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

/** Sends frames under a permission that can be withdrawn. Pixels stay in memory the frame refers to. */
interface VideoTrackPublisher {
    /**
     * Permits frames of a new epoch and no other, and returns its number. Numbers only grow. They are given out here, so
     * that a withdrawal from another thread comes either before the permission or after it, never in between. Once the
     * peer has ended the number permits nothing.
     */
    fun permit(): Long
    fun publish(frame: FrameHandle): SendResult
    /** Withdraws the permission: frames of every epoch so far are never encoded after this returns. */
    fun revoke()
}

/** An I420 picture in memory owned by whoever captured it; [release] runs once, when no one needs the pixels. */
class FrameHandle(
    val id: Long,
    val epoch: Long,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val capturedAtNs: Long,
    /** Opaque to the transport contract: whatever the platform side can pass between processes. */
    val pixels: Any,
    private val onRelease: (Long) -> Unit,
) {
    private val released = java.util.concurrent.atomic.AtomicBoolean()
    fun release() { if(released.compareAndSet(false, true)) onRelease(id) }

    companion object {
        /** Tightly packed Y, U and V planes. Odd sizes round the chroma planes up. */
        fun bytes(width: Int, height: Int): Int = width * height + 2 * ((width + 1) / 2) * ((height + 1) / 2)
    }
}

/**
 * The sender's side of the permission: refuses stale frames and lets one frame at a time through, so
 * a slow encoder drops pictures instead of queueing old ones.
 */
class FrameGate(private val media: SharedMedia, private val deliver: (FrameHandle) -> Unit) : VideoTrackPublisher {
    private val lock = Any()
    private var highest = NONE
    private var ended = false
    private var inFlight: FrameHandle? = null

    override fun permit(): Long = synchronized(lock) {
        highest++
        // The peer can end on another thread before whoever drives it hears of that.
        if(!ended) media.videoEpoch = highest
        highest
    }

    override fun revoke() = synchronized(lock) { media.videoEpoch = NONE }

    /** Ownership passes only with ACCEPTED; a refused frame is released here. */
    override fun publish(frame: FrameHandle): SendResult {
        val result = synchronized(lock) {
            when {
                frame.epoch != media.videoEpoch -> SendResult.STALE
                inFlight != null -> SendResult.BACKPRESSURE
                else -> { inFlight = frame; SendResult.ACCEPTED }
            }
        }
        if(result == SendResult.ACCEPTED) deliver(frame) else frame.release()
        return result
    }

    fun acknowledge(id: Long) {
        synchronized(lock) { inFlight?.takeIf { it.id == id }?.also { inFlight = null } }?.release()
    }

    fun close() {
        synchronized(lock) { ended = true; revoke(); inFlight.also { inFlight = null } }?.release()
    }

    companion object {
        /** Below every epoch. */
        const val NONE = 0L
    }
}
