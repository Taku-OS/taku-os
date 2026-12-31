// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Live Talk provider connection as an explicit state machine shared across all Live drivers.
 * [reduce] is pure: the driver feeds it what happened and carries out the returned effects, so
 * every transition is host-tested.
 *
 * Live Talk is a call: it is connecting, connected, or ended. Muting only stops microphone upload
 * and never drops the connection. A provider rotation (`session.closing{reconnect=true}` or Gemini
 * `goAway`) opens the replacement at the next quiet moment; a lost socket is retried inside the
 * driver with backoff for [RETRY_BUDGET_MS] while the audio route and the foreground service stay
 * up. When the budget runs out the call ends with [NETWORK_FAILED].
 *
 * Reaching the server again does not end an outage while the answer it interrupted is incomplete
 * ([State.Unsettled]): a server that accepts connections and fails every request, or breaks off every answer,
 * gets one budget, not many. Nor does waiting end it: once the budget is used up with nothing left to wait for, the
 * connection is kept ([State.Exhausted]), but the next loss is the last.
 */
internal object LiveLink {
    sealed interface State {
        /** A connection is being opened. [established] once this lease has been connected before. */
        data class Connecting(val established: Boolean) : State
        data object Connected : State
        /** The provider is retiring this connection; replace it when quiet or at [deadline]. */
        data class Rotating(val deadline: Long) : State
        /** Waiting [retryAt] before reconnect attempt [attempt]; the whole outage must recover by [budgetEnd]. */
        data class Retrying(val attempt: Int, val retryAt: Long, val budgetEnd: Long) : State
        /** Replacement connection [attempt] in flight (0 is a provider rotation). */
        data class Reconnecting(val attempt: Int, val budgetEnd: Long) : State
        /** Connected again after [attempt] tries, but no answer was completed since. The next loss goes on with the same [budgetEnd]. */
        data class Unsettled(val attempt: Int, val budgetEnd: Long) : State
        /** As [Unsettled], but its budget has run out. What is asked now has this one connection to be answered on. */
        data object Exhausted : State
        data class Ended(val code: String) : State
    }

    sealed interface Input {
        /** [unanswered]: the answer that was under way when the connection was lost is not complete. */
        data class Ready(val now: Long, val unanswered: Boolean = false) : Input
        /** A request was answered completely, or the user gave up the one that was not. */
        data object Answered : Input
        data class ProviderClosing(val reconnect: Boolean, val now: Long, val deadline: Long? = null) : Input
        /** The socket closed or failed, a send was refused, or a connect timed out. */
        data class Lost(val code: String, val now: Long) : Input
        /**
         * Worker heartbeat; [quiet] means nobody is speaking and nothing is pending. [unheard]: the user waits for
         * an answer of which nothing was heard yet.
         */
        data class Tick(val now: Long, val quiet: Boolean, val unheard: Boolean = false) : Input
    }

    sealed interface Effect {
        /** Drop the current socket, keep the audio route and foreground service, open a new connection. */
        data class Reconnect(val attempt: Int) : Effect
        /** Tell Live Talk the connection is being re-established. */
        data class Reconnecting(val attempt: Int) : Effect
        /** End the session with [code]. */
        data class End(val code: String) : Effect
    }

    /** Socket-level failures worth retrying; everything else (auth, billing, rejection) ends at once. */
    val TRANSIENT = setOf("NETWORK_FAILED", "CONNECT_TIMEOUT", "PROVIDER_DISCONNECTED", "SESSION_EXPIRED", "QUEUE_BACKLOG")
    const val RETRY_BUDGET_MS = 60_000L
    /** How long a rotation waits for a quiet moment before switching anyway. */
    const val ROTATE_GRACE_MS = 5_000L
    /** How a call ends once its reconnect budget has run out. */
    const val NETWORK_FAILED = "NETWORK_FAILED"

    /** 1, 2, 4, 8, 16, 32 s. */
    fun backoffMs(attempt: Int): Long = 1_000L shl (attempt - 1).coerceIn(0, 5)

    fun initial(muted: Boolean = false): State = State.Connecting(false)

