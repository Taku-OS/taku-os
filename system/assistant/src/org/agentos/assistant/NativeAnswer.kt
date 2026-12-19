package org.agentos.assistant

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * Reads the native runtime's answer to one exchange, through its last chunk and EOF. Kept apart from
 * [NativeClient]'s socket so the time limits can be checked on a host JVM with a scripted runtime.
 */
internal object NativeAnswer {
    private const val LIMIT = 6_000_000

    /** Waits at most [timeoutMs] for the runtime's next bytes (or EOF); false when it stayed silent. */
    fun interface Readiness {
        @Throws(IOException::class)
        fun await(timeoutMs: Int): Boolean
    }

    /** A monotonic clock in nanoseconds ([System.nanoTime] on the device). */
    fun interface Clock {
        fun nanoTime(): Long
    }

    /**
     * [timeoutMs] bounds each silence between chunks; with [whole] it bounds the entire answer instead,
     * from one deadline taken before the first wait, so an answer arriving in pieces cannot outlast it.
     * Running out is a [SocketTimeoutException]: a busy runtime, which a caller may tell apart from a
     * broken connection.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun read(input: InputStream, timeoutMs: Int, whole: Boolean, readiness: Readiness, clock: Clock): ByteArray {
        val deadline = clock.nanoTime() + timeoutMs * 1_000_000L
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val wait = if (whole) remainingMs(deadline, clock.nanoTime()) else timeoutMs
            if (wait <= 0 || !readiness.await(wait)) throw timedOut()
            val count = input.read(buffer)
            if (count == -1) {
                // An EOF whose read ran past the deadline ends the answer too late, like any later byte.
                if (whole && remainingMs(deadline, clock.nanoTime()) <= 0) throw timedOut()
                return output.toByteArray()
            }
            output.write(buffer, 0, count)
            if (output.size() > LIMIT) throw IOException("Native result exceeds the limit")
        }
    }

    private fun timedOut() = SocketTimeoutException("Native service did not answer in time")

    /** What is left until [deadline], rounded up so a wait never ends before it. */
    private fun remainingMs(deadline: Long, now: Long): Int {
        val left = deadline - now
        return if (left <= 0) 0 else ((left + 999_999) / 1_000_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
