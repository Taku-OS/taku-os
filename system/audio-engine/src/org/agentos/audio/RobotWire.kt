// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject

/**
 * One Live provider's wire format for the robot tools: how [RobotProtocol.SPECS] are declared to its
 * model, and which robot calls one of its text frames carries. Everything else about robot mode
 * ([RobotProtocol], [RobotFastPath], [LiveRobotBridge]) is the same for every provider, so a new
 * provider's robot support is one object like these two and the bridge's host in its driver.
 */
internal interface RobotWire {
    /** A robot call found in a provider frame, before the driver's worker has handled that frame. */
    class Call(val callId: String, val name: String)

    /** The tool declarations for the provider's session setup, in the order of [RobotProtocol.TOOLS]. */
    fun tools(): List<JSONObject>

    /**
     * The `robot_*` calls in [frame], a raw text frame as it arrived on the socket thread, or none: also
     * for a frame that cannot be parsed. Cheap for the frames that carry no robot call, which is nearly all.
     */
    fun calls(frame: String): List<Call>

    companion object {
        /** A call id a driver accepts: the same bound every driver applies before it acts on a call. */
        fun usable(callId: String, name: String): Boolean = RobotProtocol.isRobotTool(name) && callId.isNotBlank() && callId.length <= 256
    }
}

/** MOSS-Live: `session.update` function tools with an `execution_mode`, calls in `response.function_call_arguments.done` and `response.done`. */
internal object MossRobotWire : RobotWire {
    private fun param(param: RobotProtocol.Param) = JSONObject().put("type", param.type)
        .apply { param.values?.let { put("enum", JSONArray(it)) } }.put("description", param.description)

    override fun tools(): List<JSONObject> = RobotProtocol.SPECS.map { spec ->
        val properties = JSONObject()
        for(param in spec.params) properties.put(param.name, param(param))
        // `sync` holds the model until the answer; `async_effect` lets it talk while the motion runs.
        JSONObject().put("type", "function").put("name", spec.name).put("execution_mode", if(spec.waits) "sync" else "async_effect").put("read_only", false)
            .put("description", spec.description)
            .put("parameters", JSONObject().put("type", "object").put("properties", properties)
                .apply { if(spec.required.isNotEmpty()) put("required", JSONArray(spec.required)) })
    }

    override fun calls(frame: String): List<RobotWire.Call> {
        if(!frame.contains("robot_")) return emptyList()
        val found = when(val event = runCatching { MossWireProtocol.parse(frame) }.getOrNull()) {
            is MossWireProtocol.Event.ToolCall -> listOf(event)
            is MossWireProtocol.Event.ToolCalls -> event.calls
            else -> emptyList()
        }
        return found.filter { RobotWire.usable(it.callId, it.name) }.map { RobotWire.Call(it.callId, it.name) }
    }
}

/**
 * Gemini Live (`BidiGenerateContent`): `functionDeclarations` with upper-case schema types, calls in
 * `toolCall.functionCalls`, answers as `toolResponse.functionResponses`.
 *
 * A motion tool is `NON_BLOCKING`: the model keeps talking while MOZI walks and gets the result when the
 * motion has ended. `robot_gesture` and `robot_stop` finish inside one gateway request, so they are
 * `BLOCKING` and the model has the real outcome before it says anything.
 */
internal object GeminiRobotWire : RobotWire {
    private fun type(type: String) = when(type) { "string" -> "STRING"; "number" -> "NUMBER"; "integer" -> "INTEGER"; "boolean" -> "BOOLEAN"; else -> error("unknown robot parameter type $type") }

    override fun tools(): List<JSONObject> = RobotProtocol.SPECS.map { spec ->
        val declaration = JSONObject().put("name", spec.name).put("behavior", if(spec.waits) "BLOCKING" else "NON_BLOCKING").put("description", spec.description)
        if(spec.params.isNotEmpty()) {
            val properties = JSONObject()
            for(param in spec.params) properties.put(param.name, JSONObject().put("type", type(param.type))
                .apply { param.values?.let { put("enum", JSONArray(it)) } }.put("description", param.description))
            declaration.put("parameters", JSONObject().put("type", "OBJECT").put("properties", properties)
                .apply { if(spec.required.isNotEmpty()) put("required", JSONArray(spec.required)) })
        }
        declaration
    }

    override fun calls(frame: String): List<RobotWire.Call> {
        if(!frame.contains("robot_")) return emptyList()
        val functions = runCatching { JSONObject(frame).optJSONObject("toolCall")?.optJSONArray("functionCalls") }.getOrNull() ?: return emptyList()
        val found = ArrayList<RobotWire.Call>()
        for(i in 0 until functions.length()) {
            val function = functions.optJSONObject(i) ?: continue
            val id = function.optString("id"); val name = function.optString("name")
            if(RobotWire.usable(id, name)) found.add(RobotWire.Call(id, name))
        }
        return found
    }

    /**
     * The `toolResponse` for robot call [callId]. [reply]: the model should act on it (look at the picture,
     * take the next step), which it does as soon as it is not speaking; an answer that asks for nothing
     * (a call a newer command replaced) is `SILENT` context. `scheduling` only means something for a
     * `NON_BLOCKING` tool, so a tool the model waits for carries none.
     */
    fun response(callId: String, name: String, output: JSONObject, reply: Boolean): JSONObject {
        val response = JSONObject().put("result", output)
        if(RobotProtocol.SPECS.firstOrNull { it.name == name }?.waits != true) response.put("scheduling", if(reply) "WHEN_IDLE" else "SILENT")
        return JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(JSONObject()
            .put("id", callId).put("name", name).put("response", response))))
    }

    /**
     * A turn for the model that the user did not speak: a late result or the stall reminder ([text]), with
     * the robot notes that waited for one ([notes], oldest first). One client turn, complete, so the model
     * answers it; a client turn cuts off a reply that is being generated, so the driver sends it only
     * while nobody speaks.
     */
    fun turn(text: String, notes: List<String> = emptyList()): JSONObject = JSONObject().put("clientContent", JSONObject().put("turnComplete", true)
        .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", (notes + text).joinToString("\n")))))))
}
