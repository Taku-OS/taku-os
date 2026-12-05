// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.agentos.audio.LiveConnectCuePolicy.Effect
import org.agentos.audio.LiveConnectCuePolicy.Phase

private val loud = { true }

/** Drives [policy] from [from] to [to] in 10 ms worker turns, as MossLiveDriver.step does. */
private fun run(policy: LiveConnectCuePolicy, from: Long, to: Long, micHeld: Boolean = false, audible: () -> Boolean = loud): List<Effect> {
    val out = mutableListOf<Effect>()
    var now = from
    while(now <= to) { out += policy.tick(now, micHeld, audible); now += 10 }
    return out
}

fun main() {
    // The start cue plays once per session: a wake-word session already played it when the word was heard.
    check(LiveConnectCuePolicy.startCueOnOpen("LIVE_TALK", fromWake = false, muted = false)) { "power key / UI start" }
    check(!LiveConnectCuePolicy.startCueOnOpen("LIVE_TALK", fromWake = true, muted = false)) { "wake already cued in upgradeWake" }
    check(!LiveConnectCuePolicy.startCueOnOpen("LIVE_TALK", fromWake = false, muted = true)) { "a muted session does not connect" }
    check(!LiveConnectCuePolicy.startCueOnOpen("LIVE_TALK", fromWake = false, muted = false, clientCued = true)) { "Taku Agent cued its entry when pressed" }
    check(!LiveConnectCuePolicy.startCueOnOpen("LIVE_TALK", fromWake = false, muted = false, repeated = true)) { "a repeated request key returns the same session" }
    for(other in listOf("DICTATION", "SPEAK", "MEDIA_TRANSLATE", "CALL_TRANSLATE")) check(!LiveConnectCuePolicy.startCueOnOpen(other, false, false)) { other }
    println("PASS start cue: once per Live start; not for a wake word, a client-cued entry, a repeated key or other purposes")

    // A connection ready before the delay never pulses and gives no connected tick.
    LiveConnectCuePolicy().let { p ->
        check(p.connecting(0).isEmpty() && p.phase == Phase.WakeAck)
        check(run(p, 0, 340).isEmpty() && p.phase == Phase.WakeAck)
        val silence = p.beforeCapture(340).single() as Effect.Silence
        check(silence.reason == "stopBeforeCapture" && silence.beats == 0 && silence.waitedMs == 340L) { "$silence" }
        check(p.connected().isEmpty() && p.phase == Phase.Connected)
    }
    println("PASS fast connect: ready within 350 ms plays no dialing pulse and no connected tick")

    // A slow connect pulses after the delay, then every 1.3 s; silence comes before capture, then one tick.
    LiveConnectCuePolicy().let { p ->
        p.connecting(1_000)
        val beats = run(p, 1_000, 4_000)
        check(beats == listOf(Effect.Beat(1), Effect.Beat(2), Effect.Beat(3))) { "$beats" }
        check(p.phase == Phase.Dialing && p.beats == 3)
        // A repeated connecting (rejected resume reopens) keeps the rhythm instead of restarting it.
        check(p.connecting(4_000).isEmpty() && p.beats == 3)
        val silence = p.beforeCapture(4_100).single() as Effect.Silence
        check(silence.reason == "stopBeforeCapture" && silence.beats == 3 && silence.waitedMs == 3_100L) { "$silence" }
        check(run(p, 4_100, 9_000).isEmpty()) { "nothing pulses once connected" }
        check(p.connected() == listOf(Effect.ConnectedTick))
        check(p.connected().isEmpty()) { "one tick per connect" }
    }
    println("PASS slow connect: pulses at 350 ms then every 1.3 s; silence before capture; one connected tick")

    // Reconnecting dials again; a worker stall never bursts the missed pulses out at once.
    LiveConnectCuePolicy().let { p ->
        p.connecting(0); p.beforeCapture(100); p.connected()
        p.connecting(10_000)
        check(p.phase == Phase.WakeAck && p.beats == 0)
        check(p.tick(10_349, false, loud).isEmpty())
        check(p.tick(10_350, false, loud) == listOf(Effect.Beat(1)))
        check(p.tick(15_000, false, loud) == listOf(Effect.Beat(2)) && p.tick(15_010, false, loud).isEmpty()) { "stall: one pulse, not four" }
        check(p.tick(16_300, false, loud) == listOf(Effect.Beat(3)))
    }
    println("PASS reconnecting: dials again from a fresh delay; a stalled worker plays one pulse, not a burst")

    // Silent, vibrate and Do Not Disturb never sound; a wake capture holding the microphone (its audio
    // becomes the preroll) never hears a pulse either. The rhythm is kept, so sound resumes on the beat.
    LiveConnectCuePolicy().let { p ->
        var asked = 0
        p.connecting(0)
        check(run(p, 0, 340) { asked++; false }.isEmpty() && asked == 0) { "the ringer is only read when a pulse is due" }
        check(run(p, 350, 3_000) { asked++; false }.isEmpty() && asked == 3 && p.phase == Phase.Dialing && p.beats == 0)
        val silence = p.beforeCapture(3_000).single() as Effect.Silence
        check(silence.beats == 0 && p.connected().isEmpty()) { "no tick when nothing was heard" }
    }
    LiveConnectCuePolicy().let { p ->
        p.connecting(0)
        check(!p.due(340) && p.due(350))
        check(run(p, 0, 3_000, micHeld = true).isEmpty() && p.beats == 0) { "wake handoff: no pulse into the preroll" }
        check(p.due(3_000)) { "a held pulse stays due" }
        check(p.tick(3_010, false, loud) == listOf(Effect.Beat(1))) { "the capture released: the pulse plays on that turn" }
        check(run(p, 3_020, 4_400) == listOf(Effect.Beat(2)) && p.beats == 2) { "then the normal rhythm" }
    }
    println("PASS quiet modes: silent/vibrate/DND and a held wake capture never pulse")

    // Every way out of waiting silences at once and releases the player.
    for(reason in listOf("failed", "closed", "released")) LiveConnectCuePolicy().let { p ->
        p.connecting(0); run(p, 0, 2_000)
        val silence = p.stopped(reason, 2_000).single() as Effect.Silence
        check(silence.reason == reason && silence.beats == 2 && silence.waitedMs == 2_000L) { "$silence" }
        check(p.phase == Phase.Stopped)
        check(p.connecting(2_100).isEmpty() && run(p, 2_100, 9_000).isEmpty() && p.beforeCapture(9_000).isEmpty() && p.connected().isEmpty()) { "$reason is final" }
        check(p.stopped("released", 9_000).isEmpty()) { "released once" }
    }
    // A closed session that was connected still releases (the player may linger from an earlier attempt).
    LiveConnectCuePolicy().let { p ->
        p.connecting(0); p.beforeCapture(10); p.connected()
        check((p.stopped("closed", 50).single() as Effect.Silence).waitedMs == 0L)
    }
    for(reason in listOf("cold_standby", "muted")) LiveConnectCuePolicy().let { p ->
        p.connecting(0); run(p, 0, 400)
        check((p.idle(reason, 400).single() as Effect.Silence).reason == reason && p.phase == Phase.Idle)
        check(run(p, 400, 5_000).isEmpty()) { "$reason: quiet until the next connect" }
        check(p.idle(reason, 5_000).isEmpty()) { "idle when not waiting changes nothing" }
        p.connecting(5_000)
        check(run(p, 5_000, 5_360) == listOf(Effect.Beat(1))) { "$reason: a later wake dials again" }
    }
    println("PASS stop: failed/closed/released/cold_standby/muted silence immediately; stopped is final")
}
