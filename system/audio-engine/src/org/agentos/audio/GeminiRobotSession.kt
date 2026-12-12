// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject

/** The Live worker owns one ordered executor. The caller identity only determines where receipts go. */
internal class GeminiRobotSession(
    val brain: SharedRobotBrain,
    private val robot: LiveRobotBridge,
    private val generation: () -> Long,
    private val send: (JSONObject) -> Boolean
) {
    private class Step(val id: String, val name: String, val args: JSONObject, val fence: Long)
    private val queued = ArrayDeque<Step>()
    private val seen = linkedSetOf<String>()
    private val synthetic = mutableSetOf<String>()
    private val notices = ArrayDeque<String>()
    private var active: Step? = null
    private var fence = robot.stopGeneration()
    private var halted = false
    private var lastTelemetry = ""
    private var continuing: String? = null
    private var awaitingView = false
    // A socket-thread stop can answer before the worker has read the corresponding arguments.
    private val earlyStops = mutableMapOf<String, JSONObject>()

    fun declaration(tool: JSONObject): JSONObject {
        val name = tool.getString("name")
        val params = tool.optJSONObject("parameters") ?: JSONObject().put("type", "OBJECT").put("properties", JSONObject())
        val props = params.getJSONObject("properties")
        if (name == RobotProtocol.EXECUTE_MOTION) {
            tool.put("description", "One body-relative movement. Check for a clear path first. There is no automatic obstacle avoidance.")
            props.remove("instruction")
            props.getJSONObject("intent").put("enum", JSONArray(RobotProtocol.INTENTS.drop(1)))
                .put("description", "drive requires distance_cm, turn requires angle_deg, side_step requires direction and distance_cm.")
        }
        when (name) {
            in RobotProtocol.TASK_TOOLS -> props.put("operation", JSONObject().put("type", "STRING")
                .put("enum", JSONArray(listOf("append", "replace")))
                .put("description", "Append in order (default), or replace the current task and all queued steps."))
            RobotProtocol.STOP -> props.put("continue_goal", JSONObject().put("type", "BOOLEAN")
                .put("description", "True only for a tactical pause to reassess. Never for a user stop."))
            RobotProtocol.ASK_USER -> {
                tool.put("behavior", "BLOCKING").put("description", "Pause the plan and have Gemini ask the user for essential missing information.")
                props.put("question", JSONObject().put("type", "STRING").put("description", "One short question in the user's language."))
                params.put("required", JSONArray(listOf("question")))
            }
        }
        return tool.put("parameters", params)
    }

    fun reset() {
        brain.interrupt()
        queued.clear()
        active = null
        seen.clear()
        synthetic.clear()
        earlyStops.clear()
        lastTelemetry = ""
        halted = false
        continuing = null
        awaitingView = false
        notices.clear()
    }

    fun interrupt() {
        brain.interrupt()
        active = null
        halted = true
        continuing = null
        awaitingView = false
        notices.clear()
        clearQueue("Sequence interrupted")
    }

    private fun clearQueue(reason: String) {
        while (queued.isNotEmpty()) skip(queued.removeFirst(), reason)
    }

    /** Publish changed telemetry alongside accepted views. Keep it out of the conversation while speaking. */
    fun seed() {
        val telemetry = robot.telemetry()?.toString() ?: return
        if (telemetry == lastTelemetry) return
        val text = "Robot telemetry, observations only: $telemetry"
        val turn = JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text)))
        if (!send(JSONObject().put("clientContent", JSONObject().put("turnComplete", false).put("turns", JSONArray().put(turn))))) return
        lastTelemetry = telemetry
        brain.event("state", text)
    }

    fun frame(jpeg: ByteArray) {
        seed()
        if ((!halted || awaitingView) && (robot.stopLatched() || robot.stopGeneration() != fence)) interrupt()
        if (awaitingView && !robot.stopLatched() && robot.stopGeneration() == fence) {
            awaitingView = false
            halted = false
            RobotTrace.log("MCU", "tactical stop confirmed, reassess fresh view")
        }
        brain.frame(jpeg, watch = !halted && active != null)
    }

    fun user(text: String) {
        seed()
        brain.event("user", text)
        if (RobotProtocol.isActiveStopCommand(text) || robot.stopLatched()) {
            interrupt()
            return
        }
        if (robot.stopGeneration() != fence) interrupt()
        fence = robot.stopGeneration()
        halted = false
        continuing = null
        awaitingView = false
        brain.plan()
    }

    fun proposal(p: SharedRobotBrain.Proposal) {
        if (!brain.accept(p) || halted || robot.stopLatched() || robot.stopGeneration() != fence) {
            RobotTrace.log("Astra", "discard stale revision=${p.revision}")
            return
        }
        when {
            p.name.isNotEmpty() -> submit(p.callId, p.name, JSONObject(p.arguments), true)
            p.note == "WATCH" -> brain.plan(deferUntilFrame = true)
            p.note.isNotBlank() -> notice(p.note)
        }
    }

    private fun notice(text: String) {
        if (notices.size >= 16) notices.removeFirst()
        notices.addLast(text)
    }

    // A client turn can interrupt speech. Deliver Astra's observations only when the channel is idle.
    fun flush() {
        if (notices.isEmpty()) return
        val text = "Shared robot observations. Do not repeat actions already taken.\n" + notices.joinToString("\n")
        if (send(GeminiRobotWire.turn(text, emptyList()))) {
            notices.clear()
            brain.event("context", text)
        }
    }

    fun cancel(id: String): Boolean {
        if (id in synthetic) return false
        if (queued.removeAll { it.id == id }) {
            brain.event("cancel", id)
            if (!halted) brain.plan()
            return true
        }
        if (active?.id == id) interrupt()
        return robot.cancel(id)
    }

    fun submit(id: String, name: String, args: JSONObject, astra: Boolean = false) {
        if (!seen.add(id)) return
        if (seen.size > 256) seen.remove(seen.first())
        if (astra) synthetic.add(id)
        val step = Step(id, name, args, fence)
        val call = JSONObject().put("id", id).put("name", name).put("args", args)
            .put("source", if (astra) "astra" else "gemini").toString()
        brain.event("call", call)
        if (name == RobotProtocol.STOP) {
            val resume = !halted && !robot.stopLatched() && args.opt("continue_goal") == true
            interrupt()
            if (astra) notice(call)
            start(step)
            fence = robot.stopGeneration()
            if (resume) continuing = id
            earlyStops.remove(id)?.let { stopped(id, it) }
            return
        }
        if (astra) notice(call)
        if (halted || robot.stopLatched() || robot.stopGeneration() != fence) {
            skip(step, "Stopped. Wait for a new user request or confirmed tactical stop and fresh view.")
            return
        }
        RobotProtocol.sharedError(name, args)?.let { skip(step, it); return }
        when {
            name == RobotProtocol.ASK_USER -> {
                interrupt()
                robot.holdForQuestion()
                val question = args.getString("question").trim()
                val body = JSONObject().put("tool", name).put("ok", true).put("ask_user", question)
                reply(id, body, true)
                RobotTrace.log("MCU", "paused for clarification")
                return
            }
            name !in RobotProtocol.TASK_TOOLS -> start(step)
            args.optString("operation") == "replace" -> {
                clearQueue("Replaced by a revised plan")
                start(step)
            }
            active == null -> start(step)
            queued.size >= 8 -> { skip(step, "Sequence full"); return }
            else -> {
                queued.addLast(step)
                RobotTrace.log("MCU", "queued $id depth=${queued.size}")
            }
        }
        if (!halted) brain.plan()
    }

    private fun start(step: Step) {
        if (step.name in RobotProtocol.TASK_TOOLS) active = step
        RobotTrace.log("MCU", "dispatch ${step.id} ${step.name} ${step.args}")
        robot.toolCall(generation(), step.id, step.name, step.args.toString(), step.fence)
    }

    private fun skip(step: Step, reason: String) {
        reply(step.id, JSONObject().put("tool", step.name).put("ok", false).put("error", reason), false)
    }

    private fun reply(id: String, body: JSONObject, speak: Boolean) {
        val observation = JSONObject().put("id", id).put("result", body).toString()
        brain.event("result", observation)
        if (synthetic.remove(id)) notice(observation)
        else send(GeminiRobotWire.response(id, body.getString("tool"), body, speak))
    }

    private fun stopped(id: String, body: JSONObject) {
        reply(id, body, true)
        if (continuing != id) return
        continuing = null
        if (body.optBoolean("ok") && !robot.stopLatched() && robot.stopGeneration() == fence) {
            awaitingView = true
            brain.plan(deferUntilFrame = true)
        }
    }

    fun answer(output: RobotFastPath.Signal.Output, result: JSONObject) {
        val body = JSONObject(result.toString())
        val id = output.callId
        robot.telemetry()?.let { body.put("telemetry", it) }
        if (body.optString("tool") == RobotProtocol.STOP) {
            if (id !in seen) earlyStops[id] = body else stopped(id, body)
            return
        }
        // The legacy hints can suggest the free-text motion tool, unavailable to either partner.
        body.remove("next")
        val step = active?.takeIf { it.id == id }
        if (step != null && queued.isNotEmpty()) body.put("queued_steps", queued.size)
        reply(id, body, output.reply && (step == null || queued.isEmpty()))
        if (step == null) {
            if (body.optString("tool") == RobotProtocol.GESTURE && !halted) brain.plan(deferUntilFrame = true)
            return
        }
        active = null
        if (robot.stopGeneration() != step.fence || robot.stopLatched()) {
            interrupt()
            return
        }
        if (!body.optBoolean("ok") || output.result.running) {
            clearQueue("Previous step did not finish safely")
        } else if (queued.isNotEmpty()) start(queued.removeFirst())
        brain.plan(deferUntilFrame = true)
    }
}
