package org.agentos.agent.home.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Single-purpose local MCP tool hosted by the signed Home provider. Only a line-oriented
 * transport runs in the Agent process. No network listener, credentials or image data.
 */
internal object OutfitTool {
  const val SERVER = "taku_outfit"
  const val NAME = "try_on_outfit"

  fun target(args: JSONObject?): OutfitTarget? {
    if (args == null || args.length() == 0) return OutfitTarget.Top
    if (args.length() != 1) return null
    val value = args.opt("target") as? String ?: return null
    return OutfitTarget.entries.firstOrNull { it.name.lowercase() == value }
  }

  private fun definition() = JSONObject().put("name", NAME)
    .put("description", "Try on the clothes visible now (换装, 帮我换装我想试穿这个衣服, try this on). Use this tool first for a pictured garment. " +
      "Reserve prepare_meeting_look for explicit interview, Zoom or video meeting styling. If that tool returned MEETING_LOOK_UNAVAILABLE " +
      "for a garment request, call this independent tool once in the same turn. Omit target for a sweater or unspecified top. " +
      "Home checks the frozen screen and availability and opens a crop for user confirmation. Never tap Try on. " +
      "Exclude negations, sizing or price questions, and character cosplay.")
    .put("inputSchema", JSONObject().put("type", "object").put("additionalProperties", false)
      .put("properties", JSONObject().put("target", JSONObject().put("type", "string")
        .put("enum", JSONArray(OutfitTarget.entries.map { it.name.lowercase() })))))

  private fun result(text: String, error: Boolean) = JSONObject().put("isError", error)
    .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

  internal fun handle(input: JSONObject, request: (OutfitTarget) -> String): JSONObject? {
    if (!input.has("id")) return null // notifications never invoke Home
    val reply = JSONObject().put("id", input.get("id")).put("jsonrpc", "2.0")
    fun error(code: Int, message: String) = reply.put("error", JSONObject().put("code", code).put("message", message))
    val params = input.optJSONObject("params")
    val body = when (input.optString("method")) {
      "initialize" -> JSONObject().put("protocolVersion", params?.optString("protocolVersion") ?: "2025-06-18")
        .put("serverInfo", JSONObject().put("name", SERVER).put("version", "1.0"))
        .put("capabilities", JSONObject().put("tools", JSONObject()))
      "ping" -> JSONObject()
      "tools/list" -> JSONObject().put("tools", JSONArray().put(definition()))
      "tools/call" -> {
        if (params?.optString("name") != NAME) return error(-32602, "Unknown tool")
        val args = params.optJSONObject("arguments")
        if (params.has("arguments") && args == null) return error(-32602, "Expected an object")
        val selection = target(args) ?: return error(-32602, "Unknown outfit target")
        when (runCatching { request(selection) }.getOrNull()) {
          "confirming" -> result("Confirmation opened. Ask the user to review the crop and tap Try on. End the turn now.", false)
          "BUSY" -> result("A confirmation is already open. Leave it for the user.", false)
          "NO_FRESH_REFERENCE" -> result("No screen for this turn. Ask the user to invoke Taku on the image again. Do not retry.", true)
          else -> result("Outfit preview is unavailable. Do not retry or bypass the confirmation.", true)
        }
      }
      else -> return error(-32601, "Method not found")
    }
    return reply.put("result", body)
  }

}
