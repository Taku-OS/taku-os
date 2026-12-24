package org.agentos.assistant

import java.io.IOException
import org.json.JSONObject

/**
 * Validation for the broker's connectors (`Connectors`), shared by the Connector page's gateway
 * action and the open-access `connectors/…` methods. No Android access here.
 */
internal object ConnectorsRequest {
    /**
     * What the Connector page does: the list, connecting, one app's sheet with its tool permissions,
     * the app's triggers (what it reports to Taku when it happens there) with their switches, and
     * its automatic reminders switch. `reply-target`, `reply` and `reply-resolve` are a Home Feed
     * card's reply sheet: what it shows (with the broker's confirmation handle), the user's Send of
     * exactly that, and the user's word on a send whose outcome is unknown. Only the Taku app's own UI
     * reaches them, and the broker takes the thread and the recipient from the card itself.
     */
    @JvmField val PAGE_OPERATIONS: Set<String> = setOf("list", "connect", "disconnect", "detail", "permit", "triggers", "trigger", "reminders",
        "reply-target", "reply", "reply-resolve")
    /** The reply sheet's operations, which send (or settle a send) as the user confirmed. */
    private val REPLY_OPERATIONS = setOf("reply-target", "reply", "reply-resolve")
    /**
     * What an Agent can also do: find a connected app's tools and run one, and read which Home Feed
     * cards were made from the apps' events (`feed`; the cards themselves are the Home Feed's). A
     * caller cannot say the user confirmed: a tool whose permission is `ask` runs only from a
     * conversation, where the broker shows the confirmation card itself. So the reply sheet's
     * operations, which send as the user confirmed, are the page's alone; an Agent replies with `execute`.
     */
    @JvmField val OPERATIONS: Set<String> = PAGE_OPERATIONS - REPLY_OPERATIONS + setOf("tools", "execute", "feed")
    /** The page's operations, including those an Agent cannot call. */
    @JvmField val ALL_OPERATIONS: Set<String> = PAGE_OPERATIONS + OPERATIONS
    private val CARD = Regex("rec\\.connector\\.[a-z][a-z0-9-]{1,39}\\.[0-9a-f]{20}")
    private val ACTION = Regex("[A-Za-z0-9_-]{1,64}")
    private val CONFIRMATION = Regex("[0-9a-f]{64}")
    private val ID = Regex("[a-z][a-z0-9-]{1,39}")
    private val TOOL = Regex("[A-Za-z0-9_]{2,160}")
    private val RISKS = setOf("read", "write", "high_risk")
    private val POLICIES = setOf("allow", "ask", "block")

    /** The request for the broker, or the code of what is wrong with [input]. */
    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun request(operation: String, input: JSONObject, page: Boolean = false): JSONObject {
        if (operation !in (if (page) ALL_OPERATIONS else OPERATIONS)) throw IOException("UNSUPPORTED_CONNECTOR_ACTION")
        val allowed = when (operation) {
            "list", "feed" -> emptySet()
            "connect", "disconnect", "detail", "triggers" -> setOf("id")
            "trigger" -> setOf("id", "trigger", "enabled", "config")
            "reminders" -> setOf("id", "enabled")
            "permit" -> setOf("id", "risk", "policy")
            "tools" -> setOf("id", "query", "limit")
            "reply-target" -> setOf("id", "cardId", "actionId")
            "reply" -> setOf("id", "cardId", "actionId", "confirmation", "text", "cc")
            "reply-resolve" -> setOf("id", "cardId", "revision", "sent")
            else -> setOf("id", "tool", "arguments")
        }
        for (key in input.keys()) if (key !in allowed) throw IOException("UNSUPPORTED_PARAMETER")
        val request = JSONObject().put("op", "connectors").put("action", operation)
        if (operation == "list" || operation == "feed") return request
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
        if (operation == "reminders") {
            val enabled = input.opt("enabled") as? Boolean ?: throw IOException("INVALID_ARGUMENT")
            request.put("enabled", enabled)
        }
        if (operation == "trigger") {
            val trigger = input.opt("trigger") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (!TOOL.matches(trigger)) throw IOException("INVALID_ARGUMENT")
            val enabled = input.opt("enabled") as? Boolean ?: throw IOException("INVALID_ARGUMENT")
            request.put("trigger", trigger).put("enabled", enabled)
            if (input.has("config")) {
                // The settings a trigger asks for; which ones is the service's to say. They mean nothing when switching off.
                val config = input.opt("config") as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
                if (!enabled || config.toString().length > 8_000) throw IOException("INVALID_ARGUMENT")
                request.put("config", config)
            }
        }
        if (operation in REPLY_OPERATIONS) {
            val card = input.opt("cardId") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (!CARD.matches(card)) throw IOException("INVALID_ARGUMENT")
            request.put("cardId", card)
        }
        if (operation == "reply-target" || operation == "reply") {
            val action = input.opt("actionId") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (!ACTION.matches(action)) throw IOException("INVALID_ARGUMENT")
            request.put("actionId", action)
        }
        if (operation == "reply-resolve") {
            val revision = (input.opt("revision") as? Number)?.toLong() ?: throw IOException("INVALID_ARGUMENT")
            val sent = input.opt("sent") as? Boolean ?: throw IOException("INVALID_ARGUMENT")
            if (revision < 1 || input.opt("revision") !is Int && input.opt("revision") !is Long) throw IOException("INVALID_ARGUMENT")
            request.put("revision", revision).put("sent", sent)
        }
        if (operation == "reply") {
            val confirmation = input.opt("confirmation") as? String ?: throw IOException("INVALID_ARGUMENT")
            val text = input.opt("text") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (!CONFIRMATION.matches(confirmation) || text.isBlank() || text.length > 4000) throw IOException("INVALID_ARGUMENT")
            request.put("confirmation", confirmation).put("text", text)
            if (input.has("cc")) {
                val cc = input.opt("cc") as? org.json.JSONArray ?: throw IOException("INVALID_ARGUMENT")
                if (cc.length() > 10) throw IOException("INVALID_ARGUMENT")
                for (index in 0 until cc.length()) {
                    val address = cc.opt(index) as? String ?: throw IOException("INVALID_ARGUMENT")
                    if (address.isBlank() || address.length > 254) throw IOException("INVALID_ARGUMENT")
                }
                request.put("cc", cc)
            }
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
        }
        return request
    }
}
