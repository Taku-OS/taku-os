package org.agentos.lab

import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import org.json.JSONArray
import org.json.JSONObject

/** Only documented ACP fields cross the agy boundary. Never forward raw provider errors. */
internal object AgyProtocol {
    const val ID = "agy"
    const val WORK = "/data/user/0/org.taku.acphost/no_backup/agy/work"
    private val model = Regex("[a-zA-Z0-9][a-zA-Z0-9_.:/+@-]{0,159}")
    fun authMethods() = JSONArray().put(JSONObject().put("id", "oauth-personal").put("name", "Google"))
    fun modelId(value: String) = model.matches(value)

    fun googleChallenge(line: String): String? {
        val value = line.substringAfter("https://accounts.google.com/", "")
        if (value.isEmpty()) return null
        val url = "https://accounts.google.com/" + value.takeWhile { !it.isWhitespace() && !it.isISOControl() }
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (url.length > 8192 || uri.host != "accounts.google.com" || uri.rawFragment != null ||
            uri.rawPath !in setOf("/o/oauth2/auth", "/o/oauth2/v2/auth")) return null
        val fields = mutableMapOf<String, String>()
        for (part in uri.rawQuery?.split('&') ?: return null) {
            val key = part.substringBefore('=')
            if (!key.matches(Regex("[a-zA-Z0-9_]+")) || fields.put(key, part.substringAfter('=', "")) != null) return null
        }
        if (listOf("client_id", "state", "code_challenge").any { fields[it].isNullOrEmpty() }) return null
        val redirect = runCatching { URI(URLDecoder.decode(fields.getValue("redirect_uri"), "UTF-8")) }.getOrNull()
        return url.takeIf { redirect?.scheme == "https" && redirect.rawAuthority == "antigravity.google" &&
            redirect.rawFragment == null }
    }

    // Only existing Antigravity quota is supported. Never forward untrusted labels
    // (which may contain account or billing identifiers) or accept a new paid route.
    private val plan = Regex("""^\s*\[?([1-9][0-9]?)[]).:\s-]+Antigravity\b[^\r\n]{0,100}\bquota\b.*$""", RegexOption.IGNORE_CASE)
    fun quotaPlan(line: String): Int? {
        if (listOf("paid", "billing", "buy", "purchase", "upgrade", "pay-as-you-go", "$").any {
            line.contains(it, ignoreCase = true)
        }) return null
        return plan.matchEntire(line)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun failure(error: JSONObject?): String {
        val message = error?.optString("message").orEmpty().lowercase()
        return when {
            "quota" in message || "resource_exhausted" in message || "rate limit" in message -> "AGY_QUOTA_EXCEEDED"
            "permission_denied" in message || "forbidden" in message || "not entitled" in message -> "AGY_MODEL_FORBIDDEN"
            "model" in message && listOf("unknown", "invalid", "not found", "unavailable").any(message::contains) ->
                "AGY_MODEL_UNAVAILABLE"
            error?.optInt("code") == -32000 || "unauthenticated" in message || "authentication required" in message ||
                "not signed in" in message || "invalid_grant" in message -> "AGY_SIGN_IN_REQUIRED"
            else -> "AGY_UNAVAILABLE"
        }
    }

    data class Catalog(val ids: List<String>, val current: String, val option: String?) {
        fun select(session: String, id: String, call: (String, JSONObject) -> JSONObject) {
            if (!modelId(id) || id !in ids) throw IOException("AGY_MODEL_UNAVAILABLE")
            if (id == current) return
            val request = JSONObject().put("sessionId", session)
            if (option == null) {
                call("session/set_model", request.put("modelId", id))
            } else {
                val result = call("session/set_config_option", request.put("configId", option).put("value", id))
                if (catalog(result).current != id) throw IOException("AGY_MODEL_UNAVAILABLE")
            }
        }
    }

    // ACP exposes either the session model state or a select config option with grouped choices.
    fun catalog(result: JSONObject): Catalog {
        val models = result.optJSONObject("models")
        val config = result.optJSONArray("configOptions")
        val choice = (0 until (config?.length() ?: 0)).mapNotNull { config?.optJSONObject(it) }
            .firstOrNull { it.optString("type") == "select" &&
                (it.optString("category") == "model" || it.optString("id") == "model") }
        val ids = linkedSetOf<String>()
        fun append(items: JSONArray?, grouped: Boolean = false) {
            if (items == null) return
            if (items.length() > 256) throw IOException("AGY_MODEL_LIST_UNAVAILABLE")
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                if (item.optBoolean("disabled") || !item.optBoolean("available", true)) continue
                if (!grouped && item.has("options")) append(item.optJSONArray("options"), true)
                else {
                    val id = item.optString("value", item.optString("modelId", item.optString("id")))
                    if (modelId(id)) ids.add(id)
                }
            }
        }
        val option = choice?.optString("id")?.takeIf(::modelId)
        if (option != null) append(choice.optJSONArray("options"))
        else append(models?.optJSONArray("availableModels") ?: result.optJSONArray("models"))
        val current = (choice?.optString("currentValue") ?: models?.optString("currentModelId")).orEmpty()
        return Catalog(ids.sortedBy { it != current }, current.takeIf { it in ids }.orEmpty(), option)
    }
}
