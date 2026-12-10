// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Upload backpressure for a provider that takes video as whole pictures on the socket that also carries
 * the microphone and the tool answers (Gemini Live). The socket sends in the order it was given and a
 * message cannot be taken back, so a picture holds up everything queued behind it for as long as it
 * takes to send. Two rules keep that harmless.
 *
 * How large a picture may be ([budget]). While a picture is being sent the microphone keeps producing,
 * and what it produces waits behind the picture. A picture is admitted only when that wait stays within
 * [holdMax] bytes of audio, half of what the microphone is allowed: with the connection sending `R`
 * bytes a second and the microphone producing `A`, a picture of `holdMax * R / A` bytes does that. `R`
 * is measured from how fast earlier pictures left (the slowest of the last [SAMPLES]); until one has
 * been measured the connection is taken to carry the microphone and nothing more, so the first
 * pictures are small ([holdMax] bytes) and they grow as the connection shows what it can do. The
 * capture is told the budget and compresses to it; a picture over it is dropped.
 *
 * When a picture may go ([video]). One at a time, and only while the queue is all but empty (the
 * connection keeps up). A picture that may not go is dropped, never queued: the next one is newer.
 *
 * The bytes of the picture still waiting are not counted as microphone backlog ([audioAllowed]): this
 * class is told of every message that goes in ([sent]), so it knows how much of the picture is left.
 * Without a picture the session ends for a backlog when more than [audioMax] bytes wait, as it always
 * did. A picture delays what is queued behind it (a tool answer too) by its own sending time, about
 * half a second on a connection that only just carries the microphone.
 *
 * A connection can slow down after a picture was admitted on what it did before. The audio that then
 * piles up behind that picture is the picture's doing, so it is forgiven, within a bound in bytes and
 * in time. While the picture is on its way, up to [extraMax] more bytes may wait. When it has left,
 * what it left waiting (again at most [extraMax]) stays forgiven on top of the limit for as long as a
 * connection draining it at [MIN_DRAIN] bytes a second would need, and no longer; after that the limit
 * is [audioMax] again. A backlog that passes the bound, or is not back under the limit by then, ends
 * the session: that connection does not carry the microphone.
 *
 * The socket counts a message in full until all of it is written. A tool answer that is being written
 * therefore still counts whole while the audio produced meanwhile is added on top, so during the
 * forgiven time the bound also holds one control message (the largest queued since the picture, at
 * most [CONTROL_RESERVE]). Nothing here compares one reading of the queue with the last: a reading
 * that steps up while a long message is written is not taken for a connection getting worse.
 *
 * The forgiveness and the largest picture belong together ([frameLimit]). On any connection that still
 * carries the microphone, no more audio is produced while a picture is sent than the picture has
 * bytes. So a picture is never larger than what may wait in all ([audioMax] plus [extraMax]) less what
 * may already wait when it goes in ([gate]) and a reserve for tool answers: however much the connection
 * slows down under the largest picture, as long as it carries the microphone at all, the session lasts.
 *
 * Worker thread only. Times are elapsed-realtime milliseconds.
 */
