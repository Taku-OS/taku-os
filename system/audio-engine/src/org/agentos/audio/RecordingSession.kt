// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * User-controlled recording session state. No persisted state can restart capture after process
 * death or reboot. Temporary interruptions never override an explicit Stop or manual pause.
 */
internal class RecordingSession {
    data class Snapshot(val enabled: Boolean, val manuallyPaused: Boolean, val generation: Long, val lastStopReason: String?)
    private var generation = 0L
    private var enabled = false
    private var paused = false
    private var lastStopReason: String? = null

    @Synchronized fun start(): Snapshot {
        if (!enabled) {
            generation++
            enabled = true
            paused = false
            lastStopReason = null
        }
        return snapshot()
    }
    @Synchronized fun stop(reason: String? = null): Snapshot {
        if (enabled) { generation++; lastStopReason = reason }
        enabled = false
        paused = false
        return snapshot()
    }
    @Synchronized fun pause(): Snapshot {
        if (enabled) paused = true
        return snapshot()
    }
    @Synchronized fun resume(): Snapshot {
        if (enabled) paused = false
        return snapshot()
    }
    @Synchronized fun snapshot() = Snapshot(enabled, paused, generation, lastStopReason)
    @Synchronized fun current(token: Long) = enabled && !paused && token == generation
}

/** A change of context seals even if the surviving route is still the same microphone. */
internal data class RecordingState(val source: String, val route: String = "none",
                                  val reason: String = "", val context: String = "") {
    companion object {
        fun select(manual: Boolean, policy: Boolean, context: String, route: String?,
                   failure: String = "NO_INPUT"): RecordingState = when {
            manual -> RecordingState("paused", reason="USER_PAUSED")
            !policy -> RecordingState("gap", reason="POLICY_UNAVAILABLE")
            route == null -> RecordingState("gap", reason=failure, context=context)
            else -> RecordingState(if (context=="ambient") "ambient" else "call", route, context=context)
        }

        fun context(cellular: Boolean, communication: Boolean, live: Boolean, voiceClient: Boolean) = when {
            cellular -> "cellular"
            live -> "live"
            communication || voiceClient -> "communication"
            else -> "ambient"
        }
    }

    fun transition(next: RecordingState): String = when {
        next.reason.isNotEmpty() -> next.reason
        source=="gap" -> "RECOVERED"
        source=="paused" -> "USER_RESUMED"
        context==next.context -> "ROUTE_CHANGED"
        next.context=="live" -> "LIVE_STARTED"
        context=="live" -> "LIVE_ENDED"
        next.context=="cellular" -> "CALL_STARTED"
        next.context=="communication" -> "COMMUNICATION"
        context=="cellular" || context=="communication" -> "CALL_ENDED"
        else -> "STARTED"
    }
}
