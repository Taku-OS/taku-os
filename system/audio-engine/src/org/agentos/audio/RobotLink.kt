// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/**
 * One answer from the robot gateway. [code] is "" on success, else a phone error code from
 * [RobotCodes]; [body] is the gateway's JSON (empty when there was none); [error] is the gateway's
 * own error code or the kind of transport failure. None of them ever carries the pairing token.
 */
internal data class RobotReply(val code: String, val body: JSONObject = JSONObject(), val error: String = "") {
    val ok: Boolean get() = code.isEmpty()
    /** The `RobotState` in this answer, wherever the route puts it. */
    val state: JSONObject? get() = body.optJSONObject("state") ?: body.optJSONObject("task")?.optJSONObject("state")
}

/** The robot gateway (`taku-robot/1`) as Live Talk uses it; [RobotControlBridge] is the HTTP client. Every call blocks. */
internal interface RobotLink {
    /** Reads whatever the first call would have to fetch (the pairing token), so a later stop does not wait for it. */
    fun prepare() {}
    fun health(): RobotReply
    fun state(): RobotReply
    /** Refreshes the robot's 2.5 s dead-man watchdog. */
    fun heartbeat(): RobotReply
    /** Emergency stop. Never waits behind another call of this link. */
    fun stop(): RobotReply
    fun executeMotion(args: JSONObject, expectedStopEpoch: Long): RobotReply
    fun recover(expectedStopEpoch: Long): RobotReply
    fun playMotion(args: JSONObject, expectedStopEpoch: Long): RobotReply
    /** Like the task routes, refused with `superseded_by_stop` once a stop moved the gateway past [expectedStopEpoch]. */
    fun gesture(args: JSONObject, expectedStopEpoch: Long): RobotReply
    /**
     * Long-polls [taskId] until it is done, [cancelled] turns true, a call fails or [budgetMs] has passed; returns the last answer.
     * With no budget, or cancelled before the first poll, nothing is sent and the answer is `ROBOT_REJECTED` (`no_budget`, `cancelled`).
     */
    fun awaitTask(taskId: String, budgetMs: Long, cancelled: () -> Boolean): RobotReply
    /**
     * Reads the record of [taskId] once, without waiting for the task: a short request like [state], never a long-poll.
     * The default serves a link that only scripts [awaitTask] (host tests).
     */
    fun task(taskId: String): RobotReply = awaitTask(taskId, 0L) { false }
    /** Cancels calls in flight; later calls fail fast. */
    fun close()
}

/**
 * An emergency stop is not given up after one lost request: up to [ATTEMPTS] tries, [RETRY_MS] apart.
 * Whoever sends heartbeats must hold them back until a stop was acknowledged, so the robot's own
 * watchdog stops it when none of the tries gets through.
 */
internal object RobotStop {
    const val ATTEMPTS = 3
    const val RETRY_MS = 250L

    /** Runs [attempt] until it succeeds or cannot succeed; returns the first success, else the last failure. */
    fun retry(pause: (Long) -> Unit, attempt: () -> RobotReply): RobotReply {
        var reply = attempt()
        var tries = 1
        // No address or no token: another try changes nothing.
        while(!reply.ok && reply.code != RobotCodes.NOT_CONFIGURED && tries < ATTEMPTS) {
            pause(RETRY_MS)
            reply = attempt()
            tries++
        }
        return reply
    }
}

/** What Live Talk shows for the robot link ([LiveAudioEvent.Robot.state] and its reason). */
internal object RobotStatus {
    /**
     * [linkCode] is the last transport verdict ("" when the gateway answered), [state] the last
     * `RobotState` (null before the first answer), [task] whether a call of ours is running, [held]
     * whether the phone stopped the robot and nothing was commanded since.
     */
    fun of(linkCode: String, state: JSONObject?, task: Boolean, held: Boolean): Pair<String, String> = when {
        linkCode == RobotCodes.UNAUTHORIZED -> "unauthorized" to RobotCodes.UNAUTHORIZED
        linkCode == RobotCodes.UNREACHABLE -> "unreachable" to RobotCodes.UNREACHABLE
        state == null -> "connecting" to ""
        MossRobotProtocol.fallen(state) -> "fallen" to RobotCodes.NOT_READY
        held -> "stopped" to RobotCodes.STOPPED
        state.optString("mozi_mode") in setOf("DISARM", "ESTOP", "NEUTRAL") -> "stopped" to RobotCodes.NOT_READY
        task || state.optBoolean("is_moving") || state.optJSONObject("active_task") != null || state.optString("mozi_mode") == "RECOVER" -> "moving" to ""
        else -> "ready" to ""
    }
}

/** The Live Talk robot session running in this process, for callers outside it (the open-access `robot` method). */
internal object RobotRemote {
    interface Session {
        /** The address and token this session was opened with ([AudioRobotSettings.sessionKey]). */
        val key: String
        fun status(): LiveAudioEvent.Robot
        /** Stops the robot on the calling thread and returns the gateway's answer. */
        fun stopNow(reason: String): RobotReply
        /** Robot control was switched off or its address or token changed: stop the robot and end robot mode for this session. */
        fun revoke(reason: String)
    }
    @Volatile var session: Session? = null

    /**
     * The settings are now [next] with Live provider [liveProfileId]. A running session keeps the
     * gateway address and token it started with, so it ends (robot stopped, robot mode over) when
     * robot control was turned off or when either of them changed; the next session uses the new ones.
     */
    fun settingsChanged(next: AudioRobotSettings, liveProfileId: String) {
        val running = session ?: return
        if(!next.active(liveProfileId) || running.key != next.sessionKey()) running.revoke("settings")
    }

    /** The pairing token was saved or removed: whatever the masked tail shows, the running session's token is no longer the saved one. */
    fun tokenChanged() { session?.revoke("token") }
}
