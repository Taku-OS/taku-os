// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** A socket as the driver sees it: messages go in, leave in order, and only the total still waiting is known. */
private class Socket(val pressure: LiveFrameBackpressure) {
    private val queue = ArrayDeque<Pair<Boolean, Long>>()
    val queued: Long get() = queue.sumOf { it.second }
    val audio: Long get() = queue.filter { !it.first }.sumOf { it.second }
    val pictures: Int get() = queue.count { it.first }
    /** Null when the session ends with `QUEUE_BACKLOG`, else true. */
    fun audio(bytes: Long): Boolean { if(!pressure.audioAllowed(queued)) return false; queue.addLast(false to bytes); pressure.sent(bytes, picture = false); return true }
    fun picture(bytes: Int): Boolean { if(!pressure.video(queued, bytes)) return false; queue.addLast(true to bytes.toLong()); pressure.sent(bytes.toLong(), picture = true); return true }
    /** The network takes [bytes] off the front; a message may leave in parts. */
    fun drain(bytes: Long) {
        var left = bytes
        while(left > 0 && queue.isNotEmpty()) {
            val (picture, size) = queue.removeFirst()
            if(size > left) { queue.addFirst(picture to size - left); left = 0 } else left -= size
        }
    }
}

/** Picture backpressure on a socket shared with the microphone: pictures are dropped, the microphone's allowance is untouched. */
fun main() {
    val audioMax = LiveFrameBackpressure.AUDIO_MAX; val gate = LiveFrameBackpressure.VIDEO_GATE
    // Without video the rule is the old one: more than 48000 queued bytes end the session.
    LiveFrameBackpressure().let { plain ->
        check(plain.audioAllowed(0) && plain.audioAllowed(audioMax) && !plain.audioAllowed(audioMax + 1)) { "the microphone's limit alone" }
    }
    // A picture of 90000 bytes waits whole, half sent, or has left: each time the microphone has exactly its own 48000.
    for(left in listOf(0L, 60_000L, 90_000L)) Socket(LiveFrameBackpressure()).let { flow ->
        check(flow.picture(90_000) && flow.pressure.dropped == 0) { "a picture goes on an empty queue" }
        check(flow.audio(audioMax)) { "its bytes are not the microphone's backlog" }
        check(!flow.picture(80_000) && flow.pressure.dropped == 1) { "no second picture behind it, nor on a queue that is not keeping up" }
        flow.drain(left)
        check(flow.audio(1) && flow.audio == audioMax + 1) { "$left bytes sent: a backlog of exactly 48000 is allowed" }
        check(!flow.audio(1)) { "$left bytes sent: one byte more of microphone backlog ends the session" }
    }
    Socket(LiveFrameBackpressure()).let { flow ->
        check(flow.picture(90_000) && flow.audio(3_000))
        flow.drain(90_000 - gate + 3_000)
        check(flow.pictures == 1 && !flow.picture(80_000)) { "while any of the picture waits, the next one is dropped" }
        flow.drain(gate)
        check(flow.picture(80_000) && flow.pressure.dropped == 0) { "an all but empty queue takes the next picture" }
    }
    Socket(LiveFrameBackpressure()).let { congested ->
        check(congested.audio(gate + 1) && !congested.picture(50_000) && congested.pressure.audioAllowed(congested.queued)) { "a dropped picture changes nothing for the microphone" }
        repeat(50) { check(!congested.picture(50_000)) }
        check(congested.pressure.dropped == 51 && congested.queued == gate + 1) { "dropped pictures are not queued" }
        congested.drain(gate + 1)
        check(!congested.picture(LiveFrameBackpressure.FRAME_MAX + 1) && congested.picture(LiveFrameBackpressure.FRAME_MAX)) { "an oversized picture is dropped, not sent" }
        congested.pressure.reset()
        check(congested.pressure.dropped == 0 && congested.pressure.audioAllowed(audioMax) && !congested.pressure.audioAllowed(audioMax + 1)) { "a new connection starts clean" }
    }
    check(LiveFrameBackpressure.utf8("abc") == 3L && LiveFrameBackpressure.utf8("é") == 2L && LiveFrameBackpressure.utf8("停下") == 6L && LiveFrameBackpressure.utf8("🤖") == 4L &&
        listOf("", "{\"a\":1}", "往前走 50 cm 🤖 ok", "\ud83e", "a\udd16b").all { LiveFrameBackpressure.utf8(it) == it.toByteArray(Charsets.UTF_8).size.toLong() || it.any(Character::isSurrogate) }) {
        "message sizes are counted as the socket counts them, in UTF-8" }
    // However pictures, audio and the network interleave: the session ends exactly when the microphone and control bytes
    // waiting exceed the limit, whatever picture is waiting with them, and never more than one picture waits.
    val random = java.util.Random(608)
    var ended = 0; var sentPictures = 0
    repeat(3_000) {
        val socket = Socket(LiveFrameBackpressure())
        for(step in 0 until 300) {
            when(random.nextInt(5)) {
                0 -> if(socket.picture(1 + random.nextInt(150_000))) sentPictures++
                1, 2 -> {
                    val backlog = socket.audio
                    val allowed = socket.audio(1L + random.nextInt(6_000))
                    check(allowed == (backlog <= audioMax)) { "audio backlog $backlog with ${socket.queued} queued: allowed=$allowed" }
                    if(!allowed) { ended++; break }
                }
                else -> socket.drain(random.nextInt(if(random.nextInt(4) == 0) 200_000 else 9_000).toLong())
            }
            check(socket.pictures <= 1) { "two pictures were queued" }
        }
    }
    check(ended > 100 && sentPictures > 1_000) { "the sweep reached both outcomes: ended=$ended pictures=$sentPictures" }
    println("PASS LiveFrameBackpressure: one picture at a time on a nearly empty queue; the session ends exactly when the microphone's own backlog passes 48000, with or without a picture waiting ($ended of 3000 random runs); dropped pictures change nothing")
}
