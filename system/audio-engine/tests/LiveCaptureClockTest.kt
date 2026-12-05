// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

private fun expect(condition: Boolean, label: String) { if(!condition) throw AssertionError(label) }

private fun failsWithBacklog(block: () -> Unit): Boolean = try { block(); false } catch(error: AudioFailure) {
    error.code == "QUEUE_BACKLOG"
}

fun main() {
    // Regression: a quiet session read the mic every ~10 ms, then one worker step took 600 ms about a
    // minute later. That moment's audio is lost, but the conversation must stay connected.
    val clock = LiveCaptureClock()
    clock.resume(0L)
    var now = 0L
    while(now < 60_000L) { now += 10L; expect(clock.read(now) == 0L, "steady reads are not gaps") }
    now += 600L
    expect(clock.read(now) == 600L, "a single gap is reported with its length")
    repeat(100) { now += 10L; expect(clock.read(now) == 0L, "reads after the gap are normal") }
    println("PASS one 600 ms worker gap after a quiet minute keeps Live connected")

    // Gaps far apart never add up to a failure.
    repeat(10) {
        now += 11_000L
        expect(clock.read(now) > 0L, "spaced gap reported")
        now += 10L; clock.read(now)
    }
    println("PASS isolated gaps spread over minutes never end the session")

    // A worker that keeps falling behind ends the session with QUEUE_BACKLOG on the third gap in 10 s.
    val slow = LiveCaptureClock()
    slow.resume(0L)
    expect(slow.read(300L) == 300L, "first stall")
    expect(slow.read(4_000L) > 0L, "second stall")
    expect(failsWithBacklog { slow.read(8_000L) }, "third stall within 10 s ends the session")
    println("PASS recurring stalls still end the session with QUEUE_BACKLOG")

    // An intentional pause (reconnect, start) restarts the clock instead of counting as a gap.
    val paused = LiveCaptureClock()
    paused.resume(0L)
    paused.read(10L)
    paused.resume(5_000L)
    expect(paused.read(5_010L) == 0L, "resume restarts the clock")
    expect(paused.read(5_260L) == 0L && paused.read(5_511L) == 251L, "the 250 ms bound is exclusive")
    println("PASS resume restarts the capture clock; 250 ms is the stall bound")
}
