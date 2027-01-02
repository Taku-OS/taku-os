package org.agentos.lab

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.taku.acphost.*
import org.agentos.lab.RuntimeRegistry.Companion.isLocalOpenCode
import org.json.JSONArray
import org.json.JSONObject

/**
 * Broker-owned multi-runtime coordinator.
 *
 * - Keeps [CodexAppServer] as the default `"codex"` runtime with zero regressions.
 * - Routes ACP runtimes (hosted OpenCode, `claude`, `dsh`, `acp:*`) through [AcpAgentRuntime] + [TakuMcpBridge].
 * - Preserves per-thread runtime affinity via [RuntimeRegistry].
 */
internal object RuntimeManager {
    private val registry = RuntimeRegistry()
    private val slots = RuntimeSlots(File("/data/local/agentos/runtime-updates"))
    internal val updates by lazy {
        RuntimeUpdates(File("/data/local/agentos/private/runtime-updates"), RuntimeChannel(),
            installed = { id -> registry.profile(id)?.let { updatable(it) && registry.isInstalled(it) } == true },
            stage = { release, keep, progress ->
                if (release.layout.acp && (RuntimeHostClient.enabled || release.layout.hostOnly)) {
                    RuntimeHostClient.stage(release, keep, progress)
                } else {
                    slots.prune(release.id, keep)
                    slots.prepare(release, progress)
                }
            })
    }
    internal fun updatable(profile: RuntimeProfile): Boolean {
        val layout = runtimeLayouts[profile.id] ?: return false
        if (!profile.builtIn) return false
        if (!layout.acp) return profile.transport == RuntimeProfile.TRANSPORT_CODEX &&
            profile.command == "/system_ext/bin/${layout.cli}" && profile.args == listOf("app-server")
        return profile.transport == RuntimeProfile.TRANSPORT_ACP_STDIO && profile.args.isEmpty() &&
            profile.command == "/system_ext/bin/${profile.id}-acp" &&
            (!layout.hostOnly || RuntimeHostClient.manages(profile))
    }

    @JvmStatic fun codexVersion() = updates.version("codex").ifEmpty { "unknown" }

    @JvmStatic fun runtimeSlot(id: String) = updates.active(id)?.slot

    // Called only with the identity captured at process launch. Late events from a retired
    // generation cannot penalize its successor. Cleanup and cancellation do not count.
    @JvmStatic fun stable(id: String, slot: String) { runCatching { updates.stable(id, slot) } }

    @JvmStatic fun bootFailed(id: String, slot: String?) {
        if (slot != null) updates.unhealthy(id, slot)
    }

    @JvmStatic fun watchExit(id: String, slot: String?, process: Process, closed: java.util.function.BooleanSupplier) {
        if (slot == null) return
        kotlin.concurrent.thread(isDaemon = true, name = "runtime-exit-$id") {
            runCatching {
                val exit = process.waitFor()
                if (!closed.asBoolean && exit > 0 && exit != 143 && exit != 137 && exit != 255)
                    updates.unhealthy(id, slot, crash = true)
            }
        }
    }

    @JvmStatic @JvmOverloads fun bindUpdate(id: String, builder: ProcessBuilder, diagnostic: Boolean = false) {
        val release = updates.active(id) ?: return
        try {
            builder.useSlot(release, slots.verify(release))
        } catch (error: Exception) {
            if (!diagnostic) updates.unhealthy(id, release.slot)
            throw error
        }
    }

    // Executed by the broker dispatcher between tasks, never from the network worker.
    private var nextTick = 0L
    // @JvmStatic + @Synchronized locks the Class, not the Kotlin object. Always take the
    // same instance monitor as controlLocked/usingRuntime BEFORE the update journal.
    // Otherwise a settings read can hold the manager while activation calls closeInstance.
    @JvmStatic fun tickUpdates() = synchronized(this) { tickUpdatesLocked() }

    private fun tickUpdatesLocked() {
        val now = System.nanoTime()
        if (now < nextTick) return
        nextTick = now + 1_000_000_000L
        runCatching {
            updates.schedule()
            for (id in updates.pending()) {
                updates.activate(id, idle = {
                    !ModelConnection.busy() && reservedRuntime == null && !openCodeAccount.busy(id) && !agyAccount.busy(id) && activeAcpTurn == null && claudeLoginProcess == null &&
                        !CodexAppServer.booting && (id != "codex" ||
                        (!CodexAppServer.updateWouldInterrupt() &&
                        JSONObject(AgentAccount.snapshot()).optString("phase") != "pending"))
                }) {
                    if (id == "codex") {
                        CodexAppServer.shared?.close()
                        CodexAppServer.shared = null
                    } else closeInstance(id)
                }
            }
        }.onFailure {
            nextTick = System.nanoTime() + TimeUnit.MINUTES.toNanos(1)
            System.err.println("Runtime update maintenance: " + it.javaClass.simpleName)
        }
    }

    private val agyAccount = AgyAccount(registry)
    private val openCodeAccount = OpenCodeAccount(registry)
    private val acpInstances = AcpConnections(registry, ::newAcp) { runtime ->
        runtime.verifyDecisionIsolation(decisionDirectory(runtime.runtimeId, runtime.usesHost).absolutePath)
    }
    private val mcpBridge = TakuMcpBridge()
    @Volatile private var activeAcpTurn: ActiveAcpTurn? = null
    @Volatile private var claudeLoginProcess: Process? = null
    @Volatile private var claudeLoginCancelled = false
    private val claudeLoginLock = Any()

    // The broker owns the task, not the ACP peer. A restored session can serve many
    // tasks, but a task directory can publish only one thread/turn association.
    internal class ActiveAcpTurn(
        directory: File,
        val runtimeId: String,
        val threadId: String,
        val remoteSessionId: String,
        val turnId: String,
    ) {
        private val taskId = directory.name
        private val info = File(directory, "runtime-info.json")
        private val cancel = File(directory, "cancel")
        private var cancellationSent = false

        fun bind(request: JSONObject, version: String, model: String? = null) {
            requireUnbound(info.parentFile, request, threadId)
            TaskBroker.write(info, JSONObject()
                .put("taskId", taskId)
                .put("threadId", threadId)
                .put("turnId", turnId)
                .put("runtime", "$runtimeId-$version")
                .put("model", model)
                .put("runtimeId", runtimeId)
                .put("turnStarted", true)
                .toString())
        }

        companion object {
            /** The task request still names this directory, its thread, and no turn is bound yet. */
            fun requireUnbound(directory: File, request: JSONObject, threadId: String? = null) {
                val conversation = request.optString("conversationId")
                if (request.opt("id") != directory.name || File(directory, "runtime-info.json").exists() ||
                    (threadId != null && conversation.isNotEmpty() && conversation != threadId))
                    throw IOException("SOURCE_CHANGED")
            }
        }

        // cancelQueued can observe an idle thread just before turn/started and
        // publish its marker after the last preflight check. Poll on the queue
        // owner and interrupt only this turn, once, through the usual stop path.
        fun pollCancellation(interrupt: (String, String) -> Unit) {
            if (cancellationSent || !cancel.isFile) return
            cancellationSent = true
            try {
                interrupt(threadId, turnId)
            } catch (error: IOException) {
                if (error.message != "TURN_CHANGED") throw error
            }
        }
    }

