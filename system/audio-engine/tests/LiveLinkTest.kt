// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.agentos.audio.LiveLink.Effect
import org.agentos.audio.LiveLink.Input
import org.agentos.audio.LiveLink.State

private fun step(state: State, input: Input, expect: State, vararg effects: Effect) {
    val (next, out) = LiveLink.reduce(state, input)
    check(next == expect) { "$state + $input -> $next, expected $expect" }
    check(out == effects.toList()) { "$state + $input effects $out, expected ${effects.toList()}" }
}

/** Every transition of the MOSS-Live connection state machine (pure, no Android). */
fun main() {
    val budget = LiveLink.RETRY_BUDGET_MS
    check((1..7).map(LiveLink::backoffMs) == listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 32_000L))
    check(LiveLink.initial(false) == State.Connecting(false) && LiveLink.initial(true) == State.Connecting(false))

    // First connect of a lease: success, and failures are reported at once (no silent retries).
    step(State.Connecting(false), Input.Ready(0), State.Connected)
    step(State.Connecting(false), Input.Lost("NETWORK_FAILED", 0), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    step(State.Connecting(false), Input.Lost("PROVIDER_AUTH_FAILED", 0), State.Ended("PROVIDER_AUTH_FAILED"), Effect.End("PROVIDER_AUTH_FAILED"))
    // A connect after the lease was established (unmute) retries like a drop.
    step(State.Connecting(true), Input.Lost("CONNECT_TIMEOUT", 0), State.Retrying(1, 1_000, budget), Effect.Reconnecting(1))
    step(State.Connecting(true), Input.Lost("PROVIDER_BILLING", 0), State.Ended("PROVIDER_BILLING"), Effect.End("PROVIDER_BILLING"))
    println("PASS LiveLink connecting: first-connect failures end; established connects retry transient losses")

    // Custom deadline on ProviderClosing (e.g., Gemini goAway timeLeft).
    step(State.Connected, Input.ProviderClosing(true, 1_000, deadline = 9_000), State.Rotating(9_000))
    println("PASS LiveLink custom deadline: provider goAway deadline honored")

    // Provider rotation (session.closing reconnect=true): switch when quiet or at the deadline.
    step(State.Connected, Input.ProviderClosing(false, 0), State.Connected)
    step(State.Connected, Input.ProviderClosing(true, 1_000), State.Rotating(1_000 + LiveLink.ROTATE_GRACE_MS))
    val rotating = State.Rotating(6_000)
    step(rotating, Input.Tick(2_000, quiet = false), rotating)
    step(rotating, Input.Tick(2_000, quiet = true), State.Reconnecting(0, 2_000 + budget), Effect.Reconnect(0))
    step(rotating, Input.Tick(6_000, quiet = false), State.Reconnecting(0, 6_000 + budget), Effect.Reconnect(0))
    step(rotating, Input.Lost("NETWORK_FAILED", 3_000), State.Reconnecting(0, 3_000 + budget), Effect.Reconnect(0))
    step(rotating, Input.Lost("PROVIDER_REJECTED", 3_000), State.Ended("PROVIDER_REJECTED"), Effect.End("PROVIDER_REJECTED"))
    step(State.Reconnecting(0, 62_000), Input.Ready(2_500), State.Connected)
    println("PASS LiveLink rotation: closing waits for quiet or its deadline, a drop meanwhile switches at once")

    // Drops: back off inside the budget, then the call ends with NETWORK_FAILED.
    step(State.Connected, Input.Lost("NETWORK_FAILED", 10_000), State.Retrying(1, 11_000, 10_000 + budget), Effect.Reconnecting(1))
    step(State.Connected, Input.Lost("PROVIDER_REJECTED", 10_000), State.Ended("PROVIDER_REJECTED"), Effect.End("PROVIDER_REJECTED"))
    val waiting = State.Retrying(1, 11_000, 70_000)
    step(waiting, Input.Tick(10_999, true), waiting)
    step(waiting, Input.Tick(11_000, false), State.Reconnecting(1, 70_000), Effect.Reconnect(1))
    step(waiting, Input.Lost("NETWORK_FAILED", 10_500), waiting)
    step(waiting, Input.Ready(10_500), waiting)
    step(State.Reconnecting(1, 70_000), Input.Lost("CONNECT_TIMEOUT", 31_000), State.Retrying(2, 33_000, 70_000), Effect.Reconnecting(2))
    step(State.Reconnecting(1, 70_000), Input.Lost("PROVIDER_AUTH_FAILED", 31_000), State.Ended("PROVIDER_AUTH_FAILED"), Effect.End("PROVIDER_AUTH_FAILED"))
    step(State.Reconnecting(1, 70_000), Input.Ready(12_000), State.Connected)
    // R16-m1: a replacement ready at or after its outage's budget end is not accepted (the driver reports it as a timeout).
    step(State.Reconnecting(1, 70_000), Input.Ready(70_000), State.Reconnecting(1, 70_000))
    step(State.Reconnecting(1, 70_000), Input.Ready(70_001), State.Reconnecting(1, 70_000))
    check(!LiveLink.expired(0, 999_999) && !LiveLink.expired(70_000, 69_999) && LiveLink.expired(70_000, 70_000) && LiveLink.expired(70_000, 70_001))
    // Out of budget: the next backoff would end past budgetEnd. Every transient cause ends as NETWORK_FAILED.
    step(State.Reconnecting(5, 70_000), Input.Lost("NETWORK_FAILED", 50_000), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    step(State.Reconnecting(3, 60_000), Input.Lost("CONNECT_TIMEOUT", 60_000), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    step(State.Reconnecting(1, 70_000), Input.Lost("SESSION_EXPIRED", 70_000), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    // An attempt in flight never outlives the outage budget.
    check(LiveLink.attemptDeadline(State.Reconnecting(3, 70_000), 47_000, 20_000) == 67_000L)
    check(LiveLink.attemptDeadline(State.Reconnecting(3, 60_000), 47_000, 20_000) == 60_000L)
    check(LiveLink.attemptDeadline(State.Reconnecting(0, 62_000), 2_000, 20_000) == 22_000L)
    check(LiveLink.attemptDeadline(State.Connecting(true), 47_000, 20_000) == 67_000L)
    check(LiveLink.attemptDeadline(State.Connecting(false), 0, 20_000) == 20_000L)
    println("PASS LiveLink retry: 1/2/4/8/16 s backoff inside 60 s, then the call ends with NETWORK_FAILED")

    // A whole outage from the first drop: attempts stay within the 60 s budget.
    var state: State = State.Connected
    var now = 100_000L
    var attempts = 0
    var outcome: List<Effect> = emptyList()
    var r = LiveLink.reduce(state, Input.Lost("NETWORK_FAILED", now)); state = r.first
    while(state is State.Retrying) {
        now = state.retryAt
        r = LiveLink.reduce(state, Input.Tick(now, true)); state = r.first
        check(r.second == listOf(Effect.Reconnect((state as State.Reconnecting).attempt)))
        attempts++
        now += 500 // the attempt fails quickly
        r = LiveLink.reduce(state, Input.Lost("CONNECT_TIMEOUT", now)); state = r.first; outcome = r.second
    }
    check(state == State.Ended("NETWORK_FAILED") && outcome == listOf(Effect.End("NETWORK_FAILED")) && attempts == 5 && now - 100_000L <= budget) { "$state $attempts ${now - 100_000L}" }
    println("PASS LiveLink outage: $attempts attempts in ${now - 100_000L} ms, then the call ends with NETWORK_FAILED")

    // Connected again is not recovered while the interrupted request is unanswered: same budget, same deadline.
    val again = State.Unsettled(1, 70_000)
    step(State.Reconnecting(1, 70_000), Input.Ready(12_000, unanswered = true), again)
    step(State.Reconnecting(1, 70_000), Input.Ready(70_000, unanswered = true), State.Reconnecting(1, 70_000))
    step(State.Connecting(false), Input.Ready(0, unanswered = true), State.Connected)
    step(again, Input.Lost("NETWORK_FAILED", 12_500), State.Retrying(2, 14_500, 70_000), Effect.Reconnecting(2))
    step(State.Unsettled(5, 70_000), Input.Lost("NETWORK_FAILED", 40_000), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    step(again, Input.Lost("PROVIDER_REJECTED", 12_500), State.Ended("PROVIDER_REJECTED"), Effect.End("PROVIDER_REJECTED"))
    step(again, Input.Answered, State.Connected)
    step(again, Input.Tick(69_999, quiet = false, unheard = true), again)
    step(again, Input.Tick(69_999, quiet = true), again)
    step(again, Input.Tick(70_000, quiet = false, unheard = true), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    // Time alone restores nothing, whether the answer is still being spoken or was broken off.
    val spent = State.Exhausted
    step(again, Input.Tick(70_000, quiet = false), spent)
    step(again, Input.Tick(70_000, quiet = true), spent)
    step(spent, Input.Tick(700_000, quiet = true), spent)
    step(spent, Input.Tick(700_000, quiet = false, unheard = true), spent)
    step(spent, Input.Ready(700_000), spent)
    step(spent, Input.ProviderClosing(true, 700_000), spent)
    step(spent, Input.Lost("CONNECT_TIMEOUT", 700_000), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    step(spent, Input.Lost("PROVIDER_REJECTED", 700_000), State.Ended("PROVIDER_REJECTED"), Effect.End("PROVIDER_REJECTED"))
    step(spent, Input.Answered, State.Connected)
    step(again, Input.ProviderClosing(true, 0), again)
    step(State.Connected, Input.Answered, State.Connected)
    println("PASS LiveLink unsettled: a request that keeps failing shares one budget, which only a whole answer restores")

    // Ended absorbs everything.
    val ended = State.Ended("X")
    listOf(Input.Ready(0), Input.ProviderClosing(true, 0), Input.Lost("NETWORK_FAILED", 0), Input.Tick(0, true), Input.Answered)
        .forEach { step(ended, it, ended) }
    // Inputs a state does not use leave it unchanged.
    step(State.Connected, Input.Tick(0, true), State.Connected)
    step(State.Retrying(1, 1, 2), Input.ProviderClosing(true, 0), State.Retrying(1, 1, 2))
    println("PASS LiveLinkTest: every state x input transition")
}
