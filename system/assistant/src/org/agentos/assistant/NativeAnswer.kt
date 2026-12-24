package org.agentos.assistant

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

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
     * from one [Deadline] taken before the first wait, so an answer arriving in pieces cannot outlast it.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun read(input: InputStream, timeoutMs: Int, whole: Boolean, readiness: Readiness, clock: Clock): ByteArray {
        val deadline = Deadline(timeoutMs, clock)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            if (!readiness.await(if (whole) deadline.requireTime() else timeoutMs)) throw Deadline.timedOut()
            val count = input.read(buffer)
            if (count == -1) {
                // An EOF whose read ran past the deadline ends the answer too late, like any later byte.
                if (whole) deadline.requireTime()
                return output.toByteArray()
            }
            output.write(buffer, 0, count)
            if (output.size() > LIMIT) throw IOException("Native result exceeds the limit")
        }
    }
}
