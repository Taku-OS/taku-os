// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Keeps a multi-step robot goal from stalling. After a result that expects another tool call (the
 * robot stopped short of the goal, or fell), the model sometimes only says "I'll keep going", or says
 * nothing. This decides when to remind it, at most [maxNudges] times per episode. A new user input
 * ends the episode; any robot tool call disarms it. It also holds the one turn a late result asks
 * for until nobody speaks ([announce]). One thread only (the driver's worker).
 */
internal class RobotStallGuard(private val maxNudges: Int = MAX_NUDGES) {
    private var follow = MossRobotProtocol.Follow.None
    /** The stop generation the guard was armed in; a stop since then cancels it. */
    private var generation = 0L
    /** When silence since the result counts as a stall, or 0. */
    private var silentAt = 0L
    /** When a reminder is due after a reply that only talked, or 0. */
    private var nudgeAt = 0L
    var nudges = 0
        private set
    /** The turn of a late result that is still to be given ([announce]), and what that result asks for. */
    private var cue: String? = null
    private var cueFollow = MossRobotProtocol.Follow.None
    val armed: Boolean get() = follow != MossRobotProtocol.Follow.None
    /** A late result waits for a quiet moment to be told. */
    val waiting: Boolean get() = cue != null

    /**
     * A result with no call left to answer (the motion outlived its call) reached the model as silent
     * context. [text] gives the model its turn for it: [due] hands it out as soon as nobody speaks,
     * once, and from then on the result is watched like any other that asks for [next]. It is not a
     * reminder and does not count as one.
     */
    fun announce(text: String, next: MossRobotProtocol.Follow, stopGeneration: Long) {
        disarm()
        cue = text; cueFollow = next; generation = stopGeneration
    }

    /** A result asking for [next] reached the model (generation [stopGeneration]). */
    fun arm(next: MossRobotProtocol.Follow, stopGeneration: Long, now: Long) {
        follow = next; generation = stopGeneration; nudgeAt = 0L
        silentAt = if(next == MossRobotProtocol.Follow.None || nudges >= maxNudges) 0L
            else now + if(next == MossRobotProtocol.Follow.Recover) RECOVER_SILENCE_MS else MOVE_SILENCE_MS
        if(nudges >= maxNudges) follow = MossRobotProtocol.Follow.None
    }

    /** The model called a robot tool; `robot_stop` also ends the episode. */
    fun toolCalled(stop: Boolean) = disarm(resetEpisode = stop)

    /** The user said or typed something new: whatever was pending is theirs to redirect. */
    fun userInput() = disarm(resetEpisode = true)

    fun disarm(resetEpisode: Boolean = false) {
        follow = MossRobotProtocol.Follow.None; silentAt = 0L; nudgeAt = 0L; cue = null
        if(resetEpisode) nudges = 0
    }

    /** The model started answering: it is not silent, so only what it says decides now. */
    fun replyStarted() { if(armed) silentAt = 0L }

    /** The model's reply ended with [text] and without a tool call. */
    fun replyEnded(text: String, now: Long) {
        if(!armed) return
        silentAt = 0L
        val recover = follow == MossRobotProtocol.Follow.Recover
        val talked = if(recover) MossRobotProtocol.unexecutedRecovery(text) else MossRobotProtocol.unexecutedMotion(text)
        // After a fall anything but the tool call is a stall; otherwise a plain arrival report ends the watch.
        if(talked != null || recover) nudgeAt = now + if(talked != null) TALK_DELAY_MS else RECOVER_REPLY_MS
        else disarm()
    }

    /**
     * The reminder to send now, or null. It waits while anyone is [speaking] or the robot is still
     * [moving], and is dropped when the robot's state no longer matches what the reminder is about.
     */
    fun due(now: Long, stopGeneration: Long, speaking: Boolean, moving: Boolean, fallen: Boolean): String? {
        cue?.let { text ->
            if(stopGeneration != generation) { disarm(); return null }
            if(speaking || moving) return null
            arm(cueFollow, generation, now)
            cue = null
            return text
        }
        if(!armed) return null
        if(stopGeneration != generation) { disarm(); return null }
        val at = if(nudgeAt != 0L) nudgeAt else silentAt
        if(at == 0L || now < at || speaking || moving) return null
        val recover = follow == MossRobotProtocol.Follow.Recover
        if(recover != fallen) { disarm(); return null }
        nudges++
        nudgeAt = 0L
        if(nudges >= maxNudges) disarm()
        else silentAt = now + if(recover) RECOVER_SILENCE_MS else MOVE_SILENCE_MS
        return if(recover) MossRobotProtocol.NUDGE_RECOVER else MossRobotProtocol.NUDGE_MOVE
    }

    companion object {
        const val MAX_NUDGES = 2
        const val MOVE_SILENCE_MS = 6_500L
        const val RECOVER_SILENCE_MS = 5_000L
        const val TALK_DELAY_MS = 1_000L
        const val RECOVER_REPLY_MS = 2_500L
    }
}
