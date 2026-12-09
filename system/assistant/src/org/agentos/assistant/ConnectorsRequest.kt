package org.agentos.assistant

import java.io.IOException
import org.json.JSONObject

/**
 * Validation for the broker's connectors (`Connectors`), shared by the Connector page's gateway
 * action and the open-access `connectors/…` methods. No Android access here.
 */
internal object ConnectorsRequest {
    /** What the Connector page does: the list, connecting, and one app's sheet with its tool permissions. */
    @JvmField val PAGE_OPERATIONS: Set<String> = setOf("list", "connect", "disconnect", "detail", "permit")
    /** What an Agent can also do: find a connected app's tools and run one. */
    @JvmField val OPERATIONS: Set<String> = PAGE_OPERATIONS + setOf("tools", "execute")
    private val ID = Regex("[a-z][a-z0-9-]{1,39}")
    private val TOOL = Regex("[A-Za-z0-9_]{2,160}")
    private val RISKS = setOf("read", "write", "high_risk")
    private val POLICIES = setOf("allow", "ask", "block")

    /** The request for the broker, or the code of what is wrong with [input]. */
    @JvmStatic
    @Throws(IOException::class)
    fun request(operation: String, input: JSONObject, mayConfirm: Boolean): JSONObject {
        if (operation !in OPERATIONS) throw IOException("UNSUPPORTED_CONNECTOR_ACTION")
        val allowed = when (operation) {
            "list" -> emptySet()
            "connect", "disconnect", "detail" -> setOf("id")
            "permit" -> setOf("id", "risk", "policy")
            "tools" -> setOf("id", "query", "limit")
            else -> setOf("id", "tool", "arguments", "confirmed")
        }
        for (key in input.keys()) if (key !in allowed) throw IOException("UNSUPPORTED_PARAMETER")
        val request = JSONObject().put("op", "connectors").put("action", operation)
        if (operation == "list") return request
        val id = input.opt("id") as? String ?: throw IOException("INVALID_ARGUMENT")
        if (!ID.matches(id)) throw IOException("INVALID_ARGUMENT")
        request.put("id", id)
        if (operation == "permit") {
            // Which choices an app's kind of tool allows is the broker's to say; the shape is checked here.
            val risk = input.opt("risk") as? String ?: throw IOException("INVALID_ARGUMENT")
            val policy = input.opt("policy") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (risk !in RISKS || policy !in POLICIES) throw IOException("INVALID_ARGUMENT")
            request.put("risk", risk).put("policy", policy)
        }
        if (operation == "tools") {
            if (input.has("query")) {
                val query = input.opt("query") as? String ?: throw IOException("INVALID_ARGUMENT")
                if (query.length > 200) throw IOException("INVALID_ARGUMENT")
                request.put("query", query)
            }
            if (input.has("limit")) {
                val limit = input.opt("limit") as? Int ?: throw IOException("INVALID_ARGUMENT")
                if (limit !in 1..50) throw IOException("INVALID_ARGUMENT")
                request.put("limit", limit)
            }
        }
        if (operation == "execute") {
            val tool = input.opt("tool") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (!TOOL.matches(tool)) throw IOException("INVALID_ARGUMENT")
            request.put("tool", tool)
            if (input.has("arguments")) {
                val arguments = input.opt("arguments") as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
                if (arguments.toString().length > 64_000) throw IOException("INVALID_ARGUMENT")
                request.put("arguments", arguments)
            }
            if (input.has("confirmed")) {
                val confirmed = input.opt("confirmed") as? Boolean ?: throw IOException("INVALID_ARGUMENT")
                // Only the device's own Agent may vouch that the user confirmed a change.
                if (confirmed && !mayConfirm) throw IOException("CONFIRMATION_REQUIRED")
                request.put("confirmed", confirmed)
            }
        }
        return request
    }
}
