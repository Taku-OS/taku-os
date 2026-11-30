package org.agentos.audio

/** Bounds provider bursts while letting the PSTN track drain at its own rate. */
internal class CallPlaybackQueue {
    private var lastPlayedFrames = 0L
    private var lastProgressAtMs: Long? = null

    fun checkEnqueue(pendingBytes: Long, incomingBytes: Int) {
        val nextPending = pendingBytes + incomingBytes
        if (nextPending > MAX_PENDING_BYTES) {
            throw AudioFailure("QUEUE_BACKLOG", "Call playback exceeds sixteen seconds (pendingBytes=$nextPending)")
        }
    }

    fun observe(pendingBytes: Long, playedFrames: Long, nowMs: Long) {
        if (pendingBytes == 0L) {
            reset()
            return
        }
        val previousProgress = lastProgressAtMs
        if (previousProgress == null || playedFrames > lastPlayedFrames) {
            lastPlayedFrames = playedFrames
            lastProgressAtMs = nowMs
        } else if (nowMs - previousProgress >= STALL_TIMEOUT_MS) {
            throw AudioFailure("QUEUE_BACKLOG", "Call playback stopped advancing (pendingBytes=$pendingBytes)")
        }
    }

    fun reset() {
        lastPlayedFrames = 0
        lastProgressAtMs = null
    }

    private companion object {
        const val MAX_PENDING_BYTES = 24_000 * 2 * 16
        const val STALL_TIMEOUT_MS = 5_000L
    }
}
