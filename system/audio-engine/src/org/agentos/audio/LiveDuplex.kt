// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Live Talk duplex policy. Full duplex needs a working acoustic echo canceller; without one the
 * microphone would hear the reply and interrupt itself. Turn-taking keeps the session open but
 * only listens between replies: capture is drained and dropped while a reply is queued or playing
 * and for [TAIL_MS] after it, so the speaker tail is never uploaded as user speech.
 * Pure state; [LiveAudioIo] owns it on the driver worker thread.
 */
internal class LiveDuplex {
    var mode = FULL
        private set
    var reason: String? = null
        private set
    private var replyAt = Long.MIN_VALUE

    /** Starts a new capture lease; [aecAvailable] is the same check the status screen shows. */
    fun begin(aecAvailable: Boolean) {
        mode = FULL; reason = null; replyAt = Long.MIN_VALUE
        if(!aecAvailable) degrade(AEC_UNAVAILABLE)
    }

    /** Switches to turn-taking once; returns true only on the change so callers report it once. */
    fun degrade(why: String): Boolean {
        if(mode == TURN_TAKING) return false
        mode = TURN_TAKING; reason = why
        return true
    }

    /**
     * Whether captured audio may be uploaded and checked for speech at [now]. While it may not,
     * [drop] runs so speech detected before the reply neither stays "speaking" through it nor
     * fires on the first frame after the tail.
     */
    fun listens(replyPending: Boolean, now: Long, drop: () -> Unit = {}): Boolean {
        if(mode == FULL) return true
        if(replyPending) replyAt = now
        val open = !replyPending && (replyAt == Long.MIN_VALUE || now - replyAt >= TAIL_MS)
        if(!open) drop()
        return open
    }

    fun event() = LiveAudioEvent.Duplex(mode, reason)

    companion object {
        const val FULL = "full-duplex"
        const val TURN_TAKING = "turn-taking"
        const val TAIL_MS = 400L
        /** The device exposes no AEC effect. */
        const val AEC_UNAVAILABLE = "AEC_UNAVAILABLE"
        /** An AEC effect exists but could not be created or enabled for this capture session. */
        const val AEC_ENABLE_FAILED = "AEC_ENABLE_FAILED"
        /** AEC was working and stopped during the session. */
        const val AEC_STOPPED = "AEC_STOPPED"
    }
}
