package org.agentos.assistant

import android.util.Log

/**
 * Work that may have to wait for something else to recover. [work] answers whether it left something
 * undone; it then runs again after each of [WAITS_MS] in turn, and no longer once they are spent. A
 * failure of [work] is logged and counts as undone, so it reaches neither the thread nor the process.
 *
 * [later] runs a task after a delay in milliseconds, one task at a time and never on the calling thread.
 */
internal class RetriedWork(private val later: (Long, Runnable) -> Unit, private val work: () -> Boolean) {
    /** The round under way; a task of an earlier one does nothing. */
    private var round = 0
    private var retries = 0
    private var underWay = false

    /** Runs the work now, with every retry ahead of it again. */
    @Synchronized
    fun restart() {
        round += 1
        retries = 0
        underWay = true
        schedule(round, 0L)
    }

    /** Runs the work now unless a run is already to come. */
    @Synchronized
    fun start() {
        if (!underWay) restart()
    }

    private fun schedule(current: Int, delayMs: Long) = later(delayMs, Runnable { run(current) })

    private fun run(current: Int) {
        if (synchronized(this) { current != round }) return
        val undone = try {
            work()
        } catch (failure: Throwable) {
            Log.w(TAG, "background work failed", failure)
            true
        }
        synchronized(this) {
            if (current != round) return
            val wait = WAITS_MS.getOrNull(retries)
            if (!undone || wait == null) {
                underWay = false
                return
            }
            retries += 1
            schedule(current, wait)
        }
    }

    companion object {
        private const val TAG = "RetriedWork"

        /** The first ones fall within the half minute a shown card waits for its new bundle. */
        @JvmField
        val WAITS_MS = longArrayOf(2_000L, 5_000L, 15_000L, 60_000L, 300_000L)
    }
}
