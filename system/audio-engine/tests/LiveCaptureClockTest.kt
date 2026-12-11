// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

private fun expect(condition: Boolean, label: String) { if(!condition) throw AssertionError(label) }

private fun failsWithBacklog(block: () -> Unit): Boolean = try { block(); false } catch(error: AudioFailure) {
    error.code == "QUEUE_BACKLOG"
}

/** Normal reads every 10 ms for [ms]; returns the time after them. */
private fun steady(clock: LiveCaptureClock, from: Long, ms: Long): Long {
    var now = from
    while(now < from + ms) { now += 10L; expect(clock.read(now) == 0L, "steady reads are not gaps") }
    return now
}

/** How many reads [gapMs] apart (with nothing in between) a fresh clock survives, up to [max]. */
private fun survivedStalls(gapMs: Long, max: Int = 12): Int {
    val clock = LiveCaptureClock()
    clock.resume(0L)
    var now = steady(clock, 0L, 1_000L)
    repeat(max) { index ->
        now += gapMs
        if(failsWithBacklog { clock.read(now) }) return index
    }
    return max
}

fun main() {
    // A quiet session read the mic every ~10 ms, then one worker step took 600 ms about a minute
    // later. That moment's audio is lost, but the conversation must stay connected.
    val clock = LiveCaptureClock()
    clock.resume(0L)
    var now = steady(clock, 0L, 60_000L)
    now += 600L
    expect(clock.read(now) == 600L, "a single gap is reported with its length")
    now = steady(clock, now, 1_000L)
    println("PASS one 600 ms worker gap after a quiet minute keeps Live connected")

    // Isolated gaps with healthy capture in between (≥ 10 s of normal reads each) never add up.
    repeat(10) {
        now = steady(clock, now, 10_500L)
        now += 400L
        expect(clock.read(now) == 400L, "spaced gap reported")
    }
    println("PASS isolated gaps separated by 10 s of normal capture never end the session")

    // A worker that keeps stalling ends the session on the third stall, however long each stall is:
    // long stalls with no normal reads between them must not slip out of a time window.
    for(gap in listOf(300L, 5_100L, 11_000L, 60_000L)) {
        expect(survivedStalls(gap) == 2, "${gap} ms stalls end on the third: survived ${survivedStalls(gap)}")
    }
    println("PASS repeated 300 ms, 5.1 s, 11 s and 60 s stalls end the session with QUEUE_BACKLOG on the third")

    // Short healthy stretches between stalls do not forgive them.
    val choppy = LiveCaptureClock()
    choppy.resume(0L)
    var t = steady(choppy, 0L, 1_000L)
    t += 300L; choppy.read(t); t = steady(choppy, t, 4_000L)
    t += 300L; choppy.read(t); t = steady(choppy, t, 9_000L)
    val last = t + 300L
    expect(failsWithBacklog { choppy.read(last) }, "three stalls with < 10 s healthy between them end the session")
    println("PASS stalls separated by under 10 s of normal capture still end the session")

    // An intentional pause (reconnect, start) restarts the clock instead of counting as a gap.
    val paused = LiveCaptureClock()
    paused.resume(0L)
    paused.read(10L)
    paused.resume(5_000L)
    expect(paused.read(5_010L) == 0L, "resume restarts the clock")
    expect(paused.read(5_260L) == 0L && paused.read(5_511L) == 251L, "the 250 ms bound is exclusive")
    println("PASS resume restarts the capture clock; 250 ms is the stall bound")
}
