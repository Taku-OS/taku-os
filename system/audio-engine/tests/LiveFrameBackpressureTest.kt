// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** 20 ms of 16 kHz PCM16 as the driver sends it: 640 bytes -> 856 of base64, in 73 bytes of JSON. */
private const val AUDIO_MESSAGE = 929L
private const val TICK_MS = 20L

/**
 * A connection as the driver sees it. Messages go in whole and cannot be taken back, leave in order at [rate] bytes a
 * second, and, like OkHttp's `queueSize()`, a message counts in full until all of it has been written.
 */
private class Link(var rate: Long, val pressure: LiveFrameBackpressure = LiveFrameBackpressure()) {
    private class Message(val picture: Boolean, val bytes: Long, var left: Long = bytes)
    private val queue = ArrayDeque<Message>()
    var now = 1_000L
    var pictures = 0; var dropped = 0; var largest = 0L; var worstAudio = 0L
    val queued: Long get() = queue.sumOf { it.bytes }
    val audio: Long get() = queue.filter { !it.picture }.sumOf { it.bytes }
    val picturesQueued: Int get() = queue.count { it.picture }
    /** False when the session ends with `QUEUE_BACKLOG`. */
    fun control(bytes: Long): Boolean {
        val before = queued
        if(!pressure.audioAllowed(before, now)) return false
        queue.addLast(Message(false, bytes)); pressure.sent(bytes, picture = false, before, now)
        worstAudio = maxOf(worstAudio, audio)
        return true
    }
    fun picture(bytes: Int): Boolean {
        val before = queued
        if(!pressure.video(before, bytes, now)) { dropped++; return false }
        queue.addLast(Message(true, bytes.toLong())); pressure.sent(bytes.toLong(), picture = true, before, now)
        pictures++; largest = maxOf(largest, bytes.toLong())
        return true
    }
    /** [ms] pass: the network takes what it can off the front. */
    fun pass(ms: Long) {
        now += ms
        var capacity = rate * ms / 1000
        while(capacity > 0 && queue.isNotEmpty()) {
            val first = queue.first()
            val sent = minOf(capacity, first.left)
            capacity -= sent; first.left -= sent
            if(first.left == 0L) queue.removeFirst()
        }
    }
    /**
     * A conversation of [seconds]: the microphone every 20 ms, a camera picture every second ([native] bytes, compressed
     * to the budget when [adaptive], as the capture does), a tool answer every three seconds. Returns the millisecond
     * the session ended with `QUEUE_BACKLOG`, or null when it lasted.
     */
    fun talk(seconds: Int, native: Int = 0, adaptive: Boolean = true, answers: Boolean = true): Long? {
        for(tick in 1..seconds * 1000 / TICK_MS) {
            pass(TICK_MS)
            if(!control(AUDIO_MESSAGE)) return tick * TICK_MS
            if(native > 0 && tick % 50 == 0L) picture(if(adaptive) minOf(native, pressure.budget()) else native)
            if(answers && tick % 150 == 0L && !control(2_000)) return tick * TICK_MS
        }
        return null
    }
}

