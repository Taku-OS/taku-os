// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Live Talk foreground promotions no session has claimed yet, keyed by the token the promoting client
 * sent with `ACTION_PROMOTE_LIVE` ([AudioClient.EXTRA_PROMOTION]) and repeats as the `promotion` parameter
 * of its `audio.session.open`. Each has its own timeout. A refused open releases only the promotion it
 * names, so one client's failure never releases another client's pending promotion. Main thread only.
 */
internal class LivePromotions(
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val anonymous: () -> String,
) {
    private val pending = LinkedHashMap<String, Runnable>()
    val isEmpty: Boolean get() = pending.isEmpty()

    /**
     * Records a promotion; [expired] runs with its key once [timeoutMs] passes unclaimed. A missing or
     * malformed token (an older client) gets a private key, so only its timeout releases it.
     */
    fun promoted(token: String?, timeoutMs: Long, expired: (String) -> Unit) {
        val key = token?.takeIf(::valid) ?: anonymous()
        pending.remove(key)?.let(cancel)
        while (pending.size >= MAX_PENDING) pending.remove(pending.keys.first())?.let(cancel)
        val timeout = Runnable { expired(key) }
        pending[key] = timeout
        schedule(timeout, timeoutMs)
    }

    /** Forgets promotion [token]; true when it was still pending (refused open or timeout). */
    fun release(token: String?): Boolean {
        val timeout = pending.remove(token ?: return false) ?: return false
        cancel(timeout)
        return true
    }

    /** A session opened for [token]: that promotion is now owned by the session. */
    fun claim(token: String?) { release(token) }

    fun clear() { pending.values.forEach(cancel); pending.clear() }

    companion object {
        /** More pending promotions than this means stale ones; the oldest are dropped first. */
        const val MAX_PENDING = 16
        fun valid(token: String): Boolean = token.length in 1..64 && token.all { it.isLetterOrDigit() || it == '-' }
    }
}
