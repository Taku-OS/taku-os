// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Which app the shared screen shows, and whether a Live model may see it or act on it. Taku Audio asks before
 * a picture leaves, Taku Agent before it carries out a step. The same two policies a Live
 * still follows in the Agent gateway: the built-in sensitive apps (banking, payments, wallets, password
 * managers, authenticators, Taku Vault) and the apps the user blocked for workspaces, read from the
 * assistant (`workspaces/livePolicy`, trusted callers only). While such an app is in front, or the app in
 * front or the policy cannot be known, the share is masked with [SENSITIVE_APP].
 *
 * [reason] is cheap enough to call for every frame: the app in front is looked up at most every
 * [foregroundMs], and the policy is read off the caller's thread, again every [POLICY_MS]. Pure: each
 * caller brings its own look at the app in front and its own read of [POLICY_METHOD].
 */
internal class LiveScreenPolicy(
    private val foreground: () -> String?,
    private val readPolicy: () -> Set<String>?,
    private val clock: () -> Long,
    private val refresh: (Runnable) -> Unit = { Thread(it, "live-screen-policy").start() },
    /** 0 for a caller that asks only right before a picture may leave, and must not hear an earlier answer. */
    private val foregroundMs: Long = FOREGROUND_MS,
) {
    @Volatile private var blocked: Set<String>? = null
    @Volatile private var policyAt = NEVER
    @Volatile private var reading = false
    @Volatile private var attemptAt = NEVER
    @Volatile private var top: String? = null
    @Volatile private var topAt = NEVER

    /** Null while the app in front may be streamed; otherwise the mask reason. */
    fun reason(): String? {
        val now = clock()
        if ((now - policyAt >= POLICY_MS || blocked == null) && now - attemptAt >= RETRY_MS) read(now)
        if (now - topAt >= foregroundMs) { top = runCatching(foreground).getOrNull(); topAt = now }
        return if (blocks(top)) SENSITIVE_APP else null
    }

    /** Whether [app] is withheld by the policy last read; so is every app while none is known. */
    fun blocks(app: String?): Boolean = app.isNullOrBlank() || blocked?.contains(app) != false

    /** Reads the policy now, off the caller's thread; call when a share starts so it is known by the first frame. */
    fun prefetch() = read(clock())

    private fun read(now: Long) {
        synchronized(this) { if (reading) return; reading = true; attemptAt = now }
        refresh(Runnable {
            try {
                // A failed read keeps the last known policy; none known masks.
                runCatching(readPolicy).getOrNull()?.let { blocked = it; policyAt = now }
            } finally { reading = false }
        })
    }

    companion object {
        const val SENSITIVE_APP = "SENSITIVE_APP"
        /** Where the assistant publishes the policy, for trusted callers only. */
        const val POLICY_AUTHORITY = "org.agentos.assistant.open-access"
        const val POLICY_METHOD = "workspaces/livePolicy"
        /** Long ago, without overflowing `now - NEVER`. */
        private const val NEVER = Long.MIN_VALUE / 4
        const val FOREGROUND_MS = 200L
        const val POLICY_MS = 30_000L
        /** A failed read is tried again after this long, not on every frame. */
        const val RETRY_MS = 2_000L
    }
}
