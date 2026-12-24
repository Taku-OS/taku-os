// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

/**
 * The gatekeeper password handle that Settings returns after the lock step (09), so that
 * biometric enrollment (11, D.8) can request its own token without a second credential entry.
 *
 * Only a number naming the system's copy is held, in memory, never persisted or logged. It is
 * accepted only as the result of the lock request that asked for it, while a lock exists.
 * Ownership passes to Settings with [take]. Every other path ends in [remove], which revokes
 * it in LockSettingsService. The service also drops it 10 minutes after creation, so a handle
 * older than [MAX_AGE_MS] is revoked instead of handed out: enrollment then asks for the
 * screen lock, the native fallback.
 */
internal class CredentialHandle(private val clock: () -> Long) {
    private var handle: Long? = null
    private var created = 0L
    private var expected = false

    /** A lock request with the native handle request is about to start. */
    fun expect() {
        expected = true
    }

    /** The request did not start, so no result will answer it. */
    fun cancelRequest() {
        expected = false
    }

    /** Every result of a system screen, including results that arrive after recreation. */
    fun receive(value: Long?, lockSet: Boolean, remove: (Long) -> Unit) {
        val accepted = expected && lockSet
        expected = false
        if (value == null) return
        if (!accepted) return remove(value)
        release(remove)
        handle = value
        created = clock()
    }

    val available: Boolean get() = handle != null && clock() - created <= MAX_AGE_MS

    /** Hands the handle over. The receiver removes it after use, as BiometricEnrollActivity does. */
    fun take(remove: (Long) -> Unit): Long? {
        val value = handle ?: return null
        handle = null
        if (clock() - created <= MAX_AGE_MS) return value
        remove(value)
        return null
    }

    /** Lends the handle to a screen that leaves removal to its caller, such as FACE_ENROLL. */
    fun peek(remove: (Long) -> Unit): Long? {
        if (available) return handle
        release(remove)
        return null
    }

    fun release(remove: (Long) -> Unit) {
        val value = handle ?: return
        handle = null
        remove(value)
    }

    companion object {
        // LockSettingsService.GK_PW_HANDLE_STORE_DURATION_MS is 10 minutes. Keep a margin for
        // the launch; FindSensor and the face introduction request the token on creation.
        const val MAX_AGE_MS = 8 * 60 * 1000L
    }
}
