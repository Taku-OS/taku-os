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
import org.agentos.lab.RuntimeRegistry.Companion.isLocalOpenCode
import org.agentos.lab.RuntimeRegistry.Companion.validOpenCodeArgs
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
    private val promptClockNanos: () -> Long = System::nanoTime,
    private val permissionHandler: ((threadId: String, turnId: String, params: JSONObject, mode: String) -> CompletableFuture<Boolean>)? = null,
) : AgentRuntime {

    override val runtimeId: String = profile.id
    val closeAfterTurn = profile.isLocalOpenCode
    private val openCodeStdio = RuntimeRegistry.isOpenCode(runtimeId) && profile.transport == RuntimeProfile.TRANSPORT_ACP_STDIO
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

    private var revokeRelay: (() -> Unit)? = null
    val usesHost = RuntimeHostClient.manages(profile)
    private var process: Process? = null
    private var socket: Socket? = null
    private lateinit var writer: BufferedWriter
    private lateinit var reader: BufferedReader
    private var readerThread: Thread? = null
    // Each transport's reader owns one generation. close() and every new connection advance it,
    // so a reader that outlives close()'s join can neither read the next connection's stream nor
    // fail its pending requests.
    @Volatile private var readerGeneration = 0

    // Remote session IDs are persisted, live bindings belong to this connection only.
    class Attachment(val session: String, val binding: String)
    val attached = ConcurrentHashMap<String, Attachment>()
    @Volatile var canLoad = false
        private set

    @Volatile internal var isolatedDecisions = false
        private set
    @Volatile internal var decisionSessionVerified = false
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
        @Volatile var progressed: Boolean = false,
        val toolTitles: MutableMap<String, String> = ConcurrentHashMap(),
        /** What each call was made with; its later updates may leave it out. */
        val toolInputs: MutableMap<String, Any> = ConcurrentHashMap(),
        /** Calls of the runtime's own file, search and shell tools: what they return is content, not a tool's word on how it went. */
        val contentTools: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val finishedTools: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        /** Calls the broker did not allow: already recorded for the event turn when they were refused. */
        val refusedTools: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        var pendingParagraph: Boolean = false,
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
        if (process != null || socket != null) close()
        attached.clear()
        toolCallOwners.clear()
        decisionSessions.clear()
        closed = false
        managedSlot = if (RuntimeManager.updatable(profile)) RuntimeManager.runtimeSlot(runtimeId) else null
        val slot = managedSlot.takeUnless { diagnostic }
        try {
            try {
                connectTransport()
            } catch (failure: IOException) {
                if (!usesHost || failure.message in setOf("RUNTIME_INTEGRITY_FAILED", "RUNTIME_UPDATE_COMPATIBILITY", "RUNTIME_UPDATE_HEALTH"))
                    RuntimeManager.bootFailed(runtimeId, slot)
                throw failure
            }
            handshake(slot)
            ready = true
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun handshake(slot: String?) {
        val clientCapabilities = JSONObject()
            .put("fs", JSONObject().put("readTextFile", false).put("writeTextFile", false))
            .put("terminal", false)
        val params = JSONObject()
            .put("protocolVersion", 1)
            .put("clientCapabilities", clientCapabilities)
            .put("clientInfo", JSONObject().put("name", "taku-broker").put("version", "1.0"))
        if (!openCodeStdio && token.isNotEmpty()) {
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
        decisionSessionVerified = false
        isolatedDecisions = result.optJSONObject("_meta")?.opt("takuIsolatedDecisions") == true
        capabilities = parseCapabilities(result)
        parseModelsFrom(result.optJSONArray("models"))
        parseAuthMethodsFrom(result.optJSONArray("authMethods"))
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
        if (sessionId in decisionSessions) throw InvitationDecision.IsolationUnavailable()
        parseModelsFrom(result.optJSONObject("models")?.optJSONArray("availableModels") ?: result.optJSONArray("models"))
        return sessionId
    }

    @Throws(Exception::class)
    override fun loadSession(threadId: String, remoteSessionId: String, cwd: String, mcpServer: JSONObject?) {
        ensureReady()
        if (remoteSessionId in decisionSessions) throw InvitationDecision.IsolationUnavailable()
        val mcpServers = JSONArray()
        if (mcpServer != null) mcpServers.put(mcpServer)
        val params = JSONObject()
            .put("sessionId", remoteSessionId)
            .put("cwd", cwd)
            .put("mcpServers", mcpServers)
        rpcCall("session/load", params, SESSION_TIMEOUT_MS)
    }

    private class DecisionOutput {
        val text = StringBuilder()
        @Volatile var refused = false
    }
    private val decisions = ConcurrentHashMap<String, DecisionOutput>()
    // Even after a reply, an adapter must not reuse that conversation for a later notification.
    private val decisionSessions = ConcurrentHashMap.newKeySet<String>()

    // Probe with an empty, tool-free session before offering consent. Never reuse the
    // probe for an invitation. Every real session must independently confirm its mode.
    internal fun verifyDecisionIsolation(cwd: String) {
        if (!decisionSessionVerified) newDecisionSession(cwd)
    }

    private fun newDecisionSession(cwd: String): String {
        // Only the connection owner may start a transport. A revoked probe must
        // never reopen a profile that was closed while it was waiting.
        if (!isReady) throw IOException("RUNTIME_UNAVAILABLE")
        if (!isolatedDecisions) throw InvitationDecision.IsolationUnavailable()
        val created = rpcCall("session/new", JSONObject().put("cwd", cwd).put("mcpServers", JSONArray())
            .put("_meta", JSONObject().put("permissionMode", "readOnly").put("ephemeral", true)
                .put("tools", false)), SESSION_TIMEOUT_MS)
        val accepted = created.optJSONObject("_meta")
        val session = created.opt("sessionId") as? String
        if (accepted == null || accepted.opt("ephemeral") != true || accepted.opt("tools") != false ||
            accepted.optString("permissionMode") != "readOnly" || session.isNullOrBlank() ||
            attached.values.any { it.session == session } || activeTurns.containsKey(session) ||
            !decisionSessions.add(session)) {
            isolatedDecisions = false
            decisionSessionVerified = false
            throw InvitationDecision.IsolationUnavailable()
        }
        decisionSessionVerified = true
        return session
    }

    /** Session updates are consumed here, without going through the chat transcript.
     * No session is attached to a phone bridge. Permission requests have no active turn. */
    internal fun invitation(cwd: String, claim: java.util.concurrent.Callable<String>): JSONObject {
        val session = newDecisionSession(cwd)
        val output = DecisionOutput()
        if (decisions.putIfAbsent(session, output) != null) throw InvitationDecision.IsolationUnavailable()
        try {
            val spec = MemoryGen.spec("invitation")
            val prefix = spec.getString("instructions") + "\nReturn a single JSON object matching " +
                spec.getJSONObject("schema").toString() + "\nNotification data follows.\n"
            val blocks = JSONArray()
            val response = rpcCall("session/prompt", JSONObject().put("sessionId", session).put("prompt", blocks),
                90_000L, beforeWrite = {
                    if (!isReady || !isolatedDecisions || output.refused) throw IOException("DECISION_INCOMPLETE")
                    blocks.put(JSONObject().put("type", "text").put("text", prefix + claim.call()))
                })
            if (output.refused || TurnOutcome.fromStopReason(response.optString("stopReason")) != TurnOutcome.DONE)
                throw IOException("DECISION_INCOMPLETE")
            val text = output.text.toString().ifEmpty { response.optString("text") }
            return JSONObject().put("final", text).put("model", runtimeId)
                .put("usage", response.optJSONObject("usage"))
        } finally {
            decisions.remove(session)
        }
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
            val result = try {
                rpcCall("session/prompt", params, PROMPT_TIMEOUT_MS, ctx) {
                    emitTurnStarted(threadId, turnId)
                    val item = JSONObject().put("id", UUID.randomUUID().toString()).put("type", "userMessage")
                        .put("content", prompt.input)
                    emitEvent("item/completed", JSONObject().put("threadId", threadId).put("turnId", turnId).put("item", item))
                }
            } catch (failure: IOException) {
                // A stopped process may exit without a reply or ignore cancellation.
                // Retire it, then finish any partial message through the normal stop path.
                if (!openCodeStdio || !ctx.stopping) throw failure
                close()
                JSONObject()
            }

            // A runtime can complete normally while a cancel is already in flight.
            val outcome = if (ctx.stopping) TurnOutcome.STOPPED else TurnOutcome.fromStopReason(result.optString("stopReason"))
            finishOpenTools(ctx, outcome)
            val finalText = ctx.textBuffer.toString().ifEmpty { if (ctx.stopping) "" else result.optString("text") }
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
            if (failure.cause is java.util.concurrent.TimeoutException) close()
            finishOpenTools(ctx, TurnOutcome.FAILED)
            emitEvent(
                "turn/completed",
                JSONObject()
                    .put("threadId", threadId)
                    .put("turn", JSONObject().put("id", turnId).put("status", "failed")),
            )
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
        readerGeneration++
        revokeRelay?.invoke()
        revokeRelay = null
        attached.clear()
        ready = false
        for (future in pending.values) {
            future.completeExceptionally(IOException("RUNTIME_CLOSED"))
        }
        pending.clear()
        if (::writer.isInitialized) runCatching { writer.close() }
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
        // Finish the old reader's pending-RPC cleanup before a retry can start.
        val thread = readerThread
        readerThread = null
        if (thread != null && thread !== Thread.currentThread()) runCatching { thread.join(1_000) }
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
                // Also validate previously persisted profiles before starting a child.
                if (RuntimeRegistry.isOpenCodeLauncher(profile.command) &&
                    (!profile.isLocalOpenCode || !profile.validOpenCodeArgs || !profile.useMagpie ||
                        (runtimeId == RuntimeRegistry.HOSTED_OPENCODE_ID && !usesHost)))
                    throw IOException("INVALID_RUNTIME_CONFIG")
                val cmd = ArrayList<String>()
                cmd.add(profile.command)
                cmd.addAll(profile.args)
                runtimeHome.mkdirs()
                val pb = ProcessBuilder(cmd)
                pb.redirectErrorStream(false)
                val env = pb.environment()
                if (usesHost) {
                    env.clear()
                } else if (profile.isLocalOpenCode) {
                    // Inherited provider keys, plugins and proxy credentials do not belong to the child.
                    env.keys.retainAll(setOf("ANDROID_ROOT", "ANDROID_DATA", "ANDROID_TZDATA_ROOT", "LANG", "TZ"))
                    env["PATH"] = "/system/bin:/system_ext/bin"
                }
                env["HOME"] = runtimeHome.absolutePath
                env["XDG_CONFIG_HOME"] = File(runtimeHome, "config").apply { mkdirs() }.absolutePath
                env["XDG_DATA_HOME"] = File(runtimeHome, "data").apply { mkdirs() }.absolutePath
                env["XDG_CACHE_HOME"] = File(runtimeHome, "cache").apply { mkdirs() }.absolutePath
                env["SSL_CERT_FILE"] = "/system_ext/etc/codex/cacert.pem"
                env["NO_PROXY"] = "127.0.0.1,localhost,::1"
                // The local adapter gets its route only from RuntimeManager.buildAccountEnv.
                if (!usesHost && profile.useMagpie && !profile.isLocalOpenCode) {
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
                    if (k == MESSAGES_MODEL) continue
                    if (profile.isLocalOpenCode && k !in OPENCODE_ROUTE_ENV) continue
                    if (v.isNotEmpty()) env[k] = v
                }
                val started = if (usesHost) {
                    if (profile.args.isNotEmpty()) throw IOException("INVALID_RUNTIME_CONFIG")
                    if (accountEnv.containsKey(MESSAGES_MODEL) || (profile.isLocalOpenCode && env["TAKU_OC_ROUTE"] == "magpie")) {
                        val relay = MagpieWorkerRelay.acp()
                        val owner = java.util.UUID.randomUUID().toString()
                        revokeRelay = { relay.revokeWorkerToken(owner) }
                        env.putAll(relayEnvironment(runtimeId, relay, owner, accountEnv[MESSAGES_MODEL]))
                    }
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
                writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))
                reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            }
            else -> throw IOException("INVALID_RUNTIME_CONFIG")
        }
        // EOF may precede close(). An old reader must never revoke a replacement process.
        val onDisconnect = revokeRelay
        val source = reader
        val owner = ++readerGeneration
        readerThread = Thread({ try { readLoop(source, owner) } finally { onDisconnect?.invoke() } },
            "taku-acp-reader-$runtimeId").apply {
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
            socket = ssl
            ssl.connect(InetSocketAddress(host, port), 8_000)
            ssl.soTimeout = HANDSHAKE_TIMEOUT_MS.toInt()
            ssl.startHandshake()
            ssl.soTimeout = 0
            return ssl
        }
        val sep = endpoint.lastIndexOf(':')
        val host = endpoint.substring(0, sep)
        val port = endpoint.substring(sep + 1).toInt()
        val plain = Socket()
        socket = plain
        plain.connect(InetSocketAddress(host, port), 8_000)
        return plain
    }

    private fun readLoop(source: BufferedReader, owner: Int) {
        fun current() = !closed && readerGeneration == owner
        try {
            while (current()) {
                val line = source.readLine() ?: break
                if (line.isBlank()) continue
                if (line.length > MAX_LINE_CHARS) continue
                val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
                if (!current()) break
                handleIncoming(msg)
            }
        } catch (_: Exception) {
            // Transport closed; fail any pending RPC futures below.
        } finally {
            // A superseded reader leaves the newer connection's state alone.
            if (readerGeneration == owner) {
                ready = false
                for (future in pending.values) {
                    future.completeExceptionally(IOException("RUNTIME_UNAVAILABLE"))
                }
                pending.clear()
            }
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
        decisions[sessionId]?.let { decision ->
            when (kind) {
                "agent_message_chunk" -> decision.text.append(extractChunkText(update))
                "tool_call", "tool_call_update" -> decision.refused = true
            }
            return
        }
        if (kind == "tool_call" || kind == "tool_call_update") {
            handleToolUpdate(sessionId, activeTurns[sessionId], update)
            return
        }
        val ctx = activeTurns[sessionId] ?: return
        if (ctx.stopping || ctx.promptReply.isDone) return
        when (kind) {
            "agent_message_chunk" -> {
                val chunk = extractChunkText(update)
                if (chunk.isEmpty()) return
                if (chunk.isNotBlank()) ctx.progressed = true
                // A progress note and its post-tool answer are distinct text blocks.
                val delta = if (ctx.pendingParagraph && ctx.textBuffer.isNotEmpty() &&
                    !ctx.textBuffer.endsWith("\n") && !chunk.startsWith("\n")
                ) "\n\n$chunk" else chunk
                ctx.pendingParagraph = false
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
                if (delta.isNotBlank()) ctx.progressed = true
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

    private fun emitTool(ctx: ActiveTurnContext, id: String, title: String, status: String) {
        val item = JSONObject().put("id", id).put("type", "dynamicToolCall").put("tool", title).put("status", status)
        emitEvent(
            if (status == "inProgress") "item/started" else "item/completed",
            JSONObject().put("threadId", ctx.threadId).put("turnId", ctx.turnId).put("item", item),
        )
    }

    private fun finishOpenTools(ctx: ActiveTurnContext, outcome: TurnOutcome) {
        // Every runtime: updates are ignored once Stop is requested, and cancellation at a
        // native approval may have no final tool frame. Never leave a spinner or infer
        // success for an operation without a result. Other runtimes keep their own final
        // frames on a normal end; only a stopped or failed turn closes what is still open.
        if (!RuntimeRegistry.isOpenCode(runtimeId) && outcome == TurnOutcome.DONE) return
        for ((id, title) in ctx.toolTitles) {
            if (ctx.finishedTools.add(id)) {
                emitTool(ctx, id, title, if (outcome == TurnOutcome.FAILED) "failed" else "interrupted")
            }
        }
    }

    private fun handleToolUpdate(sessionId: String, ctx: ActiveTurnContext?, update: JSONObject) {
        val toolCallId = update.optString("toolCallId").ifEmpty { "tool-${UUID.randomUUID()}" }
        // An update for an earlier turn's tool call (a cancelled task's tool finishing late), or one
        // arriving after this turn's reply, is not this turn's.
        if (!claim(sessionId, ctx, toolCallId) || ctx == null || ctx.stopping || ctx.promptReply.isDone) return
        val title = update.optString("title", update.optString("kind", "tool"))
        val status = update.optString("status", "in_progress")
        // A terminal tool update is final for this prompt. Ignore retransmits and
        // regressions after checking session ownership (any runtime).
        if (toolCallId in ctx.finishedTools) return
        if (status == "completed" || status == "failed") ctx.finishedTools += toolCallId
        // Only an accepted tool event counts as progress. Updates may omit the original title.
        ctx.progressed = true
        val displayTitle = if (update.has("title") && title.isNotBlank()) title
            else ctx.toolTitles[toolCallId] ?: update.optString("kind", "tool")
        ctx.toolTitles[toolCallId] = displayTitle
        if (!update.isNull("rawInput")) ctx.toolInputs[toolCallId] = update.get("rawInput")
        if (update.optString("kind") in CONTENT_KINDS) ctx.contentTools += toolCallId
        ctx.pendingParagraph = true
        // The broker's own tools are recorded where they answer, with their real receipt.
        if (toolCallId in ctx.finishedTools && "taku_phone" !in displayTitle && toolCallId !in ctx.refusedTools)
            EventTurn.item(ctx.threadId, ctx.turnId, displayTitle, ctx.toolInputs[toolCallId],
                EventOutcome.judge(displayTitle, status == "completed", when {
                    toolCallId in ctx.contentTools -> null
                    update.isNull("rawOutput") -> update.opt("content")
                    else -> update.get("rawOutput")
                }))
        emitTool(ctx, toolCallId, displayTitle, when (status) {
            "completed", "failed" -> status
            else -> "inProgress"
        })
    }

    private fun handleServerRequest(id: Any, method: String, params: JSONObject) {
        if (method == "session/request_permission") {
            val sessionId = params.optString("sessionId")
            decisions[sessionId]?.refused = true
            val toolCallId = params.optJSONObject("toolCall")?.optString("toolCallId").orEmpty()
            // A request for an earlier turn's tool call is refused, never shown or approved under the current turn.
            val turn = activeTurns[sessionId]
            val ctx = if (toolCallId.isEmpty() || claim(sessionId, turn, toolCallId)) turn else null
            val options = params.optJSONArray("options") ?: JSONArray()
            val once = (0 until options.length()).mapNotNull { options.optJSONObject(it) }
                .firstOrNull { it.optString("kind") == "allow_once" }?.optString("optionId").orEmpty()
            // Keep the protocol reader free for cancellation and completion while the card is visible.
            val answer = when {
                // Local OpenCode actions are exclusively native MCP calls. A generic
                // ACP option has no verified phone arguments, even in Full mode.
                openCodeStdio -> null
                ctx == null || ctx.stopping || ctx.promptReply.isDone || once.isEmpty() -> null
                toolCallId in ctx.finishedTools -> null
                ctx.permissionMode == "full" -> CompletableFuture.completedFuture(true)
                ctx.permissionMode == "ask" -> runCatching {
                    ctx.progressed = true
                    permissionHandler?.invoke(ctx.threadId, ctx.turnId, params, ctx.permissionMode)
                }.getOrNull()
                else -> null
            }
            (answer ?: CompletableFuture.completedFuture(false)).whenCompleteAsync { allowed, _ ->
                if (allowed != true && ctx != null && !ctx.stopping && ctx.refusedTools.add(toolCallId))
                    EventTurn.item(ctx.threadId, ctx.turnId, ctx.toolTitles[toolCallId] ?: toolCallId,
                        ctx.toolInputs[toolCallId] ?: params.optJSONObject("toolCall")?.opt("rawInput"),
                        // OpenCode's own actions are never available here, so no grant of the user could change this answer.
                        if (openCodeStdio) EventOutcome.Obstacle.EVENT_TOOL_FAILED else EventOutcome.Obstacle.EVENT_NEEDS_PERMISSION)
                val outcome = if (allowed == true && ctx != null && activeTurns[sessionId] === ctx &&
                    !ctx.stopping && !ctx.promptReply.isDone && toolCallId !in ctx.finishedTools)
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
            supportsSubscription = profile.isLocalOpenCode || RuntimeRegistry.supportsSubscription(profile.id) || (initResult.optJSONArray("authMethods")?.length() ?: 0) > 0,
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
        prompt: ActiveTurnContext? = null,
        guard: () -> Unit = {},
        beforeWrite: () -> Unit = {},
    ): JSONObject {
        val id = nextId.getAndIncrement()
        val future = prompt?.promptReply ?: CompletableFuture<JSONObject>()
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
            val watchFirst = RuntimeRegistry.isOpenCode(runtimeId) && profile.useMagpie &&
                (accountEnv["TAKU_OC_ROUTE"] ?: "magpie") == "magpie"
            if (prompt == null || (pump == null && !watchFirst)) return future.get(timeoutMs, TimeUnit.MILLISECONDS)
            val started = promptClockNanos()
            val deadline = started + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val interval = TimeUnit.MILLISECONDS.toNanos(100)
            while (true) {
                val now = promptClockNanos()
                val remaining = deadline - now
                if (remaining <= 0) throw java.util.concurrent.TimeoutException()
                // OpenCode can stay alive while Magpie waits for an unreachable upstream.
                // Once work starts, keep the normal budget for tools, approvals and streaming.
                if (watchFirst && !prompt.progressed && now - started >= FIRST_PROGRESS_NANOS) {
                    synchronized(writeLock) {
                        if (!prompt.stopping && !prompt.progressed) {
                            future.completeExceptionally(java.util.concurrent.TimeoutException())
                        }
                    }
                }
                try {
                    return future.get(minOf(remaining, interval), TimeUnit.NANOSECONDS)
                } catch (_: java.util.concurrent.TimeoutException) {
                    if (!future.isDone) pump?.invoke()
                }
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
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
        private val CONTENT_KINDS = setOf("read", "edit", "delete", "move", "search", "execute", "think")

        // Broker metadata only. The host receives just the vendor's endpoint and disposable key.
        internal const val MESSAGES_MODEL = "TAKU_MAGPIE_MESSAGES_MODEL"

        internal fun relayEnvironment(id: String, relay: MagpieWorkerRelay, owner: String, model: String?): Map<String, String> {
            if (id == RuntimeRegistry.HOSTED_OPENCODE_ID) {
                return mapOf("OPENAI_BASE_URL" to MagpieWorkerRelay.ACP_BASE_URL + "/v1",
                    "OPENAI_API_KEY" to relay.issueWorkerToken(owner))
            }
            val vendor = when (id) {
                RuntimeRegistry.CLAUDE_ID -> "ANTHROPIC"
                RuntimeRegistry.DSH_ID -> "DEEPSEEK"
                else -> throw IOException("INVALID_RUNTIME_CONFIG")
            }
            // Both pinned clients append /v1/messages. They can choose native model names
            // internally, so the broker binds the selected Magpie model to the token.
            return mapOf("${vendor}_BASE_URL" to MagpieWorkerRelay.ACP_BASE_URL,
                "${vendor}_API_KEY" to relay.issueMessagesToken(owner, requireNotNull(model)))
        }

        private val OPENCODE_ROUTE_ENV = setOf("TAKU_OC_ROUTE", "OPENAI_BASE_URL", "OPENAI_API_KEY", "OPENAI_MODEL")
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val SESSION_TIMEOUT_MS = 20_000L
        private const val PROMPT_TIMEOUT_MS = 15 * 60 * 1000L
        private val FIRST_PROGRESS_NANOS = TimeUnit.SECONDS.toNanos(60)
        private const val MAX_LINE_CHARS = 8 * 1024 * 1024
        /** Owner of tool calls first named while no turn of their session was active. */
        private val NO_TURN = Any()
    }
}
