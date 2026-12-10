// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Holds requests that need the settings while the engine has none: a process started a moment ago
 * has not received the configuration service's first snapshot yet, and one that lost the service is
 * waiting for it to come back. Answering then would report defaults (another Live provider, no
 * authorised caller) as if they were the saved settings.
 *
 * A held request is replayed when a snapshot arrives, or refused once it has waited [waitMs], with
 * the reason the service could not be read. One thread only (the engine's main thread); [now] is its clock.
 */
internal class ConfigurationGate<T>(private val waitMs: Long = WAIT_MS, private val capacity: Int = CAPACITY, private val now: () -> Long) {
    private class Held<T>(val request: T, val deadline: Long)
    private val held = ArrayDeque<Held<T>>()
    /** Why the configuration service could not be read last time, or null while nothing failed. */
    var error: String? = null
        private set
    val waiting: Int get() = held.size

    /**
     * Keeps [request] until the settings arrive. Returns how long to wait before calling [expire],
     * or null when too many are already waiting: the caller refuses that one at once ([reason]).
     */
    fun hold(request: T): Long? {
        if(held.size >= capacity) return null
        held.addLast(Held(request, now() + waitMs))
        return waitMs
    }

    /** A snapshot arrived: every held request, oldest first, to be answered from it. */
    fun available(): List<T> {
        error = null
        return held.map { it.request }.also { held.clear() }
    }

    /** The configuration service could not be reached or read; [cause] is what went wrong. Held requests keep waiting for a retry. */
    fun unreadable(cause: String?) { error = cause?.take(160)?.ifBlank { null } ?: error }

    /** The held requests whose wait is over, oldest first; they are refused with [reason]. */
    fun expire(): List<T> {
        val time = now()
        val due = ArrayList<T>()
        while(held.isNotEmpty() && held.first().deadline <= time) due.add(held.removeFirst().request)
        return due
    }

    /** What a refused request is told: the settings are unknown, and why. */
    fun reason(): String = "Audio settings are not available yet: " + (error ?: "the configuration service has not answered")

    companion object {
        /** Two connection attempts of the configuration stream (it retries every 1.5 s), well inside a caller's own timeout. */
        const val WAIT_MS = 3_000L
        const val CAPACITY = 32
        const val CODE = "CONFIG_UNAVAILABLE"
    }
}