    /**
     * When a connect attempt that starts at [now] in [state] times out: [timeoutMs] later, but a
     * replacement connection never outlives its outage's [State.Reconnecting.budgetEnd]. Its timeout
     * is reported as a lost connection, which [reduce] turns into the end of the call.
     */
    fun attemptDeadline(state: State, now: Long, timeoutMs: Long): Long =
        if(state is State.Reconnecting) minOf(now + timeoutMs, state.budgetEnd) else now + timeoutMs

    /**
     * Whether a connect attempt whose [deadline] (0 = none) has passed at [now]. A handshake that
     * completes at or after it is not accepted: the attempt counts as a CONNECT_TIMEOUT instead, so a
     * late connection never stretches the outage past its budget.
     */
    fun expired(deadline: Long, now: Long): Boolean = deadline != 0L && now >= deadline

    fun reduce(state: State, input: Input): Pair<State, List<Effect>> {
        if(state is State.Ended) return state to emptyList()
        return when(input) {
            is Input.Ready -> when(state) {
                is State.Connecting -> State.Connected to emptyList()
                // A replacement that became ready only after its outage's budget ran out is not accepted.
                is State.Reconnecting -> if(input.now >= state.budgetEnd) same(state)
                    else (if(input.unanswered) State.Unsettled(state.attempt, state.budgetEnd) else State.Connected) to emptyList()
                else -> same(state)
            }
            is Input.Answered -> if(state is State.Unsettled || state is State.Exhausted) State.Connected to emptyList() else same(state)
            is Input.ProviderClosing -> when(state) {
                is State.Connected -> if(input.reconnect) State.Rotating(input.deadline ?: (input.now + ROTATE_GRACE_MS)) to emptyList() else same(state)
                else -> same(state)
            }
            is Input.Tick -> when(state) {
                is State.Rotating -> if(input.quiet || input.now >= state.deadline) rotate(input.now) else same(state)
                is State.Retrying -> if(input.now >= state.retryAt)
                    State.Reconnecting(state.attempt, state.budgetEnd) to listOf(Effect.Reconnect(state.attempt)) else same(state)
                is State.Unsettled -> when {
                    input.now < state.budgetEnd -> same(state)
                    input.unheard -> end(NETWORK_FAILED)
                    // It is being spoken and not cut off, or was broken off and is not asked for again.
                    else -> State.Exhausted to emptyList()
                }
                else -> same(state)
            }
            is Input.Lost -> lost(state, input)
        }
    }

    private fun lost(state: State, input: Input.Lost): Pair<State, List<Effect>> {
        val transient = input.code in TRANSIENT
        return when(state) {
            is State.Connecting -> if(state.established && transient) retry(1, input.now + RETRY_BUDGET_MS, input.now) else end(input.code)
            is State.Connected -> if(transient) retry(1, input.now + RETRY_BUDGET_MS, input.now) else end(input.code)
            // The provider announced this close: replace it now, no backoff.
            is State.Rotating -> if(transient) rotate(input.now) else end(input.code)
            is State.Reconnecting -> if(transient) retry(state.attempt + 1, state.budgetEnd, input.now) else end(input.code)
            is State.Unsettled -> if(transient) retry(state.attempt + 1, state.budgetEnd, input.now) else end(input.code)
            is State.Exhausted -> end(if(transient) NETWORK_FAILED else input.code)
            // Nothing is connected; a late report from a socket already dropped changes nothing.
            is State.Retrying, is State.Ended -> same(state)
        }
    }

    private fun retry(attempt: Int, budgetEnd: Long, now: Long): Pair<State, List<Effect>> {
        val at = now + backoffMs(attempt)
        return if(at < budgetEnd) State.Retrying(attempt, at, budgetEnd) to listOf(Effect.Reconnecting(attempt)) else end(NETWORK_FAILED)
    }

    private fun rotate(now: Long) = State.Reconnecting(0, now + RETRY_BUDGET_MS) to listOf<Effect>(Effect.Reconnect(0))
    private fun end(code: String) = State.Ended(code) to listOf<Effect>(Effect.End(code))
    private fun same(state: State) = state to emptyList<Effect>()
}
