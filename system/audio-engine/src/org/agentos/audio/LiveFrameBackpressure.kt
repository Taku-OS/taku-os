// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Upload backpressure for a provider that takes video as whole pictures on the socket that also carries
 * the microphone and the tool answers (Gemini Live). The socket reports one number, the bytes it has
 * not sent yet, and a single picture is larger than the whole backlog the microphone is allowed.
 *
 * So the picture is kept apart from that allowance. The socket sends in the order it was given, and
 * this class is told of every message that goes in ([sent]), so it knows how much of the last picture
 * is still waiting: exactly those bytes are not counted as backlog. At most one picture waits at a
 * time, and one goes in only while the queue is all but empty (the connection keeps up). A picture that
 * may not go is dropped, never queued: the next one is newer anyway. A congested connection therefore
 * loses pictures and nothing else, and the session ends for a backlog exactly when the microphone and
 * control traffic alone exceeds [audioMax], as it does without video.
 *
 * Worker thread only.
 */
internal class LiveFrameBackpressure(private val audioMax: Long = AUDIO_MAX, private val gate: Long = VIDEO_GATE, private val frameMax: Int = FRAME_MAX) {
    /** Bytes handed to the socket since its queue was last seen empty. */
    private var enqueued = 0L
    /** Where the last picture ends in that count; 0 when none was sent since. */
    private var pictureEnd = 0L
    private var pictureBytes = 0L
    /** Pictures dropped since the last one that left. */
    var dropped = 0
        private set

    /** How many of the [queued] bytes are the last picture's: what of it lies beyond the bytes the socket has sent. */
    private fun picture(queued: Long): Long {
        // An empty queue has sent everything: the count starts again, so a miscount never carries over.
        if(queued <= 0L) { enqueued = 0L; pictureEnd = 0L; pictureBytes = 0L; return 0L }
        return (pictureEnd - (enqueued - queued)).coerceIn(0L, minOf(pictureBytes, queued))
    }

    /** Whether microphone audio or a control message may be sent with [queued] bytes waiting; false ends the session (`QUEUE_BACKLOG`). */
    fun audioAllowed(queued: Long): Boolean = queued - picture(queued) <= audioMax

    /** Whether a picture of [size] bytes may be sent now; false drops it. */
    fun video(queued: Long, size: Int): Boolean {
        if(picture(queued) > 0L || queued > gate || size > frameMax) { dropped++; return false }
        dropped = 0
        return true
    }

    /** The socket took a message of [bytes] bytes (UTF-8, as it counts them); [picture]: it is a picture. */
    fun sent(bytes: Long, picture: Boolean) {
        enqueued += bytes
        if(picture) { pictureEnd = enqueued; pictureBytes = bytes }
    }

    fun reset() { enqueued = 0L; pictureEnd = 0L; pictureBytes = 0L; dropped = 0 }

    companion object {
        /** The microphone backlog a Live session survives: 1.5 s of 16 kHz PCM16, as before video existed. */
        const val AUDIO_MAX = 48_000L
        /** A picture goes out only while less than this waits: a few audio messages at most, so the connection is keeping up. */
        const val VIDEO_GATE = 8_000L
        /** A picture larger than this (base64, as sent) is not a 640 px JPEG any more and is dropped. */
        const val FRAME_MAX = 400_000

        /** The UTF-8 length of [text], which is what a WebSocket counts for a text message. */
        fun utf8(text: String): Long {
            var bytes = 0L; var i = 0
            while(i < text.length) {
                val c = text[i]
                bytes += when {
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> { i++; 4 }
                    else -> 3
                }
                i++
            }
            return bytes
        }
    }
}