    @JvmStatic
    fun activeRuntimeId(): String = registry.activeRuntimeId()

    @JvmStatic
    fun threadRuntimeId(threadId: String?): String {
        if (threadId.isNullOrEmpty()) return registry.activeRuntimeId()
        return registry.threadRuntimeId(threadId)
    }

    @JvmStatic
    fun isCodexThread(threadId: String?): Boolean = threadRuntimeId(threadId) == RuntimeRegistry.CODEX_ID

    @JvmStatic
    fun isActiveCodex(): Boolean = registry.activeRuntimeId() == RuntimeRegistry.CODEX_ID

    @JvmStatic
    fun isAnyRuntimeReady(): Boolean =
        CodexAppServer.shared != null || acpInstances.anyReady()

    @JvmStatic
    fun isBusy(): Boolean = reservedRuntime != null

    @Volatile private var reservedRuntime: String? = null
    private var refreshAfterTurn = false

    // Reserve before acquiring the transport, including handshake and session setup.
    // Never hold the monitor across the prompt or the queue's control callbacks.
    internal fun <T> usingRuntime(id: String, work: () -> T): T {
        synchronized(this) {
            if (reservedRuntime != null || openCodeAccount.busy(id) || agyAccount.busy(id)) throw IOException("TASKS_RUNNING")
            reservedRuntime = id
        }
        try {
            return work()
        } finally {
            synchronized(this) {
                reservedRuntime = null
                // Early exits (bad attachment, pre-cancel, failed restore) may have
                // started OpenCode without ever receiving a tool binding to release.
                if (refreshAfterTurn || acpInstances[id]?.closeAfterTurn == true) {
                    refreshAfterTurn = false
                    closeInstance(id)
                }
            }
        }
    }

    @JvmStatic
    @Throws(Exception::class)
    fun control(input: JSONObject): JSONObject {
        val action = input.optString("action", "list")
        if (action == "accountAuth") {
            val id = input.getString("id")
            if (id == AgyProtocol.ID) return controlLocked(action, input)
            if (id != RuntimeRegistry.CLAUDE_ID || input.optString("code").isBlank()) {
                // Authentication can join a cold probe. Reserve the profile without
                // holding the manager monitor while waiting for the transport.
                return usingRuntime(id) {
                    if (registry.profile(id)?.isLocalOpenCode == true) throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
                    val methodId = input.getString("methodId")
                    val res = acquireAcp(id).authenticate(methodId)
                    if (res.optBoolean("authenticated", false)) {
                        registry.updateSubscriptionState(id, "connected", res.optString("plan"))
                    }
                    res
                }
            }
        }
        return controlLocked(action, input)
    }

    @Synchronized
    private fun controlLocked(action: String, input: JSONObject): JSONObject {
        if ((action == "configure" || action == "remove" || action.startsWith("account") && action != "accountRead")
                && reservedRuntime == input.optString("id").trim()) throw IOException("TASKS_RUNNING")
        val targetId = input.optString("id").trim()
        if (action in setOf("configure", "remove", "accountSave", "accountClear", "test") &&
            (openCodeAccount.busy(targetId) || (action != "accountClear" && agyAccount.busy(targetId)))) throw IOException("TASKS_RUNNING")
        return when (action) {
            "list" -> listRuntimes()
            "checkUpdates" -> { updates.check(); listRuntimes() }
            "autoUpdate" -> {
                updates.enable(input.get("enabled") as? Boolean ?: throw IOException("INVALID_ARGUMENT"))
                listRuntimes()
            }
            "update" -> {
                val id = input.getString("id")
                updates.request(id, if (input.has("quote")) input.getString("quote") else null)
                readRuntime(id)
            }
            "read" -> readRuntime(input.getString("id"))
            "select" -> selectRuntime(input.getString("id"))
            "install", "uninstall", "cancelInstall", "cancelDownload" -> {
                val id = input.getString("id")
                val profile = registry.profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
                if (action == "cancelDownload" && id != AgyProtocol.ID) throw IOException("INVALID_ARGUMENT")
                val downloads = RuntimeHostClient
                if (!downloads.manages(profile)) throw IOException("RUNTIME_DOWNLOAD_UNAVAILABLE")
                if (action == "uninstall") {
                    updates.requireRemovable(id)
                    if (activeRuntimeId() == id) throw IOException("RUNTIME_ACTIVE")
                    if (reservedRuntime == id || openCodeAccount.busy(id) || agyAccount.busy(id) || activeAcpTurn?.runtimeId == id ||
                        (id == RuntimeRegistry.CLAUDE_ID && claudeLoginProcess != null)
                    ) throw IOException("TASKS_RUNNING")
                    closeInstance(id)
                }
                downloads.change(id, action)
                if (action == "uninstall") updates.removed(id)
                describeProfile(profile)
            }
            "configure" -> {
                val token = if (input.has("token")) input.optString("token") else null
                val configured = registry.configure(input, token)
                closeInstance(configured.id)
                describeProfile(configured)
            }
            "test" -> testRuntime(input.getString("id"))
            "remove" -> {
                val id = input.getString("id")
                registry.remove(id)
                closeInstance(id)
                listRuntimes()
            }
            "accountRead" -> {
                val id = input.optString("id")
                if (id.isEmpty()) {
                    val arr = JSONArray()
                    for (p in registry.profiles()) arr.put(resolveAccountStatus(p))
                    JSONObject().put("accounts", arr)
                } else {
                    val profile = registry.profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
                    resolveAccountStatus(profile)
                }
            }
            "accountSave" -> {
                val id = input.getString("id")
                if (id == RuntimeRegistry.CODEX_ID) {
                    val connMode = input.optString("connectionMode", input.optString("authMode", "direct"))
                    val targetMode = if (connMode == "magpie") "magpie" else "openai"
                    val model = input.optString("magpieModel")
                    ModelConnection.control(JSONObject().put("action", "select").put("mode", targetMode).put("model", model))
                    resolveAccountStatus(registry.profile(id)!!)
                } else {
                    val saved = registry.saveAccount(id, input)
                    openCodeAccount.cancel(id)
                    closeInstance(id)
                    saved
                }
            }
            "accountClear" -> {
                val id = input.getString("id")
                if (id == AgyProtocol.ID) {
                    val profile = registry.profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
                    closeInstance(id)
                    agyAccount.cancel()
                    agyAccount.begin(profile, "logout")
                } else if (id == RuntimeRegistry.CODEX_ID) {
                    runCatching { cancelSubscriptionLogin(id) }
                    if (ModelConnection.local()) {
                        ModelConnection.control(JSONObject().put("action", "select").put("mode", "openai").put("model", ""))
                    }
                    resolveAccountStatus(registry.profile(id)!!)
                } else {
                    if (id == RuntimeRegistry.CLAUDE_ID) {
                        stopClaudeLoginProcess()
                        runCatching {
                            val bin = resolveClaudeCli()
                            if (bin != null) claudeAuth(bin, "logout")
                        }
                    }
                    // Starts the CLI sign-out in the background (it needs the account state first),
                    // then the stored account is cleared whatever the CLI does.
                    registry.profile(id)?.takeIf { it.isLocalOpenCode }?.let { openCodeAccount.logout(it) }
                    val cleared = registry.clearAccount(id)
                    closeInstance(id)
                    cleared
                }
            }
            "accountLogin" -> {
                val id = input.getString("id")
                val methodId = input.optString("methodId")
                startSubscriptionLogin(id, methodId)
            }
            "accountCancel" -> {
                val id = input.getString("id")
                cancelSubscriptionLogin(id)
            }
            "accountAuth" -> if (targetId == AgyProtocol.ID) {
                if (input.optString("methodId") !in setOf("", "oauth-personal")) throw IOException("INVALID_ARGUMENT")
                agyAccount.submit(input.optString("code").trim())
            } else submitClaudeAuthCode(input.getString("code").trim())
            else -> throw IOException("UNSUPPORTED_RUNTIME_ACTION")
        }
    }

