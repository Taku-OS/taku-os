// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * What the user hears while a Live Talk connection is being set up. The start cue (tone and haptic)
 * plays once when the session opens; this decides the soft "dialing" pulse that follows while the
 * engine is connecting or reconnecting, and makes sure it is silent before the microphone uploads.
 *
 * Idle → WakeAck (start cue still ringing, [delayMs]) → Dialing (one pulse every [beatMs]) →
 * Connected, or back to Idle (cold standby, mute), or Stopped (session over; nothing plays again).
 * A connection that is ready within [delayMs] never pulses at all.
 *
 * Pure and single-threaded (the driver's worker); the Android side lives in [LiveConnectCue].
 */
internal class LiveConnectCuePolicy(private val delayMs: Long = DELAY_MS, private val beatMs: Long = BEAT_MS) {
    enum class Phase { Idle, WakeAck, Dialing, Connected, Stopped }

    sealed interface Effect {
        /** Play pulse [n] of this connect attempt. */
        data class Beat(val n: Int) : Effect
        /** Stop any pulse now and release the tone player. */
        data class Silence(val reason: String, val beats: Int, val waitedMs: Long) : Effect
        /** A short haptic tick: connected after the user actually heard dialing. */
        object ConnectedTick : Effect
    }

    /** Where effects go: the tone/haptic player on a phone, a recorder in host tests. */
    interface Sink {
        /** Ringer is normal and Do Not Disturb is off; read only when a pulse is due. */
        fun audible(): Boolean
        fun apply(effect: Effect)
    }

    var phase = Phase.Idle; private set
    /** Audible pulses in the current (or last finished) connect attempt. */
    var beats = 0; private set
    private var since = 0L
    private var next = 0L

    private val waiting get() = phase == Phase.WakeAck || phase == Phase.Dialing

    /** The engine reported `connecting` or `reconnecting`. Repeats while already waiting keep the rhythm. */
    fun connecting(now: Long): List<Effect> {
        if(phase == Phase.Stopped || waiting) return emptyList()
        phase = Phase.WakeAck; since = now; next = now + delayMs; beats = 0
        return emptyList()
    }

    /** A pulse is due: the driver may first hand the wake capture over (see MossLiveDriver.releaseWakeForDialing). */
    fun due(now: Long): Boolean = waiting && now >= next

    /**
     * Called every worker turn while not connected. While a wake capture holds the microphone ([micHeld]:
     * its audio becomes the preroll) a due pulse waits, and plays on the first turn the microphone is
     * free. In silent, vibrate or Do Not Disturb mode ([audible] false) a due pulse is skipped, keeping
     * the rhythm. [audible] is only read when due.
     */
    fun tick(now: Long, micHeld: Boolean, audible: () -> Boolean): List<Effect> {
        if(!due(now) || micHeld) return emptyList()
        phase = Phase.Dialing
        next = now + beatMs
        if(!audible()) return emptyList()
        beats++
        return listOf(Effect.Beat(beats))
    }

    /** The provider is ready: silence first, before the microphone starts or any preroll is sent. */
    fun beforeCapture(now: Long): List<Effect> {
        if(phase == Phase.Stopped) return emptyList()
        val silence = Effect.Silence("stopBeforeCapture", beats, if(waiting) now - since else 0L)
        phase = Phase.Connected
        return listOf(silence)
    }

    /** The conversation is live. A tick only when dialing was heard, so a fast connect stays quiet. */
    fun connected(): List<Effect> =
        if(phase == Phase.Connected && beats > 0) { beats = 0; listOf(Effect.ConnectedTick) } else emptyList()

    /** Waiting ended without a connection that continues this session (cold standby, mute). */
    fun idle(reason: String, now: Long): List<Effect> {
        if(!waiting) return emptyList()
        val silence = Effect.Silence(reason, beats, now - since)
        phase = Phase.Idle
        return listOf(silence)
    }

    /** The session failed or closed. Always releases; nothing plays afterwards. */
    fun stopped(reason: String, now: Long): List<Effect> {
        if(phase == Phase.Stopped) return emptyList()
        val silence = Effect.Silence(reason, beats, if(waiting) now - since else 0L)
        phase = Phase.Stopped
        return listOf(silence)
    }

    companion object {
        /** After the start cue (~120 ms) has finished; a connection ready sooner never pulses. */
        const val DELAY_MS = 350L
        const val BEAT_MS = 1_300L

        /** Trailing quiet in the wake command before its microphone is handed over for dialing. */
        const val WAKE_QUIET_MS = 700L

        /**
         * Whether the engine plays the start cue when a client's `audio.session.open` starts Live Talk.
         * Never twice for one start: a client that cued its own entry says so ([clientCued],
         * `startCue: false`); a repeated request key returns the session it already opened ([repeated]).
         * A muted session does not connect. A wake-word start never comes through here: `upgradeWake`
         * plays its own cue when the word is heard.
         */
        fun startCueOnOpen(purpose: String, muted: Boolean, clientCued: Boolean = false, repeated: Boolean = false): Boolean =
            purpose == "LIVE_TALK" && !muted && !clientCued && !repeated
    }
}