internal class LiveFrameBackpressure(private val audioMax: Long = AUDIO_MAX, private val gate: Long = VIDEO_GATE, private val holdMax: Long = HOLD_MAX,
    private val extraMax: Long = EXTRA_MAX,
    /** The largest picture ever admitted, however fast the connection was measured; see [frameLimit]. */
    private val frameMax: Int = frameLimit(audioMax, extraMax, gate)) {
    /** Bytes handed to the socket on this connection. */
    private var enqueued = 0L
    /** Where the last picture ends in that count; 0 once it has left. */
    private var pictureEnd = 0L
    private var pictureBytes = 0L
    /** The picture being timed: when it went in, and how many bytes the socket had sent by then. */
    private var timedAt = 0L
    private var timedFrom = 0L
    private var timing = false
    /** Bytes that are not the picture's, queued since the picture in flight went in. */
    private var behind = 0L
    /** Until when the backlog a picture left behind is forgiven, and how much of it; 0 when none is. */
    private var reliefUntil = 0L
    private var reliefBytes = 0L
    /** The largest message that is not a picture queued since the last picture went in, at most [CONTROL_RESERVE]: it may be the one being written. */
    private var written = 0L
    /** How fast the last pictures left, bytes a second, newest last. */
    private val rates = ArrayDeque<Long>()
    /** What everything but pictures adds to the queue, bytes a second: measured over [RATE_WINDOW_MS] windows. */
    private var audioRate = AUDIO_RATE
    private var windowAt = 0L
    private var windowBytes = 0L
    /** Pictures dropped since the last one that left. */
    var dropped = 0
        private set

    /** How many of the [queued] bytes are the last picture's: what of it lies beyond the bytes the socket has sent. */
    private fun picture(queued: Long, now: Long): Long {
        val left = if(queued <= 0L) 0L else (pictureEnd - (enqueued - queued)).coerceIn(0L, minOf(pictureBytes, queued))
        if(left == 0L) {
            if(timing) {
                // The picture has left: what the socket sent since it went in, over the time that took, is what the connection carries.
                timing = false
                val bytes = (enqueued - queued) - timedFrom
                val elapsed = (now - timedAt).coerceAtLeast(MIN_SAMPLE_MS)
                if(bytes > 0L) { rates.addLast(bytes * 1000L / elapsed); if(rates.size > SAMPLES) rates.removeFirst() }
            }
            if(pictureBytes > 0L) {
                // What the picture left waiting is forgiven for the time it takes to drain at the slowest rate that still counts as carrying on.
                reliefBytes = minOf(queued.coerceAtLeast(0L), extraMax)
                reliefUntil = if(queued > 0L) now + queued * 1000L / MIN_DRAIN else 0L
                if(reliefUntil == 0L) written = 0L
            }
            pictureEnd = 0L; pictureBytes = 0L; behind = 0L
        }
        return left
    }

    /** Whether microphone audio or a control message may be sent with [queued] bytes waiting; false ends the session (`QUEUE_BACKLOG`). */
    fun audioAllowed(queued: Long, now: Long): Boolean {
        val left = picture(queued, now)
        // A picture is on its way: what queued up behind it since is forgiven, up to the bound.
        if(left > 0L) return queued - left <= audioMax + minOf(behind, extraMax)
        if(reliefUntil != 0L) {
            // The backlog a picture left behind: forgiven within the bound until its time is up.
            if(now <= reliefUntil) return queued <= audioMax + reliefBytes + written
            reliefUntil = 0L; reliefBytes = 0L; written = 0L
        }
        return queued <= audioMax
    }

    /**
     * The largest picture, in bytes as sent, that may go next: one whose sending keeps the audio waiting behind it within
     * [holdMax]. Never below [holdMax] itself (a connection that carries the microphone sends that much in the time the
     * microphone produces it) and never above the frame limit.
     */
    fun budget(): Int {
        val least = minOf(holdMax, frameMax.toLong())
        val rate = rates.minOrNull() ?: return least.toInt()
        return (holdMax * rate / audioRate.coerceAtLeast(1L)).coerceIn(least, frameMax.toLong()).toInt()
    }

    /** Whether a picture of [size] bytes may be sent now; false drops it. */
    fun video(queued: Long, size: Int, now: Long): Boolean {
        if(picture(queued, now) > 0L || queued > gate || size > budget()) { dropped++; return false }
        dropped = 0
        return true
    }

    /** The socket took a message of [bytes] bytes (UTF-8, as it counts them) with [queued] waiting before it; [picture]: it is a picture. */
    fun sent(bytes: Long, picture: Boolean, queued: Long, now: Long) {
        if(picture) {
            written = 0L
            timing = true; timedAt = now; timedFrom = enqueued - queued
            enqueued += bytes
            pictureEnd = enqueued; pictureBytes = bytes
            return
        }
        enqueued += bytes
        if(pictureBytes > 0L) behind += bytes
        if(pictureBytes > 0L || reliefUntil != 0L) written = maxOf(written, minOf(bytes, CONTROL_RESERVE))
        if(windowAt == 0L) windowAt = now
        windowBytes += bytes
        if(now - windowAt >= RATE_WINDOW_MS) {
            audioRate = (windowBytes * 1000L / (now - windowAt)).coerceIn(AUDIO_RATE_MIN, AUDIO_RATE_MAX)
            windowAt = now; windowBytes = 0L
        }
    }

    /** A new connection: nothing is queued and nothing is known about how fast it sends. */
    fun reset() {
        enqueued = 0L; pictureEnd = 0L; pictureBytes = 0L; timing = false; rates.clear(); behind = 0L; reliefUntil = 0L; reliefBytes = 0L; written = 0L
        audioRate = AUDIO_RATE; windowAt = 0L; windowBytes = 0L; dropped = 0
    }

    companion object {
        /** The microphone backlog a Live session survives: 1.5 s of 16 kHz PCM16, as before video existed. */
        const val AUDIO_MAX = 48_000L
        /** A picture goes out only while less than this waits: a few audio messages at most, so the connection is keeping up. */
        const val VIDEO_GATE = 8_000L
        /** Room kept for tool answers and other control messages queued behind the largest picture. */
        const val CONTROL_RESERVE = 16_000L
        /**
         * The largest picture, in bytes as sent, that a connection which slows down to just carrying the microphone
         * still survives: everything that may wait, less what may wait already and the control reserve.
         */
        fun frameLimit(audioMax: Long = AUDIO_MAX, extraMax: Long = EXTRA_MAX, gate: Long = VIDEO_GATE): Int =
            (audioMax + extraMax - gate - CONTROL_RESERVE).coerceAtLeast(0L).toInt()
        /** The audio that may wait behind one picture: half the microphone's allowance, so the other half is left for the connection's own hiccups. */
        const val HOLD_MAX = 24_000L
        /** The most audio forgiven behind a picture beyond [AUDIO_MAX]: as much again, about a second and a half of microphone. */
        const val EXTRA_MAX = 48_000L
        /** The slowest a connection may drain the backlog a picture left behind and still be forgiven it: bytes a second. */
        const val MIN_DRAIN = 500L
        /** 16 kHz PCM16 as base64 in JSON, about what the microphone adds a second, until it has been measured. */
        const val AUDIO_RATE = 46_500L
        private const val AUDIO_RATE_MIN = 16_000L
        private const val AUDIO_RATE_MAX = 96_000L
        private const val RATE_WINDOW_MS = 1_000L
        /** Pictures whose sending speed is remembered; the slowest decides. */
        private const val SAMPLES = 3
        /** A picture that left faster than this is timed as this: the worker looks at the queue only every few milliseconds. */
        private const val MIN_SAMPLE_MS = 20L

        /** The picture file size (bytes before base64 and the JSON around it) that fits a [wire] budget. */
        fun fileBytes(wire: Int): Int = ((wire - WIRE_OVERHEAD).coerceAtLeast(0).toLong() * 3 / 4).toInt()
        /** The JSON around a picture's base64. */
        const val WIRE_OVERHEAD = 96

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