/** Picture backpressure on a socket shared with the microphone: a picture is sized to the connection, and only pictures are dropped. */
fun main() {
    val audioMax = LiveFrameBackpressure.AUDIO_MAX; val gate = LiveFrameBackpressure.VIDEO_GATE; val hold = LiveFrameBackpressure.HOLD_MAX
    // What may wait when a picture goes in (the gate), what the microphone adds while it is sent (the hold), and one tool answer.
    val held = gate + hold + 2_000 + 2 * AUDIO_MESSAGE
    val limit = LiveFrameBackpressure.frameLimit()
    check(limit == 72_000 && limit + gate + LiveFrameBackpressure.CONTROL_RESERVE == audioMax + LiveFrameBackpressure.EXTRA_MAX) {
        "the largest picture and what may wait behind it are one sum: $limit" }
    // Without video the rule is the old one: more than 48000 queued bytes end the session.
    LiveFrameBackpressure().let { plain ->
        check(plain.audioAllowed(0, 0) && plain.audioAllowed(audioMax, 0) && !plain.audioAllowed(audioMax + 1, 0)) { "the microphone's limit alone" }
        check(plain.budget() == hold.toInt()) { "an unmeasured connection is taken to carry the microphone and no more" }
    }

    // CON608-R1-M2: a 60 kB/s connection carries the 46 kB/s microphone. A 90 kB picture put in front of it would hold the
    // microphone up for 1.5 s and end the session; sized to the connection, pictures go and the session lasts.
    Link(60_000).let { only -> check(only.talk(30) == null) { "the microphone alone lasts on a 60 kB/s connection" } }
    Link(60_000).let { slow ->
        val ended = slow.talk(60, native = 90_000)
        check(ended == null) { "a 60 kB/s connection with camera pictures and tool answers ended with QUEUE_BACKLOG after $ended ms" }
        check(slow.pictures >= 10 && slow.largest < 40_000) { "pictures go, sized to the connection: ${slow.pictures} sent, largest ${slow.largest}" }
        check(slow.worstAudio <= held && held < audioMax) { "the microphone never waited behind a picture for more than the gate and its hold: ${slow.worstAudio} bytes" }
    }
    Link(60_000).let { stubborn ->
        // A capture that ignored the budget: its pictures are dropped before the socket, and nothing else happens.
        val ended = stubborn.talk(30, native = 90_000, adaptive = false)
        check(ended == null && stubborn.pictures == 0 && stubborn.dropped == 30 && stubborn.worstAudio < 4 * AUDIO_MESSAGE + 2_000) {
            "over-budget pictures never reach the socket: ended=$ended sent=${stubborn.pictures} worst=${stubborn.worstAudio}" }
    }
    for(rate in listOf(50_000L, 80_000L, 150_000L, 400_000L)) Link(rate).let { link ->
        val ended = link.talk(60, native = 90_000)
        check(ended == null && link.pictures >= 5 && link.worstAudio <= held) { "$rate B/s: ended=$ended pictures=${link.pictures} worst=${link.worstAudio}" }
    }
    Link(2_000_000).let { fast ->
        check(fast.talk(30, native = 400_000) == null && fast.pictures == 30 && fast.largest == limit.toLong() && fast.pressure.budget() == limit) {
            "a fast connection sends every picture, up to the largest picture from the second on: ${fast.pictures} sent, largest ${fast.largest}" }
    }
    // A connection that cannot carry the microphone still ends, with or without pictures, in bounded time.
    for(native in listOf(0, 90_000)) Link(30_000).let { dead ->
        val ended = dead.talk(60, native = native)
        check(ended != null && ended < 5_000 && dead.audio > audioMax) { "a 30 kB/s connection ends for the microphone's own backlog (pictures=$native): $ended" }
    }
    // CON608-R2-M2: a connection that slows down after the largest picture was admitted. However fast it was measured, a
    // picture is never larger than the audio that may wait behind it, so on any connection that still carries the
    // microphone (and the tool answers: about 47.2 kB/s) the session lasts, and the next pictures are sized to it.
    for(slower in listOf(48_000L, 50_000L, 60_000L, 70_000L, 120_000L)) Link(2_000_000).let { fading ->
        check(fading.talk(10, native = 400_000) == null && fading.pressure.budget() == limit && fading.largest == limit.toLong())
        // The largest picture goes in, and the connection slows down under it.
        fading.pass(200); check(fading.control(AUDIO_MESSAGE) && fading.picture(limit) && fading.picturesQueued == 1)
        fading.rate = slower
        val ended = fading.talk(120, native = 400_000)
        check(ended == null) { "a connection that slowed to $slower B/s under the largest picture ended after $ended ms with ${fading.audio} bytes of audio queued" }
        check(fading.pressure.budget() < limit && fading.worstAudio <= audioMax + LiveFrameBackpressure.EXTRA_MAX) {
            "$slower B/s: the budget follows the slower connection (${fading.pressure.budget()}) and the forgiven backlog stays bounded (${fading.worstAudio})" }
    }
    // The same with a tool answer and a burst of control messages queued right behind the picture: the reserve covers them.
    Link(2_000_000).let { burst ->
        check(burst.talk(10, native = 400_000) == null)
        burst.pass(200); check(burst.picture(limit))
        burst.rate = 50_000
        check(burst.control(6_000) && burst.control(6_000)) { "tool answers go in behind the picture" }
        val ended = burst.talk(120, native = 400_000)
        check(ended == null) { "a burst of tool answers behind the largest picture on a slowed connection ended after $ended ms" }
    }
    // A picture one byte over the limit is never admitted, whatever the connection showed.
    Link(2_000_000).let { over ->
        check(over.talk(10, native = 400_000) == null)
        over.pass(200)
        check(!over.picture(limit + 1) && over.picture(limit)) { "the limit is exact" }
    }
    // A connection that dies with a picture on its way: the forgiveness is bounded, and the session ends.
    Link(2_000_000).let { dying ->
        check(dying.talk(10, native = 90_000) == null)
        dying.rate = 0
        val ended = dying.talk(60, native = 90_000)
        check(ended != null && ended < 4_000 && dying.audio <= audioMax + LiveFrameBackpressure.EXTRA_MAX + 2 * AUDIO_MESSAGE + 2_000) {
            "a dead connection ends within the bound: $ended ms, ${dying.audio} bytes of audio queued" }
    }
    // A connection that slows to less than the microphone needs: the backlog behind the picture never comes down, and the session ends.
    Link(2_000_000).let { starved ->
        check(starved.talk(10, native = 90_000) == null)
        starved.rate = 40_000
        val ended = starved.talk(60, native = 90_000)
        check(ended != null && ended < 10_000) { "a connection too slow for the microphone ends: $ended" }
    }
    Link(60_000).let { renewed ->
        renewed.talk(10, native = 90_000)
        check(renewed.pressure.budget() > hold)
        renewed.pressure.reset()
        check(renewed.pressure.budget() == hold.toInt() && renewed.pressure.dropped == 0) { "a new connection is measured afresh" }
    }

    // The accounting itself: a picture waiting, whole or partly sent, is never the microphone's backlog.
    for(left in listOf(0L, 60_000L, 90_000L)) Link(0, LiveFrameBackpressure(holdMax = 400_000, extraMax = 0, frameMax = 400_000)).let { flow ->
        check(flow.picture(90_000) && flow.pressure.dropped == 0) { "a picture goes on an empty queue" }
        for(i in 1..48) check(flow.control(1_000)) { "its bytes are not the microphone's backlog" }
        check(!flow.picture(80_000) && flow.pressure.dropped == 1) { "no second picture behind it, nor on a queue that is not keeping up" }
        flow.rate = left; flow.pass(1_000); flow.rate = 0
        check(flow.control(1) && flow.audio == audioMax + 1) { "$left bytes sent: a backlog of exactly 48000 is allowed" }
        check(!flow.control(1)) { "$left bytes sent: one byte more of microphone backlog ends the session" }
    }
    Link(0, LiveFrameBackpressure(holdMax = 400_000, extraMax = 0, frameMax = 400_000)).let { flow ->
        check(flow.picture(90_000) && flow.control(3_000))
        flow.rate = 89_000; flow.pass(1_000)
        check(flow.picturesQueued == 1 && !flow.picture(80_000)) { "while any of the picture waits, the next one is dropped" }
        flow.rate = 4_000; flow.pass(1_000)
        check(flow.picturesQueued == 0 && flow.picture(8_000)) { "an all but empty queue takes the next picture" }
    }
    LiveFrameBackpressure().let { limits ->
        check(!limits.video(0, hold.toInt() + 1, 0) && limits.video(0, hold.toInt(), 0)) { "the budget is the limit" }
        check(!LiveFrameBackpressure(holdMax = 1_000_000).video(0, limit + 1, 0) && LiveFrameBackpressure(holdMax = 1_000_000).budget() == limit) { "an oversized picture is dropped whatever the connection" }
        check(!limits.video(gate + 1, 100, 0) && limits.video(gate, 100, 0)) { "a picture goes only on an all but empty queue" }
    }
    check(LiveFrameBackpressure.fileBytes(24_000) == (24_000 - LiveFrameBackpressure.WIRE_OVERHEAD) * 3 / 4 && LiveFrameBackpressure.fileBytes(10) == 0) { "the capture's budget is the file size that fits the wire budget" }
    check((LiveFrameBackpressure.fileBytes(24_000) + 2) / 3 * 4 + LiveFrameBackpressure.WIRE_OVERHEAD <= 24_000) { "a file within the budget fits on the wire" }
    check(LiveFrameBackpressure.utf8("abc") == 3L && LiveFrameBackpressure.utf8("é") == 2L && LiveFrameBackpressure.utf8("停下") == 6L && LiveFrameBackpressure.utf8("🤖") == 4L &&
        listOf("", "{\"a\":1}", "往前走 50 cm 🤖 ok").all { LiveFrameBackpressure.utf8(it) == it.toByteArray(Charsets.UTF_8).size.toLong() }) {
        "message sizes are counted as the socket counts them, in UTF-8" }

    // However pictures, audio and the network interleave: never more than one picture waits; a microphone backlog within the
    // limit is always allowed; one beyond the limit and everything a picture can be forgiven is never allowed; and with no
    // forgiveness configured, or no picture sent, the session ends exactly when the backlog passes the limit.
    val random = java.util.Random(608)
    var ended = 0; var sent = 0
    repeat(4_000) { run ->
        val forgiving = run % 2 == 0
        val link = Link(0, LiveFrameBackpressure(holdMax = if(random.nextBoolean()) hold else 400_000, extraMax = if(forgiving) LiveFrameBackpressure.EXTRA_MAX else 0, frameMax = 400_000))
        val pictures = run % 4 != 3
        for(step in 0 until 300) {
            when(random.nextInt(5)) {
                0 -> if(pictures && link.picture(1 + random.nextInt(150_000))) sent++
                1, 2 -> {
                    val backlog = link.audio
                    val allowed = link.control(1L + random.nextInt(6_000))
                    if(backlog <= audioMax) check(allowed) { "a backlog of $backlog was refused" }
                    if(backlog > audioMax + LiveFrameBackpressure.EXTRA_MAX + LiveFrameBackpressure.SLACK) check(!allowed) { "a backlog of $backlog was let through" }
                    if(!forgiving && link.pictures == 0) check(allowed == (backlog <= audioMax)) { "without a picture: backlog $backlog allowed=$allowed" }
                    if(!allowed) { ended++; break }
                }
                else -> { link.rate = random.nextInt(if(random.nextInt(4) == 0) 2_000_000 else 90_000).toLong(); link.pass(1L + random.nextInt(200)); link.rate = 0 }
            }
            check(link.picturesQueued <= 1) { "two pictures were queued" }
        }
    }
    check(ended > 100 && sent > 1_000) { "the sweep reached both outcomes: ended=$ended pictures=$sent" }
    println("PASS LiveFrameBackpressure: pictures are sized to what the connection sends (small until measured), go one at a time on a nearly empty queue and are otherwise dropped; " +
        "a 50-400 kB/s connection keeps microphone, tool answers and pictures for a minute with at most ${held / 1000} kB of audio waiting, under the 48 kB limit (CON608-R1-M2); " +
        "no picture is larger than the audio that may wait behind it (72 kB), so a connection that slows down under the largest picture lasts as long as it carries the microphone (CON608-R2-M2), and a dead or starved one ends within the bound; " +
        "without a picture the session ends exactly when the backlog passes 48000 ($ended of 4000 random runs ended)")
}
