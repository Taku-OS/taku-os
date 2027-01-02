package org.agentos.assistant

import android.os.Bundle
import java.io.IOException
import org.json.JSONObject

/**
 * Authoritative bridge for runtime actions shared by [AgentGatewayProvider] (UI) and
 * [AgentOpenAccessProvider] (Agent / ADB CLI).
 */
internal object RuntimeUiBridge {
    @JvmField
    val ACTIONS: Set<String> = setOf(
        "runtime/list",
        "runtime/read",
        "runtime/select",
        "runtime/install",
        "runtime/install/cancel", "runtime/cancelDownload",
        "runtime/uninstall",
        "runtime/update/check",
        "runtime/update",
        "runtime/update/auto",
        "runtime/configure",
        "runtime/test",
        "runtime/remove",
        "runtime/account/read",
        "runtime/account/save",
        "runtime/account/clear",
        "runtime/account/login",
        "runtime/account/cancel",
        "runtime/account/auth",
    )

    /**
     * The Broker request for [method] with its validated [input], the same for the Agent / ADB
     * path and the UI gateway (Taku Agent, Taku AI). Credentials passed as file descriptors are
     * added by [execute].
     */
    @JvmStatic
    @Throws(IOException::class)
    fun brokerRequest(method: String, input: JSONObject): JSONObject {
        val action = when (method) {
            "runtime/list" -> {
                PanelProtocol.exact(input, emptySet())
                "list"
            }
            "runtime/read" -> {
                PanelProtocol.exact(input, setOf("id"))
                "read"
            }
            "runtime/install", "runtime/install/cancel", "runtime/cancelDownload", "runtime/uninstall" -> {
                PanelProtocol.exact(input, setOf("id"))
                if (method == "runtime/cancelDownload" && input.opt("id") != "agy") PanelProtocol.invalid()
                if (method == "runtime/install/cancel") "cancelInstall" else method.substringAfter('/')
            }
            "runtime/update/check" -> {
                PanelProtocol.exact(input, emptySet())
                "checkUpdates"
            }
            "runtime/update" -> {
                PanelProtocol.exact(input, setOf("id", "quote"))
                if (input.has("quote")) {
                    val quote = input.opt("quote")
                    if (quote !is String || !quote.matches(Regex("[a-f0-9]{64}"))) PanelProtocol.invalid()
                }
                when (input.opt("id")) {
                    "codex", "claude", "dsh", "opencode", "agy" -> "update"
                    else -> PanelProtocol.invalid()
                }
            }
            "runtime/update/auto" -> {
                PanelProtocol.exact(input, setOf("enabled"))
                if (input.opt("enabled") !is Boolean) PanelProtocol.invalid()
                "autoUpdate"
            }
            "runtime/select" -> {
                PanelProtocol.exact(input, setOf("id"))
                "select"
            }
            "runtime/test" -> {
                PanelProtocol.exact(input, setOf("id"))
                "test"
            }
            "runtime/remove" -> {
                PanelProtocol.exact(input, setOf("id"))
                "remove"
            }
            "runtime/configure" -> {
                PanelProtocol.exact(input, setOf("id", "name", "transport", "command", "args", "endpoint", "useMagpie", "tlsPin", "token"))
                "configure"
            }
            "runtime/account/read" -> {
                PanelProtocol.exact(input, setOf("id"))
                "accountRead"
            }
            "runtime/account/save" -> {
                PanelProtocol.exact(input, setOf("id", "connectionMode", "authKind", "magpieModel", "goModel", "directModel", "authMode", "baseUrl", "apiKey"))
                "accountSave"
            }
            "runtime/account/clear" -> {
                PanelProtocol.exact(input, setOf("id"))
                "accountClear"
            }
            "runtime/account/login" -> {
                PanelProtocol.exact(input, setOf("id", "methodId"))
                "accountLogin"
            }
            "runtime/account/cancel" -> {
                PanelProtocol.exact(input, setOf("id"))
                "accountCancel"
            }
            "runtime/account/auth" -> {
                // Accept Google codes only through the read-only credential descriptor.
                if (input.optString("id") == "agy") PanelProtocol.exact(input, setOf("id", "methodId"))
                else PanelProtocol.exact(input, setOf("id", "methodId", "code"))
                "accountAuth"
            }
            else -> throw IOException("UNKNOWN_METHOD")
        }
        return JSONObject(input.toString()).put("op", "runtime").put("action", action)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun execute(method: String, input: JSONObject, extras: Bundle?): JSONObject {
        val payload = brokerRequest(method, input)
        val action = payload.getString("action")
        if (action == "configure") {
            val fromFd = AssistantAccounts.credentialText(extras)
            if (fromFd != null) {
                if (payload.has("token")) throw IOException("KEY_SOURCE_AMBIGUOUS")
                payload.put("token", fromFd)
            }
        }
        if (action == "accountSave") {
            val fromFd = AssistantAccounts.credentialText(extras)
            if (fromFd != null) {
                if (payload.has("apiKey")) throw IOException("KEY_SOURCE_AMBIGUOUS")
                payload.put("apiKey", fromFd)
            }
        }
        if (action == "accountAuth") {
            val fromFd = AssistantAccounts.credentialText(extras)
            if (fromFd != null) {
                if (payload.has("code")) throw IOException("KEY_SOURCE_AMBIGUOUS")
                payload.put("code", fromFd)
            }
        }
        return try {
            NativeClient.exchange(payload)
        } catch (failure: NativeClient.Failure) {
            throw IOException(failure.code)
        } finally {
            payload.remove("token")
            payload.remove("apiKey")
            payload.remove("code")
        }
    }

    /** Third-party callers never receive pending device codes or login URLs. */
    @JvmStatic
    fun redactChallenges(result: JSONObject): JSONObject {
        fun scrubAccount(acc: JSONObject?) {
            val sub = acc?.optJSONObject("subscription") ?: return
            sub.put("code", "")
            sub.put("url", "")
        }
        scrubAccount(result)
        scrubAccount(result.optJSONObject("account"))
        result.optJSONArray("accounts")?.let { arr ->
            for (i in 0 until arr.length()) scrubAccount(arr.optJSONObject(i))
        }
        result.optJSONArray("runtimes")?.let { arr ->
            for (i in 0 until arr.length()) scrubAccount(arr.optJSONObject(i)?.optJSONObject("account"))
        }
        return result
    }
}
