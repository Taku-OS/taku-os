// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Watches the gaps between the Live worker's microphone reads. The recorder buffers about 200 ms, so a
 * gap over [stallMs] means some captured audio was overwritten. A single gap (a slow binder call, a
 * standby switch, a GC pause) only drops that moment's audio and the session keeps going; a worker
 * that keeps falling behind cannot carry a conversation, so [limit] gaps within [windowMs] end it.
 */
internal class LiveCaptureClock(
    private val stallMs: Long = 250L,
    private val windowMs: Long = 10_000L,
    private val limit: Int = 3,
) {
    private var last = 0L
    private val stalls = ArrayDeque<Long>()

    /** Restarts the clock after capture was intentionally paused (start, reconnect). */
    fun resume(now: Long) { last = now }

    /**
     * Records a read at [now]. Returns the gap in ms when it exceeded [stallMs], else 0. Throws
     * `QUEUE_BACKLOG` once [limit] such gaps fall within [windowMs].
     */
    fun read(now: Long): Long {
        val gap = now - last
        last = now
        if(gap <= stallMs) return 0L
        stalls.addLast(now)
        while(stalls.isNotEmpty() && now - stalls.first() > windowMs) stalls.removeFirst()
        if(stalls.size >= limit) throw AudioFailure("QUEUE_BACKLOG", "Live capture processing stalled")
        return gap
    }
}
