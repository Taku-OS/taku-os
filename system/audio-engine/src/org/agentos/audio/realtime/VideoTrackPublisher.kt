// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

/** Sends frames under a permission that can be withdrawn. Pixels stay in memory the frame refers to. */
interface VideoTrackPublisher {
    /** Permits frames captured under [epoch] and no other. Epochs only grow. Without effect once the peer has ended. */
    fun permit(epoch: Long)
    fun publish(frame: FrameHandle): SendResult
    /** Withdraws the permission: frames up to and including [epoch] are never encoded after this returns. */
    fun revoke(epoch: Long)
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
    private var highest = 0L
    private var inFlight: FrameHandle? = null

    override fun permit(epoch: Long) = synchronized(lock) {
        // The peer can end on another thread before whoever drives it hears of that.
        if(highest == ENDED) return@synchronized
        require(epoch > highest) { "Epoch $epoch was already used" }
        highest = epoch
        media.videoEpoch = epoch
    }

    override fun revoke(epoch: Long) = synchronized(lock) {
        highest = maxOf(highest, epoch)
        if(media.videoEpoch <= epoch) media.videoEpoch = NONE
    }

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
        revoke(ENDED)
        synchronized(lock) { inFlight.also { inFlight = null } }?.release()
    }

    companion object {
        const val NONE = 0L
        /** Above every epoch, so nothing can be permitted after it. */
        private const val ENDED = Long.MAX_VALUE
    }
}
