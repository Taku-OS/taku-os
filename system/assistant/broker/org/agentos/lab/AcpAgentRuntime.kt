package org.agentos.lab

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native Kotlin/ART Agent Client Protocol (ACP) JSON-RPC 2.0 runtime client.
 *
 * Supports both on-device `acp_stdio` binaries (`dsh`, `claude`, custom ACP binaries) and
 * authenticated loopback/TLS-pinned `acp_tcp` bridges (e.g., Lody `acp-extension-*` hosts),
 * normalizing ACP `session/update` notifications into Taku's `taku.session-events/1` events.
 */
internal class AcpAgentRuntime(
    private val profile: RuntimeProfile,
    private val token: String,
    private val events: RuntimeEvents,
    private val runtimeHome: File = File("/data/local/agentos/runtimes", profile.id.replace(':', '_')),
    private val accountEnv: Map<String, String> = emptyMap(),
    private val diagnostic: Boolean = false,
    private val serviceControls: (() -> Unit)? = null,
    private val permissionHandler: ((threadId: String, turnId: String, params: JSONObject, mode: String) -> CompletableFuture<Boolean>)? = null,
) : AgentRuntime {

    override val runtimeId: String = profile.id
    @Volatile override var runtimeVersion: String = "acp"
        private set
    @Volatile override var capabilities: RuntimeCapabilities = RuntimeCapabilities()
        private set
    internal var managedSlot: String? = null
        private set
    @Volatile private var ready = false
    @Volatile private var closed = false

    override val isReady: Boolean
        get() = ready && !closed && isTransportAlive()

    val usesHost = RuntimeHostClient.manages(profile)
    private var process: Process? = null
    private var socket: Socket? = null
    private lateinit var writer: BufferedWriter
    private lateinit var reader: BufferedReader
    private var readerThread: Thread? = null

    // Remote session IDs are persisted, live bindings belong to this connection only.
    class Attachment(val session: String, val binding: String)
    val attached = ConcurrentHashMap<String, Attachment>()
    @Volatile var canLoad = false
        private set

    private val writeLock = Any()
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
    private val cachedModels = ArrayList<JSONObject>()
    private val cachedAuthMethods = ArrayList<JSONObject>()

    private data class ActiveTurnContext(
        val threadId: String,
        val remoteSessionId: String,
        val turnId: String,
        val permissionMode: String,
        val promptReply: CompletableFuture<JSONObject> = CompletableFuture(),
        @Volatile var stopping: Boolean = false,
        val messageItemId: String = "msg-${UUID.randomUUID()}",
        val reasoningItemId: String = "rsn-${UUID.randomUUID()}",
        var messageStarted: Boolean = false,
        var reasoningStarted: Boolean = false,
        val textBuffer: StringBuilder = StringBuilder(),
        /** Identity of this turn in [toolCallOwners]; a turn id alone may repeat within a thread. */
        val owner: Any = Any(),
    )

    private val activeTurns = ConcurrentHashMap<String, ActiveTurnContext>()

    /**
     * Owner of every tool call this connection has seen, per ACP session.
     * ACP updates and permission requests name their session but not their prompt. One prompt per
     * session and the settle barrier (the next prompt waits for the reply, or the transport is
     * closed) keep text in order. Tool calls carry an id that ACP requires to be unique within the
     * session, so the turn that first names an id owns it for good, and an id first named while no
     * turn is active belongs to none. Entries are never evicted while this transport can still
     * deliver events: an earlier turn's id can never look new again and be adopted by a later turn.
     * [initialize] clears them only with a new transport, since a closed one delivers nothing more.
     */
    private val toolCallOwners = ConcurrentHashMap<String, ConcurrentHashMap<String, Any>>()

    /** Records the owner of [toolCallId] if it is new; true only when that owner is [ctx]. */
    private fun claim(session: String, ctx: ActiveTurnContext?, toolCallId: String): Boolean {
        val owner = ctx?.owner ?: NO_TURN
        val first = toolCallOwners.computeIfAbsent(session) { ConcurrentHashMap() }.putIfAbsent(toolCallId, owner) ?: owner
        return ctx != null && first === owner
    }

    @Synchronized
    @Throws(Exception::class)
    override fun initialize() {
        if (ready && isTransportAlive()) return
        attached.clear()
        toolCallOwners.clear()
        closed = false
        managedSlot = if (RuntimeManager.updatable(profile)) RuntimeManager.runtimeSlot(runtimeId) else null
        val slot = managedSlot.takeUnless { diagnostic }
        try {
            connectTransport()
        } catch (failure: IOException) {
            if (!usesHost || failure.message in setOf("RUNTIME_INTEGRITY_FAILED", "RUNTIME_UPDATE_COMPATIBILITY", "RUNTIME_UPDATE_HEALTH"))
                RuntimeManager.bootFailed(runtimeId, slot)
            throw failure
        }

        val clientCapabilities = JSONObject()
            .put("fs", JSONObject().put("readTextFile", false).put("writeTextFile", false))
            .put("terminal", false)
        val params = JSONObject()
            .put("protocolVersion", 1)
            .put("clientCapabilities", clientCapabilities)
            .put("clientInfo", JSONObject().put("name", "taku-broker").put("version", "1.0"))
        if (token.isNotEmpty()) {
            params.put("_meta", JSONObject().put("takuToken", token))
        }
        val result = try {
            rpcCall("initialize", params, if (usesHost) 60_000L else HANDSHAKE_TIMEOUT_MS).also {
                if (slot != null && it.optInt("protocolVersion") != 1) throw IOException("RUNTIME_UPDATE_HEALTH")
            }
        } catch (failure: IOException) {
            if (failure.cause is java.util.concurrent.TimeoutException || failure.message == "RUNTIME_UPDATE_HEALTH" ||
                !isTransportAlive()) RuntimeManager.bootFailed(runtimeId, slot)
            throw failure
        }
        if (slot != null) process?.let { RuntimeManager.watchExit(runtimeId, slot, it) { closed } }
        val agentInfo = result.optJSONObject("agentInfo")
        runtimeVersion = agentInfo?.optString("version").orEmpty().ifEmpty {
            agentInfo?.optString("name").orEmpty().ifEmpty { "acp-v1" }
        }
        canLoad = result.optJSONObject("agentCapabilities")?.optBoolean("loadSession", false) == true
        capabilities = parseCapabilities(result)
        parseModelsFrom(result.optJSONArray("models"))
        parseAuthMethodsFrom(result.optJSONArray("authMethods"))
        ready = true
    }

    @Throws(Exception::class)
    override fun createSession(threadId: String, cwd: String, mcpServer: JSONObject?): String {
        ensureReady()
        val mcpServers = JSONArray()
        if (mcpServer != null) mcpServers.put(mcpServer)
        val params = JSONObject()
            .put("cwd", cwd)
            .put("mcpServers", mcpServers)
        val result = rpcCall("session/new", params, SESSION_TIMEOUT_MS)
        val sessionId = result.optString("sessionId")
        if (sessionId.isEmpty()) throw IOException("RUNTIME_UNAVAILABLE")
        parseModelsFrom(result.optJSONObject("models")?.optJSONArray("availableModels") ?: result.optJSONArray("models"))
        return sessionId
    }

    @Throws(Exception::class)
    override fun loadSession(threadId: String, remoteSessionId: String, cwd: String, mcpServer: JSONObject?) {
        ensureReady()
        val mcpServers = JSONArray()
        if (mcpServer != null) mcpServers.put(mcpServer)
        val params = JSONObject()
            .put("sessionId", remoteSessionId)
            .put("cwd", cwd)
            .put("mcpServers", mcpServers)
        rpcCall("session/load", params, SESSION_TIMEOUT_MS)
    }

    @Throws(Exception::class)
    override fun runPrompt(
        threadId: String,
        remoteSessionId: String,
        turnId: String,
        prompt: AcpPrompt,
        permissionMode: String,
    ): RuntimeReply {
        if (!isReady) throw IOException("RUNTIME_UNAVAILABLE")
        val ctx = ActiveTurnContext(threadId, remoteSessionId, turnId, permissionMode)
        if (activeTurns.putIfAbsent(remoteSessionId, ctx) != null) throw IOException("THREAD_BUSY")
        try {
            val params = JSONObject().put("sessionId", remoteSessionId).put("prompt", prompt.blocks)
            val result = rpcCall("session/prompt", params, PROMPT_TIMEOUT_MS, ctx.promptReply) {
                emitTurnStarted(threadId, turnId)
                val item = JSONObject().put("id", UUID.randomUUID().toString()).put("type", "userMessage")
                    .put("content", prompt.input)
                emitEvent("item/completed", JSONObject().put("threadId", threadId).put("turnId", turnId).put("item", item))
            }

            val outcome = TurnOutcome.fromStopReason(result.optString("stopReason"))
            val finalText = ctx.textBuffer.toString().ifEmpty { result.optString("text") }
            if (finalText.isNotEmpty() || ctx.messageStarted) {
                if (!ctx.messageStarted) {
                    ctx.messageStarted = true
                    emitEvent(
                        "item/started",
                        JSONObject()
                            .put("threadId", threadId)
                            .put("turnId", turnId)
                            .put(
                                "item",
                                JSONObject()
                                    .put("id", ctx.messageItemId)
                                    .put("type", "agentMessage")
                                    .put("phase", "final_answer")
                                    .put("text", ""),
                            ),
                    )
                }
                emitEvent(
                    "item/completed",
                    JSONObject()
                        .put("threadId", threadId)
                        .put("turnId", turnId)
                        .put(
                            "item",
                            JSONObject()
                                .put("id", ctx.messageItemId)
                                .put("type", "agentMessage")
                                .put("phase", "final_answer")
                                .put("text", finalText),
                        ),
                )
            }
            emitEvent(
                "turn/completed",
                JSONObject()
                    .put("threadId", threadId)
                    .put("turn", JSONObject().put("id", turnId).put("status", outcome.event)),
            )
            return RuntimeReply(finalText, outcome)
        } catch (failure: Exception) {
            emitEvent(
                "turn/completed",
                JSONObject()
                    .put("threadId", threadId)
                    .put("turn", JSONObject().put("id", turnId).put("status", "failed")),
            )
            // Do not reuse a transport which could still send updates for a timed-out turn.
            if (failure.cause is java.util.concurrent.TimeoutException) close()
            throw failure
        } finally {
            activeTurns.remove(remoteSessionId, ctx)
        }
    }

    @Throws(Exception::class)
    override fun steer(threadId: String, remoteSessionId: String, turnId: String, blocks: JSONArray): JSONObject {
        if (!capabilities.steerInFlight) throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
        val params = JSONObject().put("sessionId", remoteSessionId).put("prompt", blocks)
        return rpcCall("session/steer", params, SESSION_TIMEOUT_MS, guard = { current(threadId, remoteSessionId, turnId) })
    }

    private fun current(threadId: String, session: String, turnId: String): ActiveTurnContext {
        val ctx = activeTurns[session]
        if (ctx == null || ctx.threadId != threadId || ctx.turnId != turnId || ctx.stopping || ctx.promptReply.isDone)
            throw IOException("TURN_CHANGED")
        return ctx
    }

    @Throws(Exception::class)
    override fun cancel(threadId: String, remoteSessionId: String, turnId: String) {
        synchronized(writeLock) {
            val ctx = current(threadId, remoteSessionId, turnId)
            ctx.stopping = true
            // A transport which ignores cancellation cannot hold the task queue for 15 minutes.
            ctx.promptReply.orTimeout(5, TimeUnit.SECONDS)
            sendNotification("session/cancel", JSONObject().put("sessionId", remoteSessionId))
        }
    }

    @Throws(Exception::class)
    override fun setModel(remoteSessionId: String, modelId: String) {
        if (!capabilities.modelSelection) throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
        ensureReady()
        rpcCall("session/set_model", JSONObject().put("sessionId", remoteSessionId).put("modelId", modelId), SESSION_TIMEOUT_MS)
    }

    override fun listModels(): JSONArray = synchronized(cachedModels) {
        val arr = JSONArray()
        cachedModels.forEach { arr.put(JSONObject(it.toString())) }
        arr
    }

    @Throws(Exception::class)
    override fun authenticate(methodId: String): JSONObject {
        ensureReady()
        return rpcCall("authenticate", JSONObject().put("methodId", methodId), SESSION_TIMEOUT_MS)
    }

    override fun authMethods(): JSONArray = synchronized(cachedAuthMethods) {
        val arr = JSONArray()
        cachedAuthMethods.forEach { arr.put(JSONObject(it.toString())) }
        arr
    }

    @Synchronized
    override fun close() {
        closed = true
        ready = false
        for (future in pending.values) {
            future.completeExceptionally(IOException("RUNTIME_CLOSED"))
        }
        pending.clear()
        runCatching { writer.close() }
        runCatching { socket?.close() }
        socket = null
        val proc = process
        process = null
        if (proc != null) {
            proc.destroy()
            runCatching {
                if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly()
            }
        }
        if (::reader.isInitialized) runCatching { reader.close() }
    }

    private fun ensureReady() {
        if (!isReady) initialize()
    }

    private fun isTransportAlive(): Boolean = when (profile.transport) {
        RuntimeProfile.TRANSPORT_ACP_STDIO -> process?.isAlive == true
        RuntimeProfile.TRANSPORT_ACP_TCP -> socket?.let { !it.isClosed && it.isConnected } == true
        else -> false
    }

    private fun connectTransport() {
        when (profile.transport) {
            RuntimeProfile.TRANSPORT_ACP_STDIO -> {
                val cmd = ArrayList<String>()
                cmd.add(profile.command)
                cmd.addAll(profile.args)
                runtimeHome.mkdirs()
                val pb = ProcessBuilder(cmd)
                pb.redirectErrorStream(false)
                val env = pb.environment()
                if (usesHost) env.clear()
                env["HOME"] = runtimeHome.absolutePath
                env["XDG_CONFIG_HOME"] = File(runtimeHome, "config").apply { mkdirs() }.absolutePath
                env["XDG_DATA_HOME"] = File(runtimeHome, "data").apply { mkdirs() }.absolutePath
                env["XDG_CACHE_HOME"] = File(runtimeHome, "cache").apply { mkdirs() }.absolutePath
                env["SSL_CERT_FILE"] = "/system_ext/etc/codex/cacert.pem"
                env["NO_PROXY"] = "127.0.0.1,localhost,::1"
                if (profile.useMagpie) {
                    val gwKeyFile = File(ModelConnection.ROOT, "gateway.key")
                    if (gwKeyFile.isFile) {
                        val gwKey = gwKeyFile.readText(StandardCharsets.UTF_8).trim()
                        if (gwKey.isNotEmpty()) {
                            env["OPENAI_BASE_URL"] = "http://127.0.0.1:3425/v1"
                            env["OPENAI_API_KEY"] = gwKey
                            env["ANTHROPIC_BASE_URL"] = "http://127.0.0.1:3425"
                            env["ANTHROPIC_API_KEY"] = gwKey
                            env["DEEPSEEK_BASE_URL"] = "http://127.0.0.1:3425/v1"
                            env["DEEPSEEK_API_KEY"] = gwKey
                        }
                    }
                }
                for ((k, v) in accountEnv) {
                    if (v.isNotEmpty()) env[k] = v
                }
                val started = if (usesHost) {
                    if (profile.args.isNotEmpty()) throw IOException("INVALID_RUNTIME_CONFIG")
                    RuntimeHostClient.start(profile.id, "start", env)
                } else {
                    if (managedSlot != null) RuntimeManager.bindUpdate(profile.id, pb, diagnostic)
                    pb.start()
                }
                process = started
                writer = BufferedWriter(OutputStreamWriter(started.outputStream, StandardCharsets.UTF_8))
                reader = BufferedReader(InputStreamReader(started.inputStream, StandardCharsets.UTF_8))
            }
            RuntimeProfile.TRANSPORT_ACP_TCP -> {
                val s = openTcpSocket(profile.endpoint, profile.tlsPin)
                socket = s
                writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))
                reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            }
            else -> throw IOException("INVALID_RUNTIME_CONFIG")
        }
        readerThread = Thread({ readLoop() }, "taku-acp-reader-$runtimeId").apply {
            isDaemon = true
            start()
        }
    }

    private fun openTcpSocket(endpoint: String, tlsPin: String): Socket {
        if (endpoint.startsWith("tls://")) {
            val hostPort = endpoint.removePrefix("tls://")
            val sep = hostPort.lastIndexOf(':')
            val host = hostPort.substring(0, sep)
            val port = hostPort.substring(sep + 1).toInt()
            val expectedPin = tlsPin.removePrefix("sha256/")
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    if (chain.isEmpty()) throw java.security.cert.CertificateException("Empty server certificate chain")
                    val digest = MessageDigest.getInstance("SHA-256").digest(chain[0].publicKey.encoded)
                    val actualPin = Base64.getEncoder().encodeToString(digest)
                    if (!MessageDigest.isEqual(actualPin.toByteArray(), expectedPin.toByteArray())) {
                        throw java.security.cert.CertificateException("SPKI_PIN_MISMATCH")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(tm), null)
            val ssl = ctx.socketFactory.createSocket() as SSLSocket
            ssl.connect(InetSocketAddress(host, port), 8_000)
            ssl.startHandshake()
            return ssl
        }
        val sep = endpoint.lastIndexOf(':')
        val host = endpoint.substring(0, sep)
        val port = endpoint.substring(sep + 1).toInt()
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), 8_000)
        return plain
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                if (line.length > MAX_LINE_CHARS) continue
                val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
                handleIncoming(msg)
            }
        } catch (_: Exception) {
            // Transport closed; fail any pending RPC futures below.
        } finally {
            ready = false
            for (future in pending.values) {
                future.completeExceptionally(IOException("RUNTIME_UNAVAILABLE"))
            }
            pending.clear()
        }
    }

    private fun handleIncoming(msg: JSONObject) {
        val hasMethod = msg.has("method")
        val hasId = msg.has("id") && !msg.isNull("id")
        when {
            !hasMethod && hasId -> {
                val id = msg.optInt("id", -1)
                val future = pending.remove(id) ?: return
                if (msg.has("error") && !msg.isNull("error")) {
                    val err = msg.optJSONObject("error")
                    future.completeExceptionally(IOException(err?.optString("message", "RUNTIME_UNAVAILABLE") ?: "RUNTIME_UNAVAILABLE"))
                } else {
                    future.complete(msg.optJSONObject("result") ?: JSONObject())
                }
            }
            hasMethod && !hasId -> {
                val method = msg.getString("method")
                val params = msg.optJSONObject("params") ?: JSONObject()
                if (method == "session/update") {
                    handleSessionUpdate(params)
                }
            }
            hasMethod && hasId -> {
                val id = msg.get("id")
                val method = msg.getString("method")
                val params = msg.optJSONObject("params") ?: JSONObject()
                handleServerRequest(id, method, params)
            }
        }
    }

    private fun handleSessionUpdate(params: JSONObject) {
        val sessionId = params.optString("sessionId")
        val update = params.optJSONObject("update") ?: return
        val kind = update.optString("sessionUpdate")
        if (kind == "tool_call" || kind == "tool_call_update") {
            handleToolUpdate(sessionId, activeTurns[sessionId], update)
            return
        }
        val ctx = activeTurns[sessionId] ?: return
        when (kind) {
            "agent_message_chunk" -> {
                val delta = extractChunkText(update)
                if (delta.isEmpty()) return
                if (!ctx.messageStarted) {
                    ctx.messageStarted = true
                    emitEvent(
                        "item/started",
                        JSONObject()
                            .put("threadId", ctx.threadId)
                            .put("turnId", ctx.turnId)
                            .put(
                                "item",
                                JSONObject()
                                    .put("id", ctx.messageItemId)
                                    .put("type", "agentMessage")
                                    .put("phase", "final_answer")
                                    .put("text", ""),
                            ),
                    )
                }
                ctx.textBuffer.append(delta)
                emitEvent(
                    "item/agentMessage/delta",
                    JSONObject()
                        .put("threadId", ctx.threadId)
                        .put("turnId", ctx.turnId)
                        .put("itemId", ctx.messageItemId)
                        .put("delta", delta),
                )
            }
            "agent_thought_chunk" -> {
                val delta = extractChunkText(update)
                if (delta.isEmpty()) return
                if (!ctx.reasoningStarted) {
                    ctx.reasoningStarted = true
                    emitEvent(
                        "item/started",
                        JSONObject()
                            .put("threadId", ctx.threadId)
                            .put("turnId", ctx.turnId)
                            .put(
                                "item",
                                JSONObject()
                                    .put("id", ctx.reasoningItemId)
                                    .put("type", "reasoning")
                                    .put("summary", JSONArray()),
                            ),
                    )
                }
                emitEvent(
                    "item/reasoning/summaryTextDelta",
                    JSONObject()
                        .put("threadId", ctx.threadId)
                        .put("turnId", ctx.turnId)
                        .put("itemId", ctx.reasoningItemId)
                        .put("delta", delta),
                )
            }
        }
    }

    private fun handleToolUpdate(sessionId: String, ctx: ActiveTurnContext?, update: JSONObject) {
        val toolCallId = update.optString("toolCallId").ifEmpty { "tool-${UUID.randomUUID()}" }
        // An update for an earlier turn's tool call (a cancelled task's tool finishing late), or one
        // arriving after this turn's reply, is not this turn's.
        if (!claim(sessionId, ctx, toolCallId) || ctx == null || ctx.promptReply.isDone) return
        val title = update.optString("title", update.optString("kind", "tool"))
        val status = update.optString("status", "in_progress")
        val item = JSONObject()
            .put("id", toolCallId)
            .put("type", "dynamicToolCall")
            .put("tool", title)
            .put("status", if (status == "completed") "completed" else if (status == "failed") "failed" else "inProgress")
        val eventMethod = if (status == "completed" || status == "failed") "item/completed" else "item/started"
        emitEvent(
            eventMethod,
            JSONObject()
                .put("threadId", ctx.threadId)
                .put("turnId", ctx.turnId)
                .put("item", item),
        )
    }

    private fun handleServerRequest(id: Any, method: String, params: JSONObject) {
        if (method == "session/request_permission") {
            val sessionId = params.optString("sessionId")
            val toolCallId = params.optJSONObject("toolCall")?.optString("toolCallId").orEmpty()
            // A request for an earlier turn's tool call is refused, never shown or approved under the current turn.
            val turn = activeTurns[sessionId]
            val ctx = if (toolCallId.isEmpty() || claim(sessionId, turn, toolCallId)) turn else null
            val options = params.optJSONArray("options") ?: JSONArray()
            val once = (0 until options.length()).mapNotNull { options.optJSONObject(it) }
                .firstOrNull { it.optString("kind") == "allow_once" }?.optString("optionId").orEmpty()
            // Keep the protocol reader free for cancellation and completion while the card is visible.
            val answer = when {
                ctx == null || ctx.stopping || ctx.promptReply.isDone || once.isEmpty() -> null
                ctx.permissionMode == "full" -> CompletableFuture.completedFuture(true)
                ctx.permissionMode == "ask" -> runCatching {
                    permissionHandler?.invoke(ctx.threadId, ctx.turnId, params, ctx.permissionMode)
                }.getOrNull()
                else -> null
            }
            (answer ?: CompletableFuture.completedFuture(false)).whenCompleteAsync { allowed, _ ->
                val outcome = if (allowed == true && ctx != null && activeTurns[sessionId] === ctx && !ctx.stopping && !ctx.promptReply.isDone)
                    JSONObject().put("outcome", "selected").put("optionId", once)
                else JSONObject().put("outcome", "cancelled")
                sendRaw(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject().put("outcome", outcome)))
            }
            return
        }
        sendRaw(
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("error", JSONObject().put("code", -32601).put("message", "Unsupported client request: $method")),
        )
    }

    private fun extractChunkText(update: JSONObject): String {
        val content = update.optJSONObject("content")
        if (content != null) {
            if (content.optString("type", "text") == "text") return content.optString("text")
        }
        return update.optString("text")
    }

    private fun parseCapabilities(initResult: JSONObject): RuntimeCapabilities {
        val agentCaps = initResult.optJSONObject("agentCapabilities") ?: JSONObject()
        val promptCaps = agentCaps.optJSONObject("promptCapabilities") ?: JSONObject()
        val mcpCaps = agentCaps.optJSONObject("mcpCapabilities") ?: JSONObject()
        val ext = initResult.optJSONObject("_meta") ?: agentCaps.optJSONObject("extensions") ?: JSONObject()
        return RuntimeCapabilities(
            streamingText = true,
            streamingReasoning = true,
            steerInFlight = ext.optBoolean("steer", false),
            interruptTurn = true,
            subagents = ext.optBoolean("subagents", false),
            compaction = ext.optBoolean("compact", false),
            modelSelection = ext.optBoolean("modelSelection", true),
            mcpTools = mcpCaps.optBoolean("http", true),
            magpieCompatible = profile.useMagpie || profile.transport == RuntimeProfile.TRANSPORT_ACP_STDIO,
            imageAttachments = promptCaps.optBoolean("image", false),
            supportsSubscription = RuntimeRegistry.supportsSubscription(profile.id) || (initResult.optJSONArray("authMethods")?.length() ?: 0) > 0,
        )
    }

    private fun parseAuthMethodsFrom(arr: JSONArray?) {
        if (arr == null) return
        synchronized(cachedAuthMethods) {
            cachedAuthMethods.clear()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("id")
                if (id.isNotEmpty()) {
                    cachedAuthMethods.add(
                        JSONObject()
                            .put("id", id)
                            .put("name", m.optString("name", id))
                            .put("description", m.optString("description")),
                    )
                }
            }
        }
    }

    private fun parseModelsFrom(arr: JSONArray?) {
        if (arr == null) return
        synchronized(cachedModels) {
            cachedModels.clear()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("modelId", m.optString("id"))
                if (id.isNotEmpty()) {
                    cachedModels.add(
                        JSONObject()
                            .put("id", id)
                            .put("name", m.optString("name", id)),
                    )
                }
            }
        }
    }

    private fun emitTurnStarted(threadId: String, turnId: String) {
        emitEvent(
            "turn/started",
            JSONObject()
                .put("threadId", threadId)
                .put("turn", JSONObject().put("id", turnId).put("status", "inProgress")),
        )
    }

    private fun emitEvent(method: String, params: JSONObject) {
        runCatching {
            events.accept(JSONObject().put("method", method).put("params", params))
        }
    }

    @Throws(Exception::class)
    private fun rpcCall(
        method: String, params: JSONObject, timeoutMs: Long,
        future: CompletableFuture<JSONObject> = CompletableFuture(),
        guard: () -> Unit = {},
        beforeWrite: () -> Unit = {},
    ): JSONObject {
        val id = nextId.getAndIncrement()
        pending[id] = future
        try {
            synchronized(writeLock) {
                guard()
                beforeWrite()
                sendRaw(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params))
            }
            // Only the broker queue owner waits for session/prompt. Let that same
            // thread drain controls, never the socket reader or another poller.
            val pump = serviceControls
            if (method != "session/prompt" || pump == null) return future.get(timeoutMs, TimeUnit.MILLISECONDS)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val interval = TimeUnit.MILLISECONDS.toNanos(100)
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw java.util.concurrent.TimeoutException()
                try {
                    return future.get(minOf(remaining, interval), TimeUnit.NANOSECONDS)
                } catch (_: java.util.concurrent.TimeoutException) {
                    if (!future.isDone) pump()
                }
            }
        } catch (e: Exception) {
            val cause = e.cause ?: e
            throw if (cause is IOException) cause else IOException(cause.message ?: "RUNTIME_UNAVAILABLE", cause)
        } finally {
            pending.remove(id)
        }
    }

    private fun sendNotification(method: String, params: JSONObject) {
        sendRaw(JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params))
    }

    private fun sendRaw(payload: JSONObject) {
        synchronized(writeLock) {
            writer.write(payload.toString())
            writer.write("\n")
            writer.flush()
        }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val SESSION_TIMEOUT_MS = 20_000L
        private const val PROMPT_TIMEOUT_MS = 15 * 60 * 1000L
        private const val MAX_LINE_CHARS = 8 * 1024 * 1024
        /** Owner of tool calls first named while no turn of their session was active. */
        private val NO_TURN = Any()
    }
}