    @JvmStatic
    fun listRuntimes(): JSONObject {
        val active = registry.activeRuntimeId()
        val arr = JSONArray()
        for (profile in registry.profiles()) {
            arr.put(describeProfile(profile))
        }
        return updates.scheduleStatus()
            .put("active", active)
            .put("runtimes", arr)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun readRuntime(id: String): JSONObject {
        val profile = registry.profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        val view = describeProfile(profile)
        if (profile.id != RuntimeRegistry.CODEX_ID) {
            val running = acpInstances[profile.id]
            if (id == AgyProtocol.ID) {
                val ids = view.getJSONObject("account").getJSONArray("models")
                view.put("models", JSONArray((0 until ids.length()).map {
                    val model = ids.getString(it)
                    JSONObject().put("id", model).put("name", model)
                }))
            } else view.put("models", running?.listModels() ?: JSONArray())
        }
        return view
    }

    @JvmStatic
    @Throws(Exception::class)
    @Synchronized
    fun selectRuntime(id: String): JSONObject {
        if (ModelConnection.busy() || isBusy() || agyAccount.busy(id)) {
            throw IOException("TASKS_RUNNING")
        }
        val previous = registry.activeRuntimeId()
        val target = registry.setActive(id)
        if (previous != target.id) {
            if (previous == RuntimeRegistry.CODEX_ID) {
                val codex = CodexAppServer.shared
                if (codex != null) {
                    runCatching { codex.close() }
                    CodexAppServer.shared = null
                }
            } else {
                closeInstance(previous)
            }
        }
        return listRuntimes()
    }

    @JvmStatic
    @Throws(Exception::class)
    fun testRuntime(id: String): JSONObject {
        val profile = registry.profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        if (!registry.isInstalled(profile)) throw IOException("RUNTIME_NOT_INSTALLED")
        val started = System.nanoTime()
        if (profile.id == RuntimeRegistry.CODEX_ID) {
            val cmd = ProcessBuilder(profile.command, "--version")
            bindUpdate("codex", cmd, diagnostic = true)
            val proc = cmd.start()
            val ver = try {
                if (!proc.waitFor(15, TimeUnit.SECONDS) || proc.exitValue() != 0) throw IOException("RUNTIME_UNAVAILABLE")
                proc.inputStream.bufferedReader().use { it.readLine() ?: throw IOException("RUNTIME_UNAVAILABLE") }
            } finally { proc.destroy() }
            val latencyMs = (System.nanoTime() - started) / 1_000_000L
            return RuntimeTestResult(
                ok = true,
                version = ver,
                capabilities = RuntimeCapabilities.CODEX,
                latencyMs = latencyMs,
                message = "Codex runtime verified",
            ).toJson()
        }
        val probe = AcpAgentRuntime(profile, registry.readToken(profile.id), RuntimeEvents { }, accountEnv = buildAccountEnv(profile), diagnostic = true)
        return try {
            probe.initialize()
            val latencyMs = (System.nanoTime() - started) / 1_000_000L
            RuntimeTestResult(
                ok = true,
                version = if (updatable(profile)) updates.version(id).ifEmpty { probe.runtimeVersion } else probe.runtimeVersion,
                capabilities = probe.capabilities,
                latencyMs = latencyMs,
                message = "ACP handshake succeeded",
            ).toJson().put("adapterVersion", probe.runtimeVersion).put("authMethods", probe.authMethods())
        } catch (failure: Exception) {
            throw IOException(failure.message?.takeIf { it.matches(Regex("[A-Z][A-Z_]{2,64}")) } ?: "RUNTIME_UNAVAILABLE")
        } finally {
            probe.close()
        }
    }

    @JvmStatic
    @Throws(Exception::class)
    fun createAcpThread(): JSONObject {
        val runtimeId = registry.activeRuntimeId()
        val profile = registry.profile(runtimeId) ?: throw IOException("RUNTIME_NOT_FOUND")
        // An empty chat has no turn to release the OpenCode child. Validate now and
        // let runReserved start the transport with the first message.
        val runtime = if (profile.isLocalOpenCode || profile.id == AgyProtocol.ID) null else acquireAcp(runtimeId)
        return saveAcpThread(profile, runtime)
    }

    @Synchronized
    private fun saveAcpThread(profile: RuntimeProfile, runtime: AcpAgentRuntime?): JSONObject {
        val runtimeId = profile.id
        if (registry.activeRuntimeId() != runtimeId || registry.profile(runtimeId) != profile ||
            (runtime != null && runtime !== acpInstances[runtimeId])) throw IOException("RUNTIME_CHANGED")
        if (profile.isLocalOpenCode || profile.id == AgyProtocol.ID) registry.requireSelectable(profile)
        val threadId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis() / 1000L
        // Allocate the remote session with the first real turn's tool descriptor.
        registry.saveThreadMeta(threadId, runtimeId, "")
        val thread = JSONObject()
            .put("id", threadId)
            .put("name", "")
            .put("preview", "")
            .put("createdAt", now)
            .put("updatedAt", now)
            .put("status", JSONObject().put("type", "idle"))
            .put("runtimeId", runtimeId)
            .put("turns", JSONArray())
        AgentViews.save(thread)
        return JSONObject().put("thread", AgentViews.snapshot(threadId) ?: thread)
    }

    @JvmStatic
    fun hasAcpHistory(): Boolean = registry.savedAcpThreads().isNotEmpty()

    /** Refuses a conversation that is archived, deleted or on its way there: it can be read at most, not run or pinned. */
    @JvmStatic
    @Throws(IOException::class)
    fun requireAvailableAcpThread(id: String) {
        if (!registry.available(id) || SessionRemovalRuntime.pending(id)) throw IOException("THREAD_UNAVAILABLE")
    }

    @JvmStatic
    fun restoreAcpThreads() {
        for (id in registry.savedAcpThreads()) {
            if (!SessionRemovalRuntime.pending(id) && !AgentViews.threads.containsKey(id)) {
                try { AgentViews.restoreAcp(id) }
                catch (_: Exception) { System.err.println("Ignoring unreadable ACP thread projection") }
            }
        }
    }

    @JvmStatic
    fun acpRemovalState(id: String): SessionRemovals.State = registry.removalState(id)

    /** The archived threads of the other runtimes, as they were last saved. */
    @JvmStatic
    fun archivedAcpThreads(): List<JSONObject> = registry.savedAcpThreads(archived = true).mapNotNull(AgentViews::existing)

    /** A conversation as it was last saved, archived or not. */
    @JvmStatic
    fun readAcpThread(id: String): JSONObject {
        if (registry.removalState(id) == SessionRemovals.State.ABSENT || SessionRemovalRuntime.pending(id)) throw IOException("THREAD_UNAVAILABLE")
        return AgentViews.restoreAcp(id) ?: throw IOException("THREAD_UNAVAILABLE")
    }

    @JvmStatic
    fun readyForThread(id: String): Boolean =
        isAnyRuntimeReady() || (!isCodexThread(id) && registry.profile(threadRuntimeId(id))?.let(registry::isInstalled) == true)

    @JvmStatic
    @Throws(Exception::class)
    fun runAcpTask(directory: File, request: JSONObject) {
        // Fail fast before any session work; bind() repeats the same check when it writes.
        ActiveAcpTurn.requireUnbound(directory, request)
        val requestedThread = request.optString("conversationId")
        val runtimeId = if (requestedThread.isNotEmpty()) registry.threadRuntimeId(requestedThread) else registry.activeRuntimeId()
        usingRuntime(runtimeId) {
            if (requestedThread.isEmpty() && registry.activeRuntimeId() != runtimeId) throw IOException("RUNTIME_CHANGED")
            runReserved(directory, request, requestedThread, runtimeId)
        }
    }

    internal fun runReserved(directory: File, request: JSONObject, requestedThread: String, runtimeId: String) {
        if (requestedThread.isEmpty()) {
            val runtime = startedRuntime(directory, request, runtimeId) ?: return
            val created = createAcpThread().getJSONObject("thread").getString("id")
            running(created) { runIn(directory, request, created, runtimeId, runtime) }
        } else running(requestedThread) {
            requireAvailableAcpThread(requestedThread)
            val runtime = startedRuntime(directory, request, runtimeId) ?: return@running
            readAcpThread(requestedThread)
            runIn(directory, request, requestedThread, runtimeId, runtime)
        }
    }

    /** Counts as work in [thread] from before its runtime starts, so that an archive which needs it idle sees it. */
    private fun running(thread: String, work: () -> Unit) {
        NativeBridge.admissions.begin(thread)
        try { work() } finally { NativeBridge.admissions.end(thread) }
    }

    private fun startedRuntime(directory: File, request: JSONObject, runtimeId: String): AcpAgentRuntime? = try {
        acquireAcp(runtimeId)
    } catch (error: IOException) {
        val failure = RuntimeStartFailure.fromCode(error.message) ?: throw error
        finish(directory, request, "failed", failure.message)
        null
    }

    private fun runIn(directory: File, request: JSONObject, threadId: String, runtimeId: String, runtime: AcpAgentRuntime) {
        var remoteSessionId = registry.threadRemoteSessionId(threadId)
        val turnId = UUID.randomUUID().toString()
        val mode = AcpPrompt.permissionMode(request)
        val prompt = try {
            AcpPrompt.compose(TaskBroker.ROOT, directory, threadId, request, runtime.capabilities.imageAttachments)
        } catch (e: IOException) {
            val message = when (e.message) {
                AcpPrompt.IMAGE_ERROR, AcpPrompt.FILE_ERROR, AcpPrompt.SIZE_ERROR -> e.message!!
                else -> "Attachment unavailable. Remove it or select it again before sending."
            }
            finish(directory, request, "failed", message)
            return
        }
        if (CodexAppServer.cancelledBeforeTurn(directory, request)) return
        NativeBridge.setPhonePermission(threadId, mode)
        mcpBridge.ensureStarted()
        val attachment = try {
            attach(runtime, mcpBridge, threadId, turnId, remoteSessionId) {
                registry.saveThreadMeta(threadId, runtimeId, it)
            }
        } catch (error: IOException) {
            if (runtimeId == AgyProtocol.ID && finishAgyFailure(directory, request, error)) return
            if (remoteSessionId.isEmpty()) throw error
            val message = if (error.message == "SESSION_LOAD_UNSUPPORTED")
                "This runtime cannot restore a saved conversation. Start a new chat."
            else "The runtime could not resume this conversation. Retry or start a new chat."
            finish(directory, request, "failed", message)
            return
        }
        remoteSessionId = attachment.session
        if (runtimeId != AgyProtocol.ID && request.optString("modelPreference") == "economy" && !request.has("model") && runtime.capabilities.modelSelection) {
            // Automatic reminders run on the runtime's cheaper model when its catalog has one.
            runCatching { FeedTurns.economyModel(runtime.listModels())?.let { runtime.setModel(remoteSessionId, it) } }
        }
        try {
            if (CodexAppServer.cancelledBeforeTurn(directory, request)) return
            val active = ActiveAcpTurn(directory, runtimeId, threadId, remoteSessionId, turnId)
            val model = if (runtimeId == AgyProtocol.ID) runtime.agyCatalog.current else null
            active.bind(request, if (runtime.managedSlot != null) updates.version(runtimeId) else runtime.runtimeVersion, model)
            activeAcpTurn = active
            // A removal submitted since then stops the turn it finds ([stopAcpTurn]); one from before finds none.
            requireAvailableAcpThread(threadId)
            NativeBridge.imagesSubmitted(threadId, turnId, prompt.pictures)
            TaskBroker.state(directory, request, "running", "Taku is working. You can continue using your phone.")
            val reply = try {
                runtime.runPrompt(threadId, remoteSessionId, turnId, prompt, mode)
            } catch (failure: IOException) {
                if (runtimeId == AgyProtocol.ID && finishAgyFailure(directory, request, failure)) return
                if (failure.cause !is java.util.concurrent.TimeoutException) throw failure
                finish(directory, request, "failed", "Execution timed out. Check the results of any actions.")
                return
            }
            TaskBroker.write(File(directory, "result.txt"), reply.text)
            if (reply.outcome.task == "completed") runtime.managedSlot?.let { stable(runtimeId, it) }
            finish(directory, request, reply.outcome.task, reply.outcome.message)
        } finally {
            activeAcpTurn = null
            releaseAttachment(runtime, mcpBridge, attachment.binding)
            PhoneNativeTools.actionTurnEnded(threadId, turnId)
            PhoneGestures.endTurn(threadId, turnId)
        }
    }

    private fun finishAgyFailure(directory: File, request: JSONObject, error: IOException): Boolean {
        val failure = RuntimeStartFailure.fromCode(error.message) ?: return false
        if (failure == RuntimeStartFailure.AGY_SIGN_IN_REQUIRED) agyAccount.expired()
        finish(directory, request, "failed", failure.message)
        return true
    }

    private fun finish(directory: File, request: JSONObject, state: String, message: String) {
        TaskBroker.state(directory, request, state, message)
        CodexAppServer.writePanelCompletion(directory, request, state)
        TaskBroker.finish(directory, state)
    }

    /** Stops the turn [thread] is running, if any. Fails while that one has yet to reach its runtime; it can be stopped a moment later. */
    @JvmStatic
    @Throws(IOException::class)
    fun stopAcpTurn(thread: String) {
        val active = activeAcpTurn?.takeIf { it.threadId == thread } ?: return
        try {
            controlAcpTurn("turn/interrupt", JSONObject().put("threadId", thread).put("turnId", active.turnId))
        } catch (error: IOException) {
            if (error.message != "TURN_CHANGED" || activeAcpTurn === active) throw error
        }
    }

    @JvmStatic
    fun controlAcpTurn(method: String, params: JSONObject): JSONObject {
        val active = activeAcpTurn ?: throw IOException("TURN_CHANGED")
        val interrupt = method == "turn/interrupt"
        val turnId = params.optString(if (interrupt) "turnId" else "expectedTurnId")
        val thread = params.optString("threadId")
        if (active.threadId != thread || active.turnId != turnId) throw IOException("TURN_CHANGED")
        val runtime = acpInstances[active.runtimeId] ?: throw IOException("RUNTIME_UNAVAILABLE")
        if (interrupt) {
            NativeBridge.stopPhoneTurn(thread, turnId)
            runtime.cancel(thread, active.remoteSessionId, turnId)
            return JSONObject()
        }
        val blocks = AcpPrompt.encode(TaskBroker.ROOT, params, runtime.capabilities.imageAttachments)
        return runtime.steer(thread, active.remoteSessionId, turnId, blocks)
    }

    internal fun attach(runtime: AcpAgentRuntime, bridge: TakuMcpBridge, thread: String, turn: String,
                        saved: String, persist: (String) -> Unit): AcpAgentRuntime.Attachment {
        if (!runtime.isReady) throw IOException("RUNTIME_UNAVAILABLE")
        val current = runtime.attached[thread]
        if (current != null && current.session == saved) {
            bridge.activate(current.binding, thread, turn, runtime.runtimeId)
            return current
        }
        if (saved.isNotEmpty() && !runtime.canLoad) throw IOException("SESSION_LOAD_UNSUPPORTED")
        val binding = bridge.mintToken(thread, turn, runtime.runtimeId)
        try {
            val descriptor = bridge.serverDescriptor(binding)
            val cwd = if (runtime.usesHost) "/data/user/0/org.taku.acphost/no_backup/${runtime.runtimeId}/work"
                else "/data/local/agentos/work"
            val session = if (saved.isEmpty()) {
                runtime.createSession(thread, cwd, descriptor).also(persist)
            } else {
                runtime.loadSession(thread, saved, cwd, descriptor)
                saved
            }
            if (runtime.runtimeId == AgyProtocol.ID) {
                if (!bridge.awaitTools(binding)) throw IOException("AGY_MCP_UNSUPPORTED")
                val selected = registry.accountStatus(AgyProtocol.ID).getString("directModel")
                runtime.setModel(session, selected)
            }
            return AcpAgentRuntime.Attachment(session, binding).also { runtime.attached[thread] = it }
        } catch (error: Exception) {
            releaseAttachment(runtime, bridge, binding)
            throw error
        }
    }

    internal fun releaseAttachment(runtime: AcpAgentRuntime, bridge: TakuMcpBridge, binding: String) {
        bridge.revokeToken(binding)
        // Bundled OpenCode shares one named MCP server across sessions. Its ACP updates carry
        // a session ID but no turn ID. A new connection per turn keeps late events
        // and prior tool grants out of the next prompt, even in the same chat.
        // acquireAcp replaces the closed instance and attach restores the saved session.
        if (runtime.closeAfterTurn) runtime.close()
    }

    /** Query the live, selected destination. No catalog request or notification data is sent. */
    @JvmStatic
    fun decisionRoute(probe: Boolean): JSONObject = decisionRoute(probe, wait = false)

    @JvmStatic
    fun awaitDecisionRoute(): JSONObject = decisionRoute(probe = true, wait = true)

    private fun decisionRoute(probe: Boolean, wait: Boolean): JSONObject {
        val id = registry.activeRuntimeId()
        val route = JSONObject().put("runtime", id)
        val ai = SystemAi.config()
        try { AiPolicy.allowed(ai, "memory") }
        catch (_: SecurityException) { return route.put("state", "ai_paused") }
        val revision = registry.decisionRevision()
        val version = "$id/$revision"
        // The projection changes when the provider behind an unchanged Magpie group
        // is edited. Only its local revision is included in the consent record.
        fun magpieVersion() = "$version/" + ai.getLong("revision") + "/" + MagpieSettings.FILE.lastModified()
        if (id == RuntimeRegistry.CODEX_ID) {
            val settings = ModelConnection.settings()
            val mode = settings.getString("mode")
            val account = JSONObject(AgentAccount.snapshot())
            if (!account.optBoolean("connected") || (mode == "magpie") != (account.optString("kind") == "magpie"))
                return route.put("state", "model_unavailable")
            route.put("provider", mode).put("model", settings.optString("model"))
                .put("routeVersion", listOf(if (mode == "magpie") magpieVersion() else version,
                    mode, settings.optString("decisionRevision"),
                    settings.optString("model"), account.optString("kind")).joinToString("/"))
        } else {
            val profile = registry.profile(id) ?: return route.put("state", "model_unavailable")
            if (!registry.isInstalled(profile)) return route.put("state", "model_unavailable")
            val state = acpInstances.decisionState(profile, revision, probe, wait)
            if (state != "ready") return route.put("state", state)
            val magpie = profile.useMagpie || registry.accountStatus(id).optString("connectionMode") == "magpie"
            route.put("provider", profile.name).put("routeVersion", if (magpie) magpieVersion() else version)
        }
        if (id != registry.activeRuntimeId() || revision != registry.decisionRevision())
            return route.put("state", "runtime_changed")
        return route.put("state", "ready")
    }

    internal fun decisionDirectory(id: String, hosted: Boolean): File {
        // Only the Host UID can provision its private workspace.
        if (hosted) return File("/data/user/0/org.taku.acphost/no_backup/$id/work/personal-decisions")
        val directory = File(TaskBroker.ROOT, "personal-decisions")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("WORK_DIRECTORY_UNAVAILABLE")
        return directory
    }

    /** A personal decision has no chat identity, persisted thread, active turn or MCP binding. */
    @JvmStatic
    fun invitation(id: String, input: java.util.concurrent.Callable<String>): JSONObject {
        if (id != registry.activeRuntimeId() || id == RuntimeRegistry.CODEX_ID) throw InvitationDecision.RuntimeChanged()
        val runtime = acquireAcp(id)
        return runtime.invitation(decisionDirectory(id, runtime.usesHost).absolutePath, input)
    }

    private fun acquireAcp(runtimeId: String): AcpAgentRuntime {
        val profile = registry.profile(runtimeId) ?: throw IOException("RUNTIME_NOT_FOUND")
        if (!registry.isInstalled(profile)) throw IOException(missingRuntimeCode(profile))
        if (runtimeId == AgyProtocol.ID) registry.requireSelectable(profile)
        val before = if (updatable(profile)) runtimeSlot(runtimeId) else null
        return try {
            acpInstances.acquire(profile)
        } catch (error: Exception) {
            // Only retry a failed startup after a rollback. Never replay user work.
            if (before == null || before == runtimeSlot(runtimeId) || registry.profile(runtimeId) != profile) throw error
            acpInstances.acquire(profile)
        }
    }

    private fun newAcp(profile: RuntimeProfile) = AcpAgentRuntime(
        profile = profile,
        serviceControls = {
            activeAcpTurn?.pollCancellation { thread, turn ->
                controlAcpTurn("turn/interrupt", JSONObject().put("threadId", thread).put("turnId", turn))
            }
            TaskBroker.controls()
        },
        token = registry.readToken(profile.id),
        events = RuntimeEvents { event ->
            try { AgentViews.event(event) }
            finally { NativeBridge.event(event) }
        },
        permissionHandler = { thread, turn, params, _ ->
            NativeBridge.acpPermission(thread, turn, params)
        },
        accountEnv = buildAccountEnv(profile),
    )

    @Synchronized
    private fun closeInstance(id: String) {
        if (reservedRuntime == id) {
            refreshAfterTurn = true
            return
        }
        acpInstances.remove(id)
    }

    private fun startSubscriptionLogin(id: String, methodId: String): JSONObject {
        val profile = registry.profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        if (id == AgyProtocol.ID) {
            if (methodId.startsWith("plan:")) return agyAccount.begin(profile, methodId)
            val kind = when (methodId) {
                "", "oauth-personal" -> "login"
                "refresh" -> "status"
                else -> throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
            }
            closeInstance(id)
            return agyAccount.begin(profile, kind)
        }
        if (profile.isLocalOpenCode) {
            if (!registry.isInstalled(profile)) throw IOException("RUNTIME_NOT_INSTALLED")
            closeInstance(id)
            return openCodeAccount.login(profile)
        }
        if (!RuntimeRegistry.supportsSubscription(id)) throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
        if (id == RuntimeRegistry.CODEX_ID) {
            if (ModelConnection.local()) {
                ModelConnection.control(JSONObject().put("action", "select").put("mode", "openai").put("model", ""))
            }
            CodexAppServer.login("chatgptDeviceCode")
            return resolveAccountStatus(profile)
        }
        if (id == RuntimeRegistry.CLAUDE_ID) {
            return startClaudeSubscriptionLogin()
        }
        if (!registry.isInstalled(profile)) throw IOException("RUNTIME_NOT_INSTALLED")
        val runtime = acquireAcp(id)
        val chosenMethod = methodId.ifEmpty {
            val methods = runtime.authMethods()
            if (methods.length() > 0) methods.getJSONObject(0).optString("id", "oauth") else "oauth"
        }
        val res = runtime.authenticate(chosenMethod)
        val phase = when {
            res.optBoolean("authenticated", false) -> "connected"
            res.optString("url").isNotEmpty() || res.optString("code").isNotEmpty() -> "pending"
            else -> "pending"
        }
        return registry.updateSubscriptionState(
            id = id,
            phase = phase,
            plan = res.optString("plan"),
            code = res.optString("code"),
            url = res.optString("url"),
        )
    }

    /**
     * Why the selected runtime cannot start: its download is not installed (Install, or Repair after
     * an update changed its pins) or the runtime host did not answer (retry). Either way the task
     * fails here and the selection is kept; switching to Codex is the user's choice.
     */
    private fun missingRuntimeCode(profile: RuntimeProfile): String {
        if (!RuntimeHostClient.manages(profile)) return "RUNTIME_NOT_INSTALLED"
        return when (RuntimeHostClient.status(profile.id).optString("state")) {
            "unavailable" -> "RUNTIME_UNAVAILABLE"
            else -> "RUNTIME_NOT_INSTALLED"
        }
    }

    private fun resolveClaudeCli(): File? {
        if (RuntimeHostClient.enabled) {
            return File("/system_ext/bin/claude").takeIf {
                RuntimeHostClient.installed(RuntimeRegistry.CLAUDE_ID) && it.canExecute()
            }
        }
        val candidates = listOf(
            File("/data/local/agentos/bin/claude"),
            File("/system_ext/bin/claude"),
        )
        return candidates.firstOrNull { it.isFile && it.canExecute() }
    }

    private fun stopClaudeLoginProcess() {
        synchronized(claudeLoginLock) {
            claudeLoginCancelled = true
            claudeLoginProcess?.let { proc ->
                runCatching { proc.destroyForcibly() }
            }
            claudeLoginProcess = null
        }
    }

    private fun claudeAuth(cli: File, action: String): String {
        val process = if (RuntimeHostClient.enabled) RuntimeHostClient.start("claude", action)
            else ProcessBuilder(cli.path, "auth", action).also { if (cli.path == "/system_ext/bin/claude") bindUpdate("claude", it) }.start()
        try {
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw IOException("RUNTIME_UNAVAILABLE")
            return process.inputStream.bufferedReader().use { it.readText() }
        } finally {
            process.destroy()
        }
    }

    private fun probeClaudeAuthStatus(): JSONObject? {
        val cli = resolveClaudeCli() ?: return null
        return runCatching {
            val raw = claudeAuth(cli, "status").trim()
            if (raw.startsWith("{")) JSONObject(raw) else null
        }.getOrNull()
    }

    private fun startClaudeSubscriptionLogin(): JSONObject {
        val cli = resolveClaudeCli() ?: throw IOException("RUNTIME_NOT_INSTALLED")
        // Already logged in? Sync and return immediately.
        val current = probeClaudeAuthStatus()
        if (current != null && current.optBoolean("loggedIn", false)) {
            val plan = current.optString("subscriptionType", current.optString("plan", "")).ifEmpty { "Pro / Max" }
            return registry.updateSubscriptionState(RuntimeRegistry.CLAUDE_ID, "connected", plan)
        }
        stopClaudeLoginProcess()
        val pb = ProcessBuilder(cli.path, "auth", "login", "--claudeai")
        pb.redirectErrorStream(true)
        pb.environment()["BROWSER"] = "true"
        pb.environment()["CI"] = ""
        val proc = if (RuntimeHostClient.enabled) RuntimeHostClient.start("claude", "login") else pb.also { if (cli.path == "/system_ext/bin/claude") bindUpdate("claude", it) }.start()
        synchronized(claudeLoginLock) {
            claudeLoginCancelled = false
            claudeLoginProcess = proc
        }

        val urlRef = AtomicReference("")
        val urlLatch = CountDownLatch(1)
        val urlRegex = Regex("https://(?:claude\\.ai|console\\.anthropic\\.com)/[^\\s\"'<>]+")

        Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    val buf = StringBuilder()
                    val chunk = CharArray(512)
                    while (true) {
                        val n = reader.read(chunk)
                        if (n < 0) break
                        buf.append(chunk, 0, n)
                        if (urlRef.get().isEmpty()) {
                            val match = urlRegex.find(buf)
                            if (match != null) {
                                urlRef.set(match.value.trimEnd('.', ',', ')'))
                                urlLatch.countDown()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                urlLatch.countDown()
            }
            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            val wasCancelled = synchronized(claudeLoginLock) {
                if (claudeLoginProcess === proc) claudeLoginProcess = null
                claudeLoginCancelled
            }
            if (!wasCancelled) {
                val status = probeClaudeAuthStatus()
                if (exitCode == 0 || status?.optBoolean("loggedIn", false) == true) {
                    val plan = status?.optString("subscriptionType", status.optString("plan", ""))
                        ?.takeIf { it.isNotEmpty() } ?: "Pro / Max"
                    runCatching { registry.updateSubscriptionState(RuntimeRegistry.CLAUDE_ID, "connected", plan) }
                    closeInstance(RuntimeRegistry.CLAUDE_ID)
                } else {
                    runCatching { registry.updateSubscriptionState(RuntimeRegistry.CLAUDE_ID, "failed") }
                }
            }
        }, "claude-oauth-login").apply {
            isDaemon = true
            start()
        }

        urlLatch.await(10, TimeUnit.SECONDS)
        val url = urlRef.get()
        if (url.isEmpty()) {
            stopClaudeLoginProcess()
            val after = probeClaudeAuthStatus()
            if (after != null && after.optBoolean("loggedIn", false)) {
                val plan = after.optString("subscriptionType", "").ifEmpty { "Pro / Max" }
                return registry.updateSubscriptionState(RuntimeRegistry.CLAUDE_ID, "connected", plan)
            }
            throw IOException("ACCOUNT_LOGIN_FAILED")
        }
        return registry.updateSubscriptionState(
            id = RuntimeRegistry.CLAUDE_ID,
            phase = "pending",
            plan = "",
            code = "",
            url = url,
        )
    }

    private fun submitClaudeAuthCode(code: String): JSONObject {
        val proc = synchronized(claudeLoginLock) { claudeLoginProcess }
            ?: throw IOException("ACCOUNT_LOGIN_FAILED")
        if (!proc.isAlive) throw IOException("ACCOUNT_LOGIN_FAILED")
        try {
            proc.outputStream.write((code.trim() + "\n").toByteArray(StandardCharsets.UTF_8))
            proc.outputStream.flush()
        } catch (_: Exception) {
            throw IOException("ACCOUNT_LOGIN_FAILED")
        }
        val exited = runCatching { proc.waitFor(12, TimeUnit.SECONDS) }.getOrDefault(false)
        val status = probeClaudeAuthStatus()
        if (status?.optBoolean("loggedIn", false) == true) {
            val plan = status.optString("subscriptionType", "").ifEmpty { "Pro / Max" }
            closeInstance(RuntimeRegistry.CLAUDE_ID)
            return registry.updateSubscriptionState(RuntimeRegistry.CLAUDE_ID, "connected", plan)
        }
        if (exited && proc.exitValue() != 0) {
            return registry.updateSubscriptionState(RuntimeRegistry.CLAUDE_ID, "failed")
        }
        return registry.updateSubscriptionState(RuntimeRegistry.CLAUDE_ID, "verifying")
    }

    private fun cancelSubscriptionLogin(id: String): JSONObject {
        val profile = registry.profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        if (id == AgyProtocol.ID) return agyAccount.cancel()
        if (profile.isLocalOpenCode) {
            openCodeAccount.cancel(id)
            return registry.accountStatus(id)
        }
        if (!RuntimeRegistry.supportsSubscription(id)) throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
        if (id == RuntimeRegistry.CODEX_ID) {
            val loginId = AgentAccount.loginId()
            if (loginId.isNotEmpty()) {
                runCatching { CodexAppServer.shared().call("account/login/cancel", JSONObject().put("loginId", loginId)) }
            }
            AgentAccount.cancelled()
            return resolveAccountStatus(profile)
        }
        if (id == RuntimeRegistry.CLAUDE_ID) {
            stopClaudeLoginProcess()
        }
        return registry.updateSubscriptionState(id, "idle")
    }

    private fun resolveAccountStatus(profile: RuntimeProfile): JSONObject {
        if (profile.id == AgyProtocol.ID) return agyAccount.status()
        if (profile.isLocalOpenCode) return openCodeAccount.status(profile.id)
        if (profile.id != RuntimeRegistry.CODEX_ID) {
            return registry.accountStatus(profile.id)
        }
        val conn = runCatching { ModelConnection.settings() }.getOrDefault(JSONObject())
        val isMagpie = conn.optString("mode") == "magpie"
        val magpieModel = if (isMagpie) conn.optString("model") else ""
        val accountView = runCatching { JSONObject(AgentAccount.snapshot()) }.getOrDefault(JSONObject())
        val rawKind = accountView.optString("kind")
        val connected = accountView.optBoolean("connected", false) && rawKind != "magpie"
        val rawPhase = accountView.optString("phase", if (connected) "connected" else "idle")
        val phase = if (rawKind == "magpie") "idle" else rawPhase
        val plan = if (rawKind == "magpie") "" else accountView.optString("plan")
        val code = if (phase == "pending") accountView.optString("code") else ""
        val url = if (phase == "pending") accountView.optString("url") else ""
        return JSONObject()
            .put("id", RuntimeRegistry.CODEX_ID)
            .put("provider", "openai")
            .put("connectionMode", if (isMagpie) "magpie" else "direct")
            .put("authMode", if (isMagpie) "magpie" else if (connected) "subscription" else "none")
            .put("authKind", if (isMagpie) "none" else "subscription")
            .put("configured", isMagpie || connected)
            .put("magpieModel", magpieModel)
            .put("keyMasked", "")
            .put("baseUrl", "")
            .put("supportsSubscription", true)
            .put("subscriptionLabel", "ChatGPT subscription")
            .put(
                "subscription",
                JSONObject()
                    .put("supported", true)
                    .put("connected", connected)
                    .put("phase", phase)
                    .put("plan", plan)
                    .put("code", code)
                    .put("url", url),
            )
            .put("updatedAt", 0L)
    }

    internal fun buildAccountEnv(profile: RuntimeProfile, registry: RuntimeRegistry = this.registry): Map<String, String> {
        if (profile.id == AgyProtocol.ID) return emptyMap()
        val hosted = registry.managed(profile)
        val status = if (profile.isLocalOpenCode || hosted) registry.accountStatus(profile.id)
            else runCatching { registry.accountStatus(profile.id) }.getOrNull() ?: return emptyMap()
        if (profile.isLocalOpenCode && !status.optBoolean("configured")) throw IOException("INVALID_CREDENTIAL")
        val connMode = status.optString("connectionMode", "direct")
        val authKind = status.optString("authKind", "none")
        val magpieModel = status.optString("magpieModel")
        if (profile.isLocalOpenCode) {
            if (connMode == "direct") {
                if (authKind == "subscription") return mapOf("TAKU_OC_ROUTE" to "subscription", "OPENAI_MODEL" to status.getString("goModel"))
                val key = registry.readApiKey(profile.id)
                if (authKind != "api_key" || key.isBlank()) throw IOException("INVALID_CREDENTIAL")
                return mapOf("TAKU_OC_ROUTE" to "api_key", "OPENAI_API_KEY" to key,
                    "OPENAI_BASE_URL" to status.optString("baseUrl"), "OPENAI_MODEL" to status.getString("directModel"))
            }
            // The host gets only the revocable Responses token on this route.
            if (profile.builtIn) return mapOf("TAKU_OC_ROUTE" to "magpie", "OPENAI_MODEL" to magpieModel)
        }
        val baseUrl = status.optString("baseUrl")
        val env = LinkedHashMap<String, String>()
        if (connMode == "magpie" && hosted) {
            // Do not read or export the gateway key for a downloaded runtime.
            return mapOf(AcpAgentRuntime.MESSAGES_MODEL to magpieModel.ifBlank { "group/route-assistant" })
        }
        if (profile.isLocalOpenCode) env["TAKU_OC_ROUTE"] = "magpie"
        when {
            connMode == "magpie" -> {
                val gwKeyFile = File(ModelConnection.ROOT, "gateway.key")
                if (gwKeyFile.isFile) {
                    val gwKey = gwKeyFile.readText(Charsets.UTF_8).trim()
                    if (gwKey.isNotEmpty()) {
                        env["OPENAI_BASE_URL"] = "http://127.0.0.1:3425/v1"
                        env["OPENAI_API_KEY"] = gwKey
                        env["ANTHROPIC_BASE_URL"] = "http://127.0.0.1:3425"
                        env["ANTHROPIC_API_KEY"] = gwKey
                        env["DEEPSEEK_BASE_URL"] = "http://127.0.0.1:3425/v1"
                        env["DEEPSEEK_API_KEY"] = gwKey
                    }
                }
                if (magpieModel.isNotEmpty()) {
                    env["ANTHROPIC_MODEL"] = magpieModel
                    env["OPENAI_MODEL"] = magpieModel
                    env["DEEPSEEK_MODEL"] = magpieModel
                }
            }
            connMode == "direct" && authKind == "api_key" -> {
                val key = registry.readApiKey(profile.id)
                if (key.isNotEmpty()) {
                    when (profile.id) {
                        RuntimeRegistry.CLAUDE_ID -> {
                            env["ANTHROPIC_API_KEY"] = key
                            if (baseUrl.isNotEmpty()) env["ANTHROPIC_BASE_URL"] = baseUrl
                        }
                        RuntimeRegistry.DSH_ID -> {
                            env["DEEPSEEK_API_KEY"] = key
                            env["OPENAI_API_KEY"] = key
                            if (baseUrl.isNotEmpty()) {
                                env["DEEPSEEK_BASE_URL"] = baseUrl
                                env["OPENAI_BASE_URL"] = baseUrl
                            }
                        }
                        else -> {
                            env["TAKU_RUNTIME_API_KEY"] = key
                            env["OPENAI_API_KEY"] = key
                            if (baseUrl.isNotEmpty()) env["OPENAI_BASE_URL"] = baseUrl
                        }
                    }
                }
            }
        }
        return env
    }

    private fun describeProfile(profile: RuntimeProfile): JSONObject {
        val download = if (RuntimeHostClient.manages(profile)) RuntimeHostClient.status(profile.id) else null
        val installed = if (download == null) registry.isInstalled(profile)
            else download.optString("state") == "installed" && File(profile.command).canExecute()
        val running: Boolean
        val ready: Boolean
        val version: String
        val caps: RuntimeCapabilities
        val authMethods: JSONArray
        if (profile.id == RuntimeRegistry.CODEX_ID) {
            running = CodexAppServer.shared != null
            ready = running
            version = if (installed) codexVersion() else ""
            caps = RuntimeCapabilities.CODEX
            authMethods = JSONArray()
        } else {
            val inst = acpInstances[profile.id]
            running = inst != null && inst.isReady
            ready = running
            version = if (!installed) "" else if (updatable(profile)) updates.version(profile.id).ifEmpty {
                inst?.runtimeVersion.orEmpty()
            } else inst?.runtimeVersion.orEmpty()
            caps = inst?.capabilities ?: RuntimeCapabilities(magpieCompatible = profile.id != AgyProtocol.ID, supportsSubscription = profile.isLocalOpenCode || RuntimeRegistry.supportsSubscription(profile.id))
            authMethods = if (profile.id == AgyProtocol.ID) AgyProtocol.authMethods() else inst?.authMethods() ?: JSONArray()
        }
        return profile.toJson()
            .put("installed", installed)
            .put("download", download)
            .put("running", running)
            .put("ready", ready)
            .put("version", version)
            .put("adapterVersion", acpInstances[profile.id]?.runtimeVersion)
            .put("update", if (updatable(profile)) updates.status(profile.id) else null)
            .put("hasToken", registry.hasToken(profile.id))
            .put("capabilities", caps.toJson())
            .put("account", resolveAccountStatus(profile))
            .put("authMethods", authMethods)
    }
}
