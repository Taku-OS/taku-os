// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.agentos.audio.LiveSecureMask.Change
import org.agentos.audio.LiveSecureMask.Probe

fun main() {
    // A protected window under an animated status bar: mid-sized delta frames never reach the old "tiny"
    // threshold, yet they hint a probe, and the scheduled probe alone also confirms the mask.
    LiveSecureMask().let { m ->
        var now = 0L
        repeat(2) { check(!m.frame(false, 900, now)); now += 500 }
        check(m.frame(false, 900, now)) { "three non-normal frames hint a probe" }
        check(m.probed(Probe.BLACK, now) == null && !m.masked) { "one black probe is not enough" }
        check(m.delayMs(now) == LiveSecureMask.MASKED_PROBE_MS) { "a black probe rechecks at the masked cadence" }
        now += LiveSecureMask.MASKED_PROBE_MS
        check(m.due(now))
        check(m.probed(Probe.BLACK, now) == Change.MASK && m.masked)
        // Large frames from UI animating outside the content region never unmask by themselves.
        now += 100
        check(!m.frame(false, 20_000, now)) { "rate limited right after a probe" }
        check(m.masked) { "frame sizes never change the mask" }
        now += LiveSecureMask.MIN_PROBE_GAP_MS
        check(m.frame(false, 20_000, now)) { "large frames while masked bring the next probe forward" }
        check(m.probed(Probe.BLACK, now) == null && m.masked) { "a probe that still sees black keeps the mask" }
        now += LiveSecureMask.MASKED_PROBE_MS
        check(m.probed(Probe.CONTENT, now) == Change.UNMASK && !m.masked)
    }
    println("PASS secure mask: only the content-region probe masks or unmasks; frame sizes are hints, animated UI cannot flip it")

    // Large frames only (e.g. a busy animation next to a protected window): the independent schedule still probes.
    LiveSecureMask().let { m ->
        var now = 0L
        check(m.due(now)) { "first check is due immediately after capture starts" }
        m.probed(Probe.CONTENT, now)
        repeat(20) { check(!m.frame(false, 50_000, now)); now += 100 }
        check(!m.due(now) && m.delayMs(now) == LiveSecureMask.IDLE_PROBE_MS - 2_000)
        now = LiveSecureMask.IDLE_PROBE_MS
        check(m.due(now)) { "unmasked screens are rechecked on a bounded schedule regardless of frame sizes" }
        check(m.probed(Probe.BLACK, now) == null)
        now += LiveSecureMask.MASKED_PROBE_MS
        check(m.probed(Probe.BLACK, now) == Change.MASK)
    }
    println("PASS secure mask: independent recheck every ${LiveSecureMask.IDLE_PROBE_MS} ms while unmasked, ${LiveSecureMask.MASKED_PROBE_MS} ms while masked")

    // A failed probe is neither black nor content: no state change in either direction, retried on schedule.
    LiveSecureMask().let { m ->
        check(m.probed(Probe.BLACK, 0) == null)
        check(m.probed(Probe.FAILED, 1_500) == null && !m.masked)
        check(m.probed(Probe.BLACK, 3_000) == Change.MASK) { "a failure does not reset an in-progress confirmation" }
        check(m.probed(Probe.FAILED, 4_500) == null && m.masked) { "a failed probe never unmasks" }
        check(m.delayMs(4_500) == LiveSecureMask.MASKED_PROBE_MS)
    }
    println("PASS secure mask: a failed probe keeps the current state and is retried")

    // Locked / screen off: probes are skipped without touching state; the schedule continues.
    LiveSecureMask().let { m ->
        m.skipped(0)
        check(!m.masked && m.delayMs(0) == LiveSecureMask.IDLE_PROBE_MS)
    }
    println("PASS secure mask: skipped probes (locked or screen off) keep state and reschedule")

    // Platform pause is authoritative: a content probe cannot clear it, only the platform resume can.
    LiveSecureMask().let { m ->
        check(m.platform(paused = true) == Change.MASK && m.masked)
        check(m.platform(paused = true) == null)
        check(m.probed(Probe.CONTENT, 0) == null && m.masked) { "a probe never overrides a platform pause" }
        check(m.platform(paused = false) == Change.UNMASK && !m.masked)
        check(m.platform(paused = false) == null)
    }
    println("PASS secure mask: platform pause/resume is authoritative over probes")

    // Both reasons at once: each source clears only its own reason; the union is reported once per flip.
    LiveSecureMask().let { m ->
        m.probed(Probe.BLACK, 0)
        check(m.probed(Probe.BLACK, 1_500) == Change.MASK)
        check(m.platform(paused = true) == null && m.masked) { "a platform pause over a probe mask reports nothing new" }
        check(m.platform(paused = false) == null && m.masked) { "a platform resume never clears the probe's mask" }
        check(m.probed(Probe.CONTENT, 3_000) == Change.UNMASK && !m.masked)
        // Probe mask confirmed while the platform pause is in force, then the pause ends first.
        check(m.platform(paused = true) == Change.MASK)
        m.probed(Probe.BLACK, 4_500)
        check(m.probed(Probe.BLACK, 6_000) == null && m.masked) { "a probe mask under a platform pause reports nothing new" }
        check(m.platform(paused = false) == null && m.masked) { "resume leaves the probe-confirmed mask in place" }
        check(m.delayMs(6_000) == LiveSecureMask.MASKED_PROBE_MS)
        check(m.probed(Probe.CONTENT, 7_500) == Change.UNMASK)
        // Content probe during a pause clears only the probe reason; the resume then unmasks.
        m.probed(Probe.BLACK, 9_000); m.probed(Probe.BLACK, 10_500)
        check(m.platform(paused = true) == null)
        check(m.probed(Probe.CONTENT, 12_000) == null && m.masked) { "content does not override the pause" }
        check(m.platform(paused = false) == Change.UNMASK && !m.masked)
    }
    // Rotation with both reasons held: both survive; a resume after the resize still waits for the new layout's probe.
    LiveSecureMask().let { m ->
        m.probed(Probe.BLACK, 0); m.probed(Probe.BLACK, 1_500); m.platform(paused = true)
        m.restart(keepMask = true)
        check(m.masked && m.due(1_600))
        check(m.platform(paused = false) == null && m.masked) { "resume after rotation keeps the probe mask pending the new layout" }
        check(m.probed(Probe.CONTENT, 1_600) == Change.UNMASK)
        m.probed(Probe.BLACK, 3_100); m.probed(Probe.BLACK, 4_600); m.platform(paused = true)
        m.restart(keepMask = false)
        check(!m.masked && m.platform(paused = false) == null) { "a stopped capture clears both reasons" }
    }
    println("PASS secure mask: probe verdict and platform pause are separate reasons; each clears only its own, rotation keeps both")

    // Rotation keeps an existing mask until a probe of the new layout clears it; a new capture starts unmasked.
    LiveSecureMask().let { m ->
        m.probed(Probe.BLACK, 0); m.probed(Probe.BLACK, 1_500)
        check(m.masked)
        m.restart(keepMask = true)
        check(m.masked && m.due(1_600)) { "a resize keeps the mask and probes the new layout right away" }
        check(m.probed(Probe.BLACK, 1_600) == null && m.masked)
        m.restart(keepMask = false)
        check(!m.masked && m.due(1_700))
        m.platform(paused = true); m.restart(keepMask = false)
        check(!m.masked && m.probed(Probe.BLACK, 0) == null && m.probed(Probe.BLACK, 1_500) == Change.MASK)
        check(m.probed(Probe.CONTENT, 3_000) == Change.UNMASK) { "a stopped capture forgets the old platform pause" }
    }
    println("PASS secure mask: resize keeps the mask pending a probe; stop clears all state")

    // Probe geometry: the probe keeps the screen's aspect ratio so screen edges never fall inside the content region.
    check(LiveSecureMask.probeSize(1080, 2424) == (43 to 96)) { "${LiveSecureMask.probeSize(1080, 2424)}" }
    check(LiveSecureMask.probeSize(2424, 1080) == (96 to 43)) { "landscape keeps its aspect" }
    check(LiveSecureMask.probeSize(1080, 1080) == (96 to 96))
    for((w, h) in listOf(1080 to 2424, 2424 to 1080, 1280 to 2856, 1080 to 1080, 4 to 4000)) {
        val (pw, ph) = LiveSecureMask.probeSize(w, h)
        check(pw >= 8 && ph >= 8 && maxOf(pw, ph) <= LiveSecureMask.PROBE_LONG_SIDE) { "$w x $h -> $pw x $ph" }
        val r = LiveSecureMask.probeRegion(pw, ph)
        // The Live edge glow reaches about 7% into the screen from each side; the status bar about 4%.
        check(r.left >= pw * 7 / 100 + 1 && pw - r.right >= pw * 7 / 100 + 1) { "side margins exclude the edge glow: $r of $pw" }
        check(r.top >= ph * 4 / 100 + 1 && ph - r.bottom >= ph * 4 / 100 + 1) { "status/navigation bars excluded: $r of $ph" }
        check((r.right - r.left) * (r.bottom - r.top) * 2 >= pw * ph) { "the region still covers at least half the screen: $r" }
    }
    println("PASS secure probe geometry: screen aspect ratio, edge glow and system bars outside the content region")

    // Staged probe resources: a failure at any step releases every resource acquired before it, in reverse order.
    for(failAt in 0..3) {
        val released = mutableListOf<String>()
        val error = runCatching {
            StagedResources().use { held ->
                for((index, name) in listOf("thread", "reader", "display").withIndex()) {
                    if(index == failAt) throw IllegalStateException("step $name")
                    held.own(name) { released += it }
                }
                if(failAt == 3) throw IllegalStateException("await")
            }
        }.exceptionOrNull()
        val acquired = listOf("thread", "reader", "display").take(failAt)
        check(error is IllegalStateException) { "failure at $failAt propagates" }
        check(released == acquired.reversed()) { "failure at $failAt released $released, expected ${acquired.reversed()}" }
    }
    StagedResources().let { held ->
        val released = mutableListOf<String>()
        held.own("thread") { released += it }
        held.own("reader") { throw IllegalStateException("close failed") }
        held.own("display") { released += it }
        held.close()
        check(released == listOf("display", "thread")) { "a throwing release does not skip the rest: $released" }
        held.close()
        check(released.size == 2) { "close is idempotent" }
    }
    StagedResources().use { held -> held.own("ok") { } }
    println("PASS staged resources: partial initialisation releases everything acquired, in reverse, despite release errors")
    run {
        val failures = mutableListOf<String>()
        guardedCallback({ failures += it.message.orEmpty() }) { throw IllegalStateException("image plane missing") }
        guardedCallback({ throw IllegalStateException("handler failed too") }) { throw IndexOutOfBoundsException("buffer") }
        var ran = false
        guardedCallback({ failures += "unexpected" }) { ran = true }
        check(failures == listOf("image plane missing") && ran) { "guarded listener: $failures" }
        println("PASS guarded image listener: a throwing snapshot or probe callback (or its failure handler) never escapes its thread")
    }
}
