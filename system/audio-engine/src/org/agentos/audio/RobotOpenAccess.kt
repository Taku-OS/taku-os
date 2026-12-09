// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONObject

/**
 * The `robot` method of `content://org.agentos.audio.open-access`: `status` reads the robot link and
 * `stop` sends an emergency stop now. With a Live Talk robot session running both go through it;
 * without one they ask the gateway directly, so an Agent can always stop the robot.
 */
internal object RobotOpenAccess {
    /** The pairing token, from the same configuration service that holds the voice keys. Never logged or returned to a caller. */
    fun token(): String = EngineConfig.control(JSONObject().put("op", "robotCredential")).getString("key")

    private fun refusal(code: String) = JSONObject().put("ok", false).put("code", code).put("message", when(code) {
        RobotCodes.DISABLED -> "Robot control is off. Turn it on in Taku Audio and choose MOSS-Live"
        RobotCodes.NOT_CONFIGURED -> "Set the robot address and token in Taku Audio first"
        RobotCodes.UNREACHABLE -> "The robot gateway did not answer"
        RobotCodes.UNAUTHORIZED -> "The robot gateway refused the saved token"
        RobotCodes.NOT_READY -> "The robot is not ready"
        RobotCodes.STOPPED -> "The robot was stopped"
        else -> "The robot gateway rejected the request"
    })

    /** [arg] is `status` or `stop`; the caller has already passed the provider's caller rule. */
    fun call(context: Context, arg: String?): JSONObject {
        if(arg != "status" && arg != "stop") throw AudioSettings.failure("INVALID_ARGUMENT")
        val live = AudioSettings.execute(context, AudioSettingsCommand.Read).live
        val robot = live.robot
        val off = robot.unavailable(live.provider.profileId)
        val running = RobotRemote.session
        if(arg == "stop") {
            if(running == null && off.isNotEmpty()) return refusal(off)
            val reply = running?.stopNow("agent") ?: RobotControlBridge.oneShot(robot.endpoint, ::token).let { bridge ->
                try { bridge.stop() } finally { bridge.close() }
            }
            if(!reply.ok) return refusal(reply.code)
            return JSONObject().put("ok", true).put("result", JSONObject().put("action", "stop")
                .put("state", MossRobotProtocol.state(reply.state) ?: JSONObject.NULL))
        }
        val (state, reason) = when {
            running != null -> running.status().let { it.state to it.reason }
            off.isNotEmpty() -> "off" to off
            // No session: one read of the gateway (it does not arm the watchdog) tells what is really there.
            else -> RobotControlBridge.oneShot(robot.endpoint, ::token).let { bridge ->
                try { bridge.state() } finally { bridge.close() }
            }.let { reply ->
                if(reply.code == RobotCodes.NOT_CONFIGURED) "off" to reply.code
                else RobotStatus.of(reply.code, reply.state, task = false, held = false).let { (s, r) -> if(reply.ok || r.isNotEmpty()) s to r else "unreachable" to reply.code }
            }
        }
        return JSONObject().put("ok", true).put("result", JSONObject().put("state", state).put("reason", reason)
            .put("endpoint", robot.endpoint).put("enabled", robot.enabled))
    }
}
