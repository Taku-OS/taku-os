package org.agentos.assistant

import java.net.SocketTimeoutException

/**
 * One absolute time limit for everything an operation does: each step gets what the steps before it left.
 * Running out is a [SocketTimeoutException]: a busy service, which a caller may tell apart from a broken connection.
 */
internal class Deadline @JvmOverloads constructor(timeoutMs: Int, private val clock: NativeAnswer.Clock = NativeAnswer.Clock(System::nanoTime)) {
    private val end = clock.nanoTime() + timeoutMs * 1_000_000L

    /** What is left, rounded up so a wait never ends before the deadline; 0 once it has passed. */
    fun remainingMs(): Int {
        val left = end - clock.nanoTime()
        return if (left <= 0) 0 else ((left + 999_999) / 1_000_000).toInt()
    }

    /** One step's share of this deadline: its own [timeoutMs], and never more than is left. */
    fun atMost(timeoutMs: Int) = Deadline(minOf(timeoutMs, remainingMs()), clock)

    /** [remainingMs], which is never 0: a deadline that has passed is the failure. */
    @Throws(SocketTimeoutException::class)
    fun requireTime(): Int = remainingMs().also { if (it == 0) throw timedOut() }

    companion object {
        fun timedOut() = SocketTimeoutException("Native service did not answer in time")
    }
}
