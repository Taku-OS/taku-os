// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject

/**
 * The two provider wire formats over the one robot protocol: both declare the same five tools with the
 * same parameters and descriptions, each in its provider's shape, and each finds the robot calls in its
 * provider's frames. Whatever is not format (names, rules, results) is asserted once, on [RobotProtocol].
 */
fun main() {
    val specs = RobotProtocol.SPECS
    check(specs.map { it.name } == RobotProtocol.TOOLS && specs.filter { !it.waits }.map { it.name }.toSet() == RobotProtocol.TASK_TOOLS) {
        "five tools in order; the tools that start a gateway task are the ones the model does not wait for" }
    val moss = MossRobotWire.tools(); val gemini = GeminiRobotWire.tools()
    check(moss.map { it.getString("name") } == RobotProtocol.TOOLS && gemini.map { it.getString("name") } == RobotProtocol.TOOLS) { "both wires declare the five tools in order" }
    for((index, spec) in specs.withIndex()) {
        val m = moss[index]; val g = gemini[index]
        check(m.getString("description") == spec.description && g.getString("description") == spec.description) { "${spec.name}: one description" }
        check(m.getString("type") == "function" && m.getString("execution_mode") == (if(spec.waits) "sync" else "async_effect") && !m.getBoolean("read_only")) { "${spec.name}: MOSS execution mode" }
        check(g.getString("behavior") == (if(spec.waits) "BLOCKING" else "NON_BLOCKING") && !g.has("type") && !g.has("execution_mode")) { "${spec.name}: Gemini behavior" }
        val mp = m.getJSONObject("parameters")
        check(mp.getString("type") == "object" && mp.getJSONObject("properties").keySet() == spec.params.map { it.name }.toSet()) { "${spec.name}: MOSS parameters" }
        check(g.has("parameters") == spec.params.isNotEmpty()) { "${spec.name}: Gemini declares parameters only when there are any" }
        for(param in spec.params) {
            val mj = mp.getJSONObject("properties").getJSONObject(param.name)
            val gj = g.getJSONObject("parameters").getJSONObject("properties").getJSONObject(param.name)
            check(mj.getString("type") == param.type && gj.getString("type") == param.type.uppercase()) { "${spec.name}.${param.name}: lower-case type for MOSS, upper-case for Gemini" }
            check(mj.getString("description") == param.description && gj.getString("description") == param.description) { "${spec.name}.${param.name}: one description" }
            val values = param.values?.let { JSONArray(it).toString() }
            check(mj.optJSONArray("enum")?.toString() == values && gj.optJSONArray("enum")?.toString() == values) { "${spec.name}.${param.name}: one enum" }
        }
        val required = spec.required.takeIf { it.isNotEmpty() }?.let { JSONArray(it).toString() }
        check(mp.optJSONArray("required")?.toString() == required && g.optJSONObject("parameters")?.optJSONArray("required")?.toString() == required) { "${spec.name}: required" }
        if(spec.params.isNotEmpty()) check(g.getJSONObject("parameters").getString("type") == "OBJECT") { "${spec.name}: Gemini object type" }
    }
    check(specs.flatMap { it.params }.map { it.type }.toSet() == setOf("string", "number", "integer", "boolean")) { "every schema type both wires map is in use" }
    println("PASS robot wires: MOSS-Live and Gemini Live declare the same five tools, parameters, enums and descriptions, each in its provider's shape")

    // --- Finding the robot calls in a provider's frame ---
    fun names(calls: List<RobotWire.Call>) = calls.map { it.callId to it.name }
    val mossCall = """{"action":"response.function_call_arguments.done","data":{"call_id":"c-1","name":"robot_stop","arguments":"{}"}}"""
    check(names(MossRobotWire.calls(mossCall)) == listOf("c-1" to "robot_stop")) { "a MOSS call: ${names(MossRobotWire.calls(mossCall))}" }
    check(MossRobotWire.calls("""{"action":"output.transcript.done","data":{"text":"I will call robot_stop"}}""").isEmpty() && MossRobotWire.calls("robot_ not json").isEmpty() &&
        MossRobotWire.calls("""{"action":"response.function_call_arguments.done","data":{"call_id":"c-2","name":"taku_agent","arguments":"{}"}}""").isEmpty()) { "MOSS: talk, noise and other tools carry no robot call" }
    val geminiCalls = """{"toolCall":{"functionCalls":[{"id":"g-1","name":"robot_execute_motion","args":{"intent":"drive","distance_cm":30}},{"id":"g-2","name":"taku_agent","args":{"action":"stop"}},{"id":"g-3","name":"robot_stop"}]}}"""
    check(names(GeminiRobotWire.calls(geminiCalls)) == listOf("g-1" to "robot_execute_motion", "g-3" to "robot_stop")) { "Gemini calls: ${names(GeminiRobotWire.calls(geminiCalls))}" }
    check(GeminiRobotWire.calls("""{"serverContent":{"outputTranscription":{"text":"robot_stop"}}}""").isEmpty() && GeminiRobotWire.calls("robot_ not json").isEmpty() &&
        GeminiRobotWire.calls("""{"toolCall":{"functionCalls":[{"id":"","name":"robot_stop"},{"name":"robot_stop"},{"id":"${"x".repeat(257)}","name":"robot_stop"},"robot_stop"]}}""").isEmpty() &&
        GeminiRobotWire.calls("""{"toolCall":{"functionCalls":{"id":"g","name":"robot_stop"}}}""").isEmpty()) { "Gemini: talk, noise, a call without a usable id and a malformed list carry no robot call" }
    println("PASS robot wires: each wire finds the robot calls of its provider's frame and nothing in talk, noise or malformed frames")

    // --- Gemini answers and turns ---
    val walked = GeminiRobotWire.response("g-1", RobotProtocol.EXECUTE_MOTION, JSONObject().put("ok", true), reply = true)
    val answer = walked.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
    check(walked.keySet() == setOf("toolResponse") && answer.keySet() == setOf("id", "name", "response") && answer.getString("id") == "g-1" && answer.getString("name") == RobotProtocol.EXECUTE_MOTION &&
        answer.getJSONObject("response").let { it.getJSONObject("result").getBoolean("ok") && it.getString("scheduling") == "WHEN_IDLE" }) { "a motion's result is acted on when the model is idle: $walked" }
    fun scheduling(tool: String, reply: Boolean) = GeminiRobotWire.response("g", tool, JSONObject(), reply).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        .getJSONObject("response").optString("scheduling")
    check(scheduling(RobotProtocol.EXECUTE_MOTION, false) == "SILENT" && scheduling(RobotProtocol.PLAY_MOTION, false) == "SILENT" && scheduling(RobotProtocol.RECOVER, true) == "WHEN_IDLE") { "a replaced call's answer is silent" }
    check(scheduling(RobotProtocol.GESTURE, true).isEmpty() && scheduling(RobotProtocol.STOP, true).isEmpty() && scheduling(RobotProtocol.STOP, false).isEmpty()) { "a tool the model waits for carries no scheduling" }
    check(scheduling("robot_fly", true) == "WHEN_IDLE") { "an unknown tool's refusal is scheduled like a motion's" }
    val turn = GeminiRobotWire.turn("next", listOf("note one", "note two")).getJSONObject("clientContent")
    check(turn.getBoolean("turnComplete") && turn.getJSONArray("turns").length() == 1 && turn.getJSONArray("turns").getJSONObject(0).let {
        it.getString("role") == "user" && it.getJSONArray("parts").getJSONObject(0).getString("text") == "note one\nnote two\nnext" }) { "one complete client turn, notes first: $turn" }
    println("PASS Gemini robot wire: answers are toolResponse.functionResponses (WHEN_IDLE, SILENT, or none for a blocking tool) and a robot turn is one complete client turn with the waiting notes in front")
}
