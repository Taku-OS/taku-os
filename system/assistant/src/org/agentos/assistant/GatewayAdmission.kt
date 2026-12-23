package org.agentos.assistant

import java.util.EnumMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * How many gateway calls run at once, per lane ([AgentGatewayProtocol.lane] names each call's lane).
 * Binder threads are the shared resource: a call that waits on the Broker must not keep the
 * composer's draft reads (served from local preferences in milliseconds) from running, which one
 * shared limit did while a Task's turn made Broker calls slow.
 *
 * - [Lane.LOCAL]: draft, selection and stream-handoff work that never waits on the Broker. Two run;
 *   two more may wait up to [LOCAL_WAIT_MS] for one of them, since these finish quickly.
 * - [Lane.RESOURCE]: images and files read for the chat (previews, thumbnails, audio). Two run.
 * - [Lane.SOURCE]: one reading of a card's source, which may go to the network. Three run; one more may
 *   wait up to [SOURCE_WAIT_MS]. Home sends no more than three of its cards' at a time and keeps the others with itself.
 * - [Lane.BROKER]: everything else, including any action not named for another lane. Four run.
 *
 * What answers from memory and leaves the work to a thread of its own needs no room and has no lane.
 *
 * A call with no room is refused at once with BUSY before it does anything, so a client may simply
 * ask again. The lanes hold at most fourteen of the process's sixteen binder threads:
 * 2 + 2 waiting + 2 + 3 + 1 waiting + 4. Calls without a lane come on top of that, each for a moment.
 */
internal class GatewayAdmission(limits: Map<Lane, Limit> = DEFAULT_LIMITS) {
    enum class Lane { LOCAL, RESOURCE, SOURCE, BROKER }

    /** [running] calls at once; up to [waiting] more wait at most [waitMs] for room. */
    class Limit(val running: Int, val waiting: Int, val waitMs: Long)

    /** Held while one admitted call runs; closing it gives the room back exactly once. */
    class Pass internal constructor(private val gate: Gate?) : AutoCloseable {
        private var open = true
        @Synchronized
        override fun close() {
            if (!open) return
            open = false
            gate?.leave()
        }
    }

    internal class Gate(private val limit: Limit) {
        private val permits = Semaphore(limit.running, true)
        private val waiters = AtomicInteger()

        fun enter(): Boolean {
            if (permits.tryAcquire()) return true
            if (limit.waitMs <= 0 || limit.waiting <= 0) return false
            if (waiters.incrementAndGet() > limit.waiting) {
                waiters.decrementAndGet()
                return false
            }
            try {
                return permits.tryAcquire(limit.waitMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            } finally {
                waiters.decrementAndGet()
            }
        }

        fun leave() = permits.release()
    }

    private val gates = EnumMap<Lane, Gate>(Lane::class.java).apply {
        for (lane in Lane.entries) put(lane, Gate(limits[lane] ?: throw IllegalArgumentException("No limit for $lane")))
    }

    /** Room for one call in [lane], or null when the caller must answer BUSY. Without a lane there is always room. */
    fun enter(lane: Lane?): Pass? {
        if (lane == null) return Pass(null)
        val gate = gates.getValue(lane)
        return if (gate.enter()) Pass(gate) else null
    }

    companion object {
        const val LOCAL_WAIT_MS = 250L
        const val SOURCE_WAIT_MS = 2000L
        @JvmField val DEFAULT_LIMITS: Map<Lane, Limit> = mapOf(
            Lane.LOCAL to Limit(running = 2, waiting = 2, waitMs = LOCAL_WAIT_MS),
            Lane.RESOURCE to Limit(running = 2, waiting = 0, waitMs = 0),
            Lane.SOURCE to Limit(running = 3, waiting = 1, waitMs = SOURCE_WAIT_MS),
            Lane.BROKER to Limit(running = 4, waiting = 0, waitMs = 0),
        )
    }
}
