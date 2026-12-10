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
        RobotCodes.DISABLED -> "Robot control is off. Turn it on in Taku Audio and choose a Live provider that supports it (" + AudioProfiles.liveProviders.values.filter { it.supportsRobot }.joinToString(" or ") { it.profileId } + ")"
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
        fun stopped(reply: RobotReply) = if(!reply.ok) refusal(reply.code) else JSONObject().put("ok", true).put("result", JSONObject().put("action", "stop")
            .put("state", RobotProtocol.state(reply.state) ?: JSONObject.NULL))
        // A running session stops first, on its warm connection with its token in memory: no settings read comes before the stop.
        if(arg == "stop") RobotRemote.session?.let { return stopped(it.stopNow("agent")) }
        val live = AudioSettings.execute(context, AudioSettingsCommand.Read).live
        val robot = live.robot
        val off = robot.unavailable(live.provider.profileId)
        val running = RobotRemote.session
        if(arg == "stop") {
            if(running != null) return stopped(running.stopNow("agent"))
            if(off.isNotEmpty()) return refusal(off)
            return stopped(RobotControlBridge.oneShot(robot.endpoint, ::token).let { bridge ->
                try { RobotStop.retry({ ms -> try { Thread.sleep(ms) } catch(_: InterruptedException) { Thread.currentThread().interrupt() } }) { bridge.stop() } } finally { bridge.close() }
            })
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
