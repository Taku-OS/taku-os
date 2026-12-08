// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Watches the gaps between the Live worker's microphone reads. The recorder buffers about 200 ms, so a
 * gap over [stallMs] means some captured audio was overwritten. A single gap (a slow binder call, a
 * standby switch, a GC pause) only drops that moment's audio and the session keeps going. Stalls are
 * forgiven only after [healthyMs] of uninterrupted normal reads; [limit] stalls without such a healthy
 * stretch in between end the session, so a worker that keeps stalling (however long each stall is)
 * cannot leave a conversation that looks live but no longer hears the user.
 */
internal class LiveCaptureClock(
    private val stallMs: Long = 250L,
    private val healthyMs: Long = 10_000L,
    private val limit: Int = 3,
) {
    private var last = 0L
    private var stalls = 0
    /** When the reads became normal again after the latest stall. */
    private var healthySince = 0L

    /** Restarts the clock after capture was intentionally paused (start, reconnect). */
    fun resume(now: Long) { last = now }

    /**
     * Records a read at [now]. Returns the gap in ms when it exceeded [stallMs], else 0. Throws
     * `QUEUE_BACKLOG` on the [limit]th stall that was not preceded by [healthyMs] of normal reads.
     */
    fun read(now: Long): Long {
        val gap = now - last
        last = now
        if(gap <= stallMs) {
            if(stalls > 0 && now - healthySince >= healthyMs) stalls = 0
            return 0L
        }
        stalls++
        healthySince = now
        if(stalls >= limit) throw AudioFailure("QUEUE_BACKLOG", "Live capture processing stalled")
        return gap
    }
}
