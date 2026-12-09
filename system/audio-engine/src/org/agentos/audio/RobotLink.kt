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
    fun health(): RobotReply
    fun state(): RobotReply
    /** Refreshes the robot's 2.5 s dead-man watchdog. */
    fun heartbeat(): RobotReply
    /** Emergency stop. Never waits behind another call of this link. */
    fun stop(): RobotReply
    fun executeMotion(args: JSONObject, expectedStopEpoch: Long): RobotReply
    fun recover(expectedStopEpoch: Long): RobotReply
    fun playMotion(args: JSONObject, expectedStopEpoch: Long): RobotReply
    fun gesture(args: JSONObject): RobotReply
    /** Long-polls [taskId] until it is done, [cancelled] turns true, a call fails or [budgetMs] has passed; returns the last answer. */
    fun awaitTask(taskId: String, budgetMs: Long, cancelled: () -> Boolean): RobotReply
    /** Cancels calls in flight; later calls fail fast. */
    fun close()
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
        fun status(): LiveAudioEvent.Robot
        /** Stops the robot on the calling thread and returns the gateway's answer. */
        fun stopNow(reason: String): RobotReply
        /** Robot control was switched off in settings: stop the robot and end robot mode for this session. */
        fun revoke(reason: String)
    }
    @Volatile var session: Session? = null
}
