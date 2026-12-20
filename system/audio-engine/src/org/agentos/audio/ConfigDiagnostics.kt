// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** Never accept a request, response or exception message as a diagnostic. */
internal class ConfigDiagnostics(private val report: (String, Long) -> Unit) {
    private var count = 0L
    private var next = 0L

    @Synchronized fun failure(code: String, elapsed: Long): Long {
        count++
        if (elapsed >= next) {
            next = elapsed + 30_000
            report(code, count)
        }
        return count
    }
}
