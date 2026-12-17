// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * The start cue played when the user is heard asking for Live Talk follows the ringer and Do Not
 * Disturb. [ringerMode] is `AudioManager.RINGER_MODE_*` (0 silent, 1 vibrate, 2 normal);
 * [interruptionFilter] is `NotificationManager.INTERRUPTION_FILTER_*` (0 unknown, 1 all). Do Not
 * Disturb and silent mode stay quiet; vibrate mode only vibrates.
 */
internal object CueFeedback {
    enum class Cue { None, Vibrate, Tone }

    fun cue(ringerMode: Int, interruptionFilter: Int): Cue = when {
        interruptionFilter !in setOf(0, 1) -> Cue.None
        ringerMode == 2 -> Cue.Tone
        ringerMode == 1 -> Cue.Vibrate
        else -> Cue.None
    }
}

/**
 * What the user hears while a Live Talk connection is being set up. The start cue (tone and haptic)
 * plays once when the session opens; this decides the soft "dialing" pulse that follows while the
 * engine is connecting or reconnecting, and makes sure it is silent before the microphone uploads.
 *
 * Idle → StartCue (start cue still ringing, [delayMs]) → Dialing (one pulse every [beatMs]) →
 * Connected, or back to Idle (mute), or Stopped (session over; nothing plays again).
 * A connection that is ready within [delayMs] never pulses at all.
 *
 * Pure and single-threaded (the driver's worker); the Android side lives in [LiveConnectCue].
 */
internal class LiveConnectCuePolicy(private val delayMs: Long = DELAY_MS, private val beatMs: Long = BEAT_MS) {
    enum class Phase { Idle, StartCue, Dialing, Connected, Stopped }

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

    private val waiting get() = phase == Phase.StartCue || phase == Phase.Dialing

    /** The engine reported `connecting` or `reconnecting`. Repeats while already waiting keep the rhythm. */
    fun connecting(now: Long): List<Effect> {
        if(phase == Phase.Stopped || waiting) return emptyList()
        phase = Phase.StartCue; since = now; next = now + delayMs; beats = 0
        return emptyList()
    }

    /**
     * Called every worker turn while not connected. In silent, vibrate or Do Not Disturb mode
     * ([audible] false) a due pulse is skipped, keeping the rhythm. [audible] is only read when due.
     */
    fun tick(now: Long, audible: () -> Boolean): List<Effect> {
        if(!waiting || now < next) return emptyList()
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

    /** Waiting ended without a connection that continues this session (mute). */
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

        /**
         * Whether the engine plays the start cue when a client's `audio.session.open` starts Live Talk.
         * Never twice for one start: a client that cued its own entry says so ([clientCued],
         * `startCue: false`); a repeated request key returns the session it already opened ([repeated]).
         * A muted session does not connect. A "Hey Taku" call ([wake]) was cued when the keyword was heard.
         */
        fun startCueOnOpen(purpose: String, muted: Boolean, clientCued: Boolean = false, repeated: Boolean = false, wake: Boolean = false): Boolean =
            purpose == "LIVE_TALK" && !muted && !clientCued && !repeated && !wake
    }
}
