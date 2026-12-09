// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/** The broker's side of the robot settings: keeps what was configured and reports the token only masked. */
internal object RobotFakes {
    var robot = AudioRobotSettings()
    fun apply(request: JSONObject) {
        when (request.optString("action")) {
            // As the broker: a patch. Omitted fields keep their stored value, and the merged result is what gets validated.
            "configureLiveRobot" -> {
                val fields = request.keySet() - setOf("op", "action")
                if (fields.isEmpty() || !setOf("enabled", "endpoint", "fps").containsAll(fields)) throw AudioFailure("INVALID_ARGUMENT", "fields")
                val merged = robot.copy(enabled = if (request.has("enabled")) request.getBoolean("enabled") else robot.enabled,
                    endpoint = if (request.has("endpoint")) request.getString("endpoint") else robot.endpoint,
                    fps = if (request.has("fps")) request.getInt("fps") else robot.fps)
                if (merged.enabled && merged.endpoint.isEmpty()) throw AudioFailure("INVALID_ARGUMENT", "enabled without an address")
                robot = merged
            }
            "saveRobotToken" -> robot = robot.copy(tokenConfigured = true, tokenMasked = "••••" + request.getString("key").takeLast(4))
            "removeRobotToken" -> robot = robot.copy(tokenConfigured = false, tokenMasked = null)
        }
    }
}

/** Stands in for the HTTP client (it has its own test against a local gateway): records what the provider asked of which address. */
internal class RobotControlBridge private constructor(private val endpoint: String) {
    fun stop(): RobotReply { calls.add("stop $endpoint"); at.add(System.nanoTime() / 1_000_000); return answer() }
    fun state(): RobotReply { calls.add("state $endpoint"); return answer() }
    fun close() { closed++ }
    private fun answer() = if (fail.isEmpty()) RobotReply("", JSONObject().put("ok", true).put("state",
        JSONObject().put("mozi_mode", mode).put("is_moving", false).put("fallen", false).put("stop_epoch", 7).put("cmd_seq", 21)))
        else RobotReply(fail, error = "scripted")
    companion object {
        val calls = ArrayList<String>()
        /** When each call was made (ms), to see the pause between stop tries. */
        val at = ArrayList<Long>()
        var closed = 0
        var fail = ""
        var mode = "STAND"
        fun oneShot(endpoint: String, token: () -> String) = RobotControlBridge(endpoint)
    }
}
