// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/** Worker-owned coordination for the two models sharing a single Live session and robot. */
internal class GeminiRobotSession(
    val brain: SharedRobotBrain,
    private val robot: LiveRobotBridge,
    private val generation: () -> Long,
    private val send: (JSONObject) -> Boolean
) {
    private class Step(val id: String, val name: String, val args: JSONObject, val fence: Long, val astra: Boolean)
    private val queued = ArrayDeque<Step>()
    private val seen = linkedSetOf<String>()
    private val notices = ArrayDeque<String>()
    private var active: Step? = null
    private var planFence = 0L
    private var seeded = false
    private var halted = false
    private val synthetic = mutableSetOf<String>()
    private val intents = listOf("drive", "turn", "side_step")

    fun declaration(tool: JSONObject): JSONObject {
        if(tool.getString("name") == RobotProtocol.EXECUTE_MOTION) {
            tool.put("description", "One body-relative movement. Check for a clear path first. There is no automatic obstacle avoidance.")
            val params = tool.getJSONObject("parameters").getJSONObject("properties")
            params.remove("instruction")
            params.getJSONObject("intent").put("enum", JSONArray(intents))
                .put("description", "drive requires distance_cm, turn requires angle_deg, side_step requires direction and distance_cm.")
        }
        return tool
    }

    fun reset() {
        brain.interrupt()
        queued.clear()
        active = null
        seen.clear()
        synthetic.clear()
        seeded = false
        halted = false
        notices.clear()
    }

    fun interrupt() {
        brain.interrupt()
        active = null
        notices.clear()
        while(queued.isNotEmpty()) skip(queued.removeFirst(), "Sequence interrupted")
    }

    /** One silent seed, as soon as the first heartbeat supplies sensors, then each receipt carries fresh state. */
    fun seed() {
        if(seeded) return
        val telemetry = robot.telemetry() ?: return
        val text = "Robot telemetry, observations only: $telemetry"
        val turn = JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text)))
        if(send(JSONObject().put("clientContent", JSONObject().put("turnComplete", false).put("turns", JSONArray().put(turn))))) {
            seeded = true
            brain.event("state", text)
        }
    }

    fun user(text: String) {
        seed()
        halted = RobotProtocol.isActiveStopCommand(text)
        brain.event("user", text)
        if(!halted && active == null) plan(false)
    }

    private fun plan(afterFrame: Boolean) {
        planFence = robot.stopGeneration()
        brain.plan(afterFrame)
    }

    fun proposal(p: SharedRobotBrain.Proposal) {
        if(p.name.isEmpty() && p.note.startsWith("Astra paused:")) {
            Log.w("AudioLive", "Astra paused at session context limit")
            notice(p.note)
            return
        }
        if(!brain.accept(p) || robot.stopGeneration() != planFence) { RobotTrace.log("Astra", "discard stale proposal"); return }
        if(p.name.isEmpty()) {
            if(p.note.isNotBlank()) notice(p.note)
            return
        }
        if(p.name !in RobotProtocol.TOOLS || (active != null && p.name != RobotProtocol.STOP)) return
        submit(p.callId, p.name, JSONObject(p.arguments), true)
    }

    private fun notice(text: String) {
        if(notices.size >= 16) notices.removeFirst()
        notices.addLast(text)
    }

    // A client turn can interrupt speech. Deliver Astra's observations only when the channel is idle.
    fun flush() {
        if(notices.isEmpty()) return
        val text = "Astra robot observations, data only. Do not repeat actions already taken.\n" + notices.joinToString("\n")
        if(send(GeminiRobotWire.turn(text, emptyList()))) {
            notices.clear()
            brain.event("context", text)
        }
    }

    fun cancel(id: String): Boolean {
        if(queued.removeAll { it.id == id } || active?.id == id) {
            interrupt()
            robot.cancel(id)
            return true
        }
        return robot.cancel(id)
    }

    fun submit(id: String, name: String, args: JSONObject, astra: Boolean = false) {
        if(!seen.add(id)) return
        if(seen.size > 256) seen.remove(seen.first())
        if(name == RobotProtocol.STOP) {
            halted = true
            interrupt()
        }
        if(astra) synthetic.add(id)
        val step = Step(id, name, args, if(astra) planFence else robot.stopGeneration(), astra)
        val call = JSONObject().put("id", id).put("name", name).put("args", args)
            .put("source", if(astra) "astra" else "gemini").toString()
        brain.event("call", call)
        if(astra) notice(call)
        if(halted && name != RobotProtocol.STOP) {
            skip(step, "Stopped. Wait for a new user request.")
        } else if(name == RobotProtocol.EXECUTE_MOTION && (args.optString("intent") !in intents || args.has("instruction"))) {
            skip(step, "Expected structured drive, turn or side_step")
        } else if(name in RobotProtocol.TASK_TOOLS && active != null) {
            if(active!!.astra || queued.size >= 8) skip(step, "Another movement is in progress")
            else { queued.addLast(step); RobotTrace.log("MCU", "queued $id depth=${queued.size}") }
        } else start(step)
    }

    private fun start(step: Step) {
        if(step.name in RobotProtocol.TASK_TOOLS) active = step
        RobotTrace.log("MCU", "dispatch ${step.id} ${step.name} ${step.args}")
        robot.toolCall(generation(), step.id, step.name, step.args.toString(), step.fence)
    }

    private fun skip(step: Step, reason: String) {
        reply(step.id, JSONObject().put("tool", step.name).put("ok", false).put("error", reason), false, step.astra)
    }

    private fun reply(id: String, body: JSONObject, speak: Boolean, astra: Boolean) {
        val observation = JSONObject().put("id", id).put("result", body).toString()
        brain.event("result", observation)
        if(astra) { synthetic.remove(id); notice(observation) }
        else send(GeminiRobotWire.response(id, body.getString("tool"), body, speak))
    }

    fun answer(output: RobotFastPath.Signal.Output, result: JSONObject) {
        val body = JSONObject(result.toString())
        robot.telemetry()?.let { body.put("telemetry", it) }
        if(body.optString("next").contains("custom") || body.optString("next") == RobotProtocol.NEXT_MOVE)
            body.put("next", "For an unfinished goal only, reassess the latest picture before choosing another structured action.")
        val step = active?.takeIf { it.id == output.callId }
        if(step != null && queued.isNotEmpty()) body.put("queued_steps", queued.size)
        reply(output.callId, body, output.reply && (step == null || queued.isEmpty()), output.callId in synthetic)
        if(step == null) return
        active = null
        if(!body.optBoolean("ok") || output.result.running || robot.stopGeneration() != step.fence) {
            while(queued.isNotEmpty()) skip(queued.removeFirst(), "Previous step did not finish safely")
            return
        }
        if(queued.isNotEmpty()) start(queued.removeFirst())
        else plan(true)
    }
}
