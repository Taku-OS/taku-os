package org.agentos.lab

import org.json.JSONArray
import org.json.JSONObject

/** Capability flags advertised by an agent runtime (Codex or ACP). */
internal data class RuntimeCapabilities(
    val streamingText: Boolean = true,
    val streamingReasoning: Boolean = true,
    val steerInFlight: Boolean = false,
    val interruptTurn: Boolean = true,
    val subagents: Boolean = false,
    val compaction: Boolean = false,
    val modelSelection: Boolean = true,
    val mcpTools: Boolean = true,
    val magpieCompatible: Boolean = true,
    val imageAttachments: Boolean = false,
    val supportsSubscription: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("streamingText", streamingText)
        .put("streamingReasoning", streamingReasoning)
        .put("steerInFlight", steerInFlight)
        .put("interruptTurn", interruptTurn)
        .put("subagents", subagents)
        .put("compaction", compaction)
        .put("modelSelection", modelSelection)
        .put("mcpTools", mcpTools)
        .put("magpieCompatible", magpieCompatible)
        .put("imageAttachments", imageAttachments)
        .put("supportsSubscription", supportsSubscription)

    companion object {
        @JvmField
        val CODEX = RuntimeCapabilities(
            streamingText = true,
            streamingReasoning = true,
            steerInFlight = true,
            interruptTurn = true,
            subagents = true,
            compaction = true,
            modelSelection = true,
            mcpTools = true,
            magpieCompatible = true,
            imageAttachments = true,
            supportsSubscription = true,
        )
    }
}

/** Configuration record for one agent runtime profile (never contains raw credentials). */
internal data class RuntimeProfile(
    val id: String,
    val name: String,
    val transport: String, // "codex_app_server" | "acp_stdio" | "acp_tcp"
    val command: String = "",
    val args: List<String> = emptyList(),
    val endpoint: String = "",
    val useMagpie: Boolean = false,
    val builtIn: Boolean = false,
    val tlsPin: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("transport", transport)
        .put("command", command)
        .put("args", JSONArray(args))
        .put("endpoint", endpoint)
        .put("useMagpie", useMagpie)
        .put("builtIn", builtIn)
        .put("tlsPin", tlsPin)

    companion object {
        const val TRANSPORT_CODEX = "codex_app_server"
        const val TRANSPORT_ACP_STDIO = "acp_stdio"
        const val TRANSPORT_ACP_TCP = "acp_tcp"

        fun arguments(json: JSONObject, fallback: List<String> = emptyList()): List<String> {
            if (!json.has("args")) return fallback
            val items = json.optJSONArray("args") ?: throw java.io.IOException("INVALID_RUNTIME_CONFIG")
            if (items.length() > 16) throw java.io.IOException("INVALID_RUNTIME_CONFIG")
            return List(items.length()) { index ->
                val arg = items.opt(index) as? String ?: throw java.io.IOException("INVALID_RUNTIME_CONFIG")
                if (arg.length > 256 || arg.any(Char::isISOControl)) throw java.io.IOException("INVALID_RUNTIME_CONFIG")
                arg
            }
        }

        fun fromJson(json: JSONObject, builtIn: Boolean = false): RuntimeProfile {
            val args = arguments(json)
            return RuntimeProfile(
                id = json.getString("id"),
                name = json.optString("name", json.getString("id")),
                transport = json.getString("transport"),
                command = json.optString("command"),
                args = args,
                endpoint = json.optString("endpoint"),
                useMagpie = json.optBoolean("useMagpie", false),
                builtIn = json.optBoolean("builtIn", builtIn),
                tlsPin = json.optString("tlsPin"),
            )
        }
    }
}

internal fun interface RuntimeEvents {
    @Throws(Exception::class)
    fun accept(event: JSONObject)
}

internal data class RuntimeTestResult(
    val ok: Boolean,
    val version: String,
    val capabilities: RuntimeCapabilities,
    val latencyMs: Long,
    val message: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ok", ok)
        .put("version", version)
        .put("capabilities", capabilities.toJson())
        .put("latencyMs", latencyMs)
        .put("message", message)
}

internal enum class TurnOutcome(val event: String, val task: String, val message: String) {
    DONE("completed", "completed", "This turn has ended. See the reply for the actual results."),
    STOPPED("interrupted", "cancelled", "Stopped. Completed actions will not be automatically undone."),
    FAILED("failed", "failed", "This turn failed. Please retry.");

    companion object {
        fun fromStopReason(reason: String) = when (reason) {
            "end_turn", "stop_sequence" -> DONE
            "cancelled", "canceled", "interrupted" -> STOPPED
            else -> FAILED
        }
    }
}

internal data class RuntimeReply(val text: String, val outcome: TurnOutcome)

/**
 * Broker-owned agent runtime SPI. TaskBroker remains the single scheduler and turn owner;
 * runtimes only execute protocol I/O and emit normalized session events.
 */
internal interface AgentRuntime : AutoCloseable {
    val runtimeId: String
    val runtimeVersion: String
    val capabilities: RuntimeCapabilities
    val isReady: Boolean

    @Throws(Exception::class)
    fun initialize()

    @Throws(Exception::class)
    fun createSession(threadId: String, cwd: String, mcpServer: JSONObject?): String

    @Throws(Exception::class)
    fun loadSession(threadId: String, remoteSessionId: String, cwd: String, mcpServer: JSONObject?)

    @Throws(Exception::class)
    fun runPrompt(
        threadId: String,
        remoteSessionId: String,
        turnId: String,
        prompt: AcpPrompt,
        permissionMode: String,
    ): RuntimeReply

    @Throws(Exception::class)
    fun steer(threadId: String, remoteSessionId: String, turnId: String, blocks: JSONArray): JSONObject

    @Throws(Exception::class)
    fun cancel(threadId: String, remoteSessionId: String, turnId: String)

    @Throws(Exception::class)
    fun setModel(remoteSessionId: String, modelId: String)

    @Throws(Exception::class)
    fun listModels(): JSONArray

    @Throws(Exception::class)
    fun authenticate(methodId: String): JSONObject

    fun authMethods(): JSONArray
}
