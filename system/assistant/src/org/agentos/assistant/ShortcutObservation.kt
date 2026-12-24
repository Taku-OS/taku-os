package org.agentos.assistant

import org.json.JSONObject

/** A mutable KV entry or a generated answer alone cannot prove an app observation. */
internal object ShortcutObservation {
    fun read(args: JSONObject, call: (String, JSONObject) -> JSONObject): JSONObject {
        val id = args.getString("shortcutId")
        val target = args.getString("appId")
        val revision = args.getInt("revision")
        val key = args.getString("output")
        require(id.length == 36 && target.length in 1..400 && revision > 0 && key.matches(Regex("[a-z][a-z0-9_]{0,31}")))
        val request = JSONObject().put("shortcutId",id)
        val definition = call("shortcuts/get",request)
        require(definition.getInt("revision") == revision && definition.getString("appId") == target &&
            definition.getString("effect") == "read")
        val runs = call("shortcuts/runs",request).getJSONArray("runs")
        val latest = (0 until runs.length()).map { runs.getJSONObject(it) }
            .filter { it.optInt("revision") == revision }.maxByOrNull { it.getLong("createdAtMs") } ?: error("NO_RUN")
        require(latest.getString("status") == "succeeded")
        val receipt = call("shortcuts/runStatus",JSONObject().put("runId",latest.getString("runId")).put("includeOutputs",true))
        require(receipt.getString("shortcutId") == id && receipt.getString("runId") == latest.getString("runId") &&
            receipt.getString("appId") == target && receipt.getInt("revision") == revision &&
            receipt.getString("effect") == "read" && receipt.getString("status") == "succeeded")
        val field = receipt.getJSONObject("outputs").getJSONObject(key)
        val captured = field.getLong("capturedAtMs")
        require(captured in receipt.getLong("startedAtMs")..receipt.getLong("finishedAtMs"))
        val value = field.get("value")
        require(value is String || value is Boolean || value is Number)
        require(value.toString().length in 1..4096)
        val kv = call("shortcuts/kv/get",JSONObject().put("scope","shortcut").put("shortcutId",id).put("key",key))
        if (kv.optBoolean("exists")) require(kv.getString("value") == value.toString())
        return JSONObject().put("result",value).put("observedAt",captured).put("receipt",receipt.getString("runId"))
            .put("appId",target).put("revision",revision)
    }
}
