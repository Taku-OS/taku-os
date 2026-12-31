package org.agentos.lab

import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Shortcut Engine and Action Recorder coordinator.
 *
 * Owns definition validation, revisions, recording drafts, selection token lifetimes, step
 * deadlines, transactional run receipts, cancellation, idempotency, and model-tool execution.
 * Both Action Recorder and on-device Agents invoke the exact same methods here.
 */
internal class ShortcutEngine(
    val store: ShortcutStore,
    private val env: Environment,
) {
    companion object {
        const val RUN_DEADLINE_MS = 45_000L
        /** The Sidekick Translate quick action waits this long for System AI. */
        const val SIDEKICK_TRANSLATE_TIMEOUT_MS = 20_000
        const val OBSERVATION_LIMIT_MS = 5_000L
        const val SELECTION_TOKEN_TTL_MS = 15_000L
        const val RECORDING_IDLE_MS = 10L * 60L * 1000L
        const val DEFAULT_STEP_TIMEOUT_MS = 5_000

        private val VALID_ERROR_CODES = setOf(
            "INVALID_ARGUMENT", "PERMISSION_DENIED", "USER_LOCKED", "USER_UNAVAILABLE",
            "SHORTCUT_NOT_FOUND", "RUN_NOT_FOUND", "DRAFT_NOT_FOUND", "RECORDING_NOT_FOUND",
            "REVISION_CHANGED", "REQUEST_ID_CONFLICT", "RECORDING_ACTIVE", "RECORDING_BUSY",
            "APP_NOT_ALLOWED", "BACKGROUND_WORK_DISABLED", "APP_IN_USE", "SCREEN_LIMIT_REACHED",
            "APP_NOT_OPENED_ON_SCREEN", "OPEN_LANDED_ON_MAIN", "APP_NOT_INSTALLED",
            "APP_DISABLED", "APP_SUSPENDED", "APP_NOT_LAUNCHABLE", "APP_LAUNCH_FAILED",
            "SCREEN_CHANGED", "SCREEN_AGENT_PAUSED", "TURN_NOT_ACTIVE", "SCREEN_INPUT_BUSY",
            "APPS_NOT_REQUESTED", "UNHELD_APP_ON_TOP",
            "TARGET_NOT_FOUND", "TARGET_AMBIGUOUS", "TARGET_STALE", "SNAPSHOT_INCOMPLETE",
            "VALUE_UNAVAILABLE", "SIGN_IN_REQUIRED", "UNEXPECTED_PAGE",
            "UI_INSPECT_PROTECTED", "UI_INSPECT_UNAVAILABLE", "UI_INSPECT_BUSY", "UI_INSPECT_TIMEOUT",
            "ACTION_NOT_SUPPORTED", "ACTION_REJECTED", "ACTION_OUTCOME_UNKNOWN",
            "RUN_TIMEOUT", "BROKER_RESTARTED",
            "APP_INPUT_CONFIRMATION_REQUIRED", "MODEL_ACCESS_DISABLED",
            "WORKSPACE_LAUNCH_CLEANUP_FAILED", "ANDROID_USER_CHANGED",
            "AI_UNAVAILABLE", "TRIGGER_NOT_FOUND", "CYCLE_DETECTED", "SETTING_NOT_ALLOWED",
            "HTTP_FAILED", "CLIPBOARD_UNAVAILABLE", "STORAGE_FULL", "COMPILE_FAILED",
            "HTTPS_REQUIRED", "HOST_NOT_ALLOWED", "VAULT_UNAVAILABLE", "VAULT_DISABLED",
            "VAULT_ITEM_NOT_FOUND", "VAULT_FIELD_NOT_FOUND", "VAULT_LOCKED", "USER_CONFIRMATION_REQUIRED", "ADDRESS_NOT_ALLOWED",
            "SIDEKICK_CONFIG_UNAVAILABLE", "SIDEKICK_SUGGESTION_EXPIRED", "SIDEKICK_SELECTION_EXPIRED", "NOTEBOOK_UNAVAILABLE",
        )

        private val VAULT_HTTP_PLACEHOLDER = java.util.regex.Pattern.compile(
            "\\{\\{\\s*vault:([a-zA-Z0-9_-]+)\\.([a-zA-Z0-9_]+)\\s*\\}\\}"
        )

        private fun scrubHttpResponse(resp: JSONObject, secrets: List<String>): JSONObject {
            val copy = JSONObject(resp.toString())
            val rawBody = copy.optString("body", "")
            val scrubbedBody = VaultSecretScrubber.scrubWithExplicitSecrets(secrets, rawBody)
            copy.put("body", scrubbedBody)
            copy.remove("json")
            val trimmed = scrubbedBody.trim()
            try {
                when {
                    trimmed.startsWith("{") -> copy.put("json", JSONObject(trimmed))
                    trimmed.startsWith("[") -> copy.put("json", JSONArray(trimmed))
                }
            } catch (_: Exception) {
            }
            return copy
        }

        @JvmStatic
        fun normalizeErrorCode(failure: Throwable?): String {
            var current: Throwable? = failure
            while (current != null) {
                val msg = current.message
                if (msg != null) {
                    val prefix = msg.substringBefore(':').trim()
                    if (prefix in VALID_ERROR_CODES) return prefix
                }
                current = current.cause
            }
            return "UI_INSPECT_UNAVAILABLE"
        }
    }

    data class AppMetadata(
        val label: String,
        val launchComponent: String,
    )

    interface Environment {
        @Throws(IOException::class)
        fun requireOwnerUnlocked(deadlineNanos: Long)

        @Throws(IOException::class)
        fun requireLaunchableApp(packageName: String, normalizedComponent: String): AppMetadata

        fun resolveLaunchablePackage(packageName: String): AppMetadata? = null

        @Throws(Exception::class)
        fun launchStandalone(
            subjectId: String,
            subjectKind: DedicatedScreens.SubjectKind,
            packageName: String,
            normalizedComponent: String,
            label: String,
        ): DedicatedScreens.StandaloneLease

        fun releaseStandalone(
            subjectId: String,
            screenKey: String,
            generation: String,
            allocationId: String,
        ): Boolean

        @Throws(Exception::class)
        fun checkStandaloneLease(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            deadlineNanos: Long,
        )

        @Throws(Exception::class)
        fun <T> withStandaloneInput(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            deadlineNanos: Long,
            block: () -> T,
        ): T

        @Throws(Exception::class)
        fun sendExploreInput(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            input: JSONObject,
            deadlineNanos: Long,
        )

        @Throws(Exception::class)
        fun <T> withTurnShortcut(
            threadId: String,
            turnId: String,
            expectedPackage: String,
            appInput: Boolean,
            deadlineNanos: Long,
            block: (lease: DedicatedScreens.InspectionLease, recheck: () -> Unit) -> T,
        ): T

        fun reconcileAbandonedHost(screenKey: String, generation: String): Boolean

        fun onModelAccessRevoked(shortcutId: String) {}

        // ---- System, Memory, AI, Ambient & Catalog hooks ----

        fun readDeviceEnv(deadlineNanos: Long): JSONObject {
            val nowMs = clockMs()
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = nowMs
            val dow = when (cal.get(java.util.Calendar.DAY_OF_WEEK)) {
                java.util.Calendar.MONDAY -> 1
                java.util.Calendar.TUESDAY -> 2
                java.util.Calendar.WEDNESDAY -> 3
                java.util.Calendar.THURSDAY -> 4
                java.util.Calendar.FRIDAY -> 5
                java.util.Calendar.SATURDAY -> 6
                else -> 7
            }
            val dowName = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")[dow - 1]
            return JSONObject()
                .put("batteryLevel", 100)
                .put("charging", false)
                .put("wifiConnected", true)
                .put("hour", cal.get(java.util.Calendar.HOUR_OF_DAY))
                .put("minute", cal.get(java.util.Calendar.MINUTE))
                .put("dayOfWeek", dowName)
                .put("dayOfWeekNum", dow)
                .put("timestampMs", nowMs)
        }

        fun readSetting(namespace: String, key: String, deadlineNanos: Long): String? = null

        fun writeSetting(namespace: String, key: String, value: String, deadlineNanos: Long): Boolean = false

        fun searchMemory(query: String, limit: Int, deadlineNanos: Long): JSONObject =
            JSONObject().put("count", 0).put("items", JSONArray()).put("summary", "")

        fun runSystemAi(prompt: String, timeoutMs: Int, deadlineNanos: Long): String? = null

        /**
         * One System AI answer for `shortcuts/compileGoal`. Unlike [runSystemAi] (where
         * `aiTransform` has its own fallback), a failure says why: [ShortcutFailure]
         * `AI_UNAVAILABLE` with reason `paused`, `assistant_off`, `no_model`, `busy`, `timeout` or
         * `unavailable`.
         */
        @Throws(IOException::class)
        fun compileWithSystemAi(prompt: String, timeoutMs: Int, deadlineNanos: Long): String =
            answerWithSystemAi(prompt, timeoutMs, deadlineNanos, "compile flows")

        /**
         * One System AI answer on the same consumer and route as [compileWithSystemAi], for any
         * feature that must say why it cannot run (the Sidekick Translate quick action).
         * [purpose] completes the user-facing messages ("… settings to [purpose].").
         */
        @Throws(IOException::class)
        fun answerWithSystemAi(prompt: String, timeoutMs: Int, deadlineNanos: Long, purpose: String): String =
            runSystemAi(prompt, timeoutMs, deadlineNanos)?.takeIf { it.isNotBlank() }
                ?: throw ShortcutFailure("AI_UNAVAILABLE", "unavailable", "System AI is unavailable right now.")

        fun postNotification(title: String, body: String, channel: String, deadlineNanos: Long): Boolean = true

        @Throws(IOException::class)
        fun saveNotebookNote(
            title: String,
            body: String,
            category: String,
            sourcePackage: String,
            sourceLabel: String,
            sourceUrl: String,
            deadlineNanos: Long,
        ): JSONObject = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("title", title)
            .put("description", body)
            .put("category", category.ifEmpty { "Inbox" })
            .put("sourcePackage", sourcePackage)
            .put("sourceLabel", sourceLabel)

        fun readClipboard(deadlineNanos: Long): String = ""

        fun writeClipboard(text: String, deadlineNanos: Long): Boolean = true

        fun sendMediaControl(action: String, deadlineNanos: Long): Boolean = true

        @Throws(IOException::class)
        fun httpFetch(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            deadlineNanos: Long,
        ): JSONObject = throw IOException("HTTP_FAILED")

        @Throws(IOException::class)
        fun httpFetchWithAllowedHosts(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            deadlineNanos: Long,
            allowedRedirectHosts: Set<String>?,
        ): JSONObject = httpFetch(method, url, headers, body, timeoutMs, deadlineNanos)

        @Throws(IOException::class)
        fun resolveVaultHttpSecret(url: String, vaultId: String, field: String): PhoneVault.ResolvedHttpSecret =
            throw IOException("VAULT_UNAVAILABLE")

        fun listLaunchableApps(): List<JSONObject> = emptyList()

        /** Returns `{packageName, screenName}` for the current foreground window on default display, if available. */
        fun resolveForegroundApp(): JSONObject? = null

        /**
         * Resolves rich app-specific context (`{selection?, screenName?, ts?}`) for custom-canvas
         * apps (e.g., Moon+ Reader) whose text does not appear in standard Android accessibility nodes.
         * Implementations must only return highlights strictly newer than [minNoteTsMs] and committed
         * around [eventTsMs] when [eventType] != "manual".
         */
        fun resolveSidekickContext(
            packageName: String,
            eventType: String,
            eventTsMs: Long,
            minNoteTsMs: Long,
        ): JSONObject? = null

        val enableTriggerScheduler: Boolean get() = false

        val uiBackend: AndroidUiAccess.Backend
        val clockMs: () -> Long get() = { System.currentTimeMillis() }
        val nanoTime: () -> Long get() = { System.nanoTime() }
        val pollIntervalMs: Long get() = 150L
        val recordingIdleMs: Long get() = RECORDING_IDLE_MS
        val selectionTokenTtlMs: Long get() = SELECTION_TOKEN_TTL_MS
        val runDeadlineMs: Long get() = RUN_DEADLINE_MS
    }

    data class PreparedModelRun(
        val shortcutId: String,
        val revision: Int,
        val requestId: String,
        val threadId: String,
        val turnId: String,
        val title: String,
        val appId: String,
        val effect: ShortcutDefinition.Effect,
        val definition: ShortcutDefinition,
        val inputs: MutableMap<String, String>,
        val requestDigest: String,
    ) {
        fun clearInputs() {
            inputs.clear()
        }
    }

    private class ActiveRun(
        val runId: String,
        val callerScope: String,
        val shortcutId: String?,
        val threadId: String?,
        val turnId: String?,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var workerThread: Thread? = null,
        @Volatile var lease: DedicatedScreens.StandaloneLease? = null,
        @Volatile var currentStepId: String? = null,
        @Volatile var currentStepLabel: String? = null,
        @Volatile var currentStepIndex: Int = 0,
        @Volatile var totalSteps: Int = 0,
        /** Every package this run opened or controls, including `switchApp` targets. */
        val packages: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    ) {
        fun requestCancel() {
            cancelled.set(true)
            workerThread?.interrupt()
        }
    }

    private data class SelectionTokenEntry(
        val token: String,
        val nodeId: Int,
        val windowId: Int,
        val snapshot: ShortcutMatcher.Snapshot,
        val expiresAtMs: Long,
    )

    private data class StepReplayRecord(
        val digest: String,
        val response: JSONObject,
    )

    private class ActiveRecording(
        val recordingId: String,
        val draftId: String,
        var packageName: String,
        var normalizedComponent: String,
        var title: String,
        val lease: DedicatedScreens.StandaloneLease?,
        val liveMode: Boolean = false,
        var liveWatcher: AndroidUiAccess.LiveWatcher? = null,
        var appBound: Boolean = !liveMode,
        var paused: Boolean = false,
        var lastActivityMs: Long,
        var inspectionEpoch: Long = 0L,
        val tokens: MutableMap<String, SelectionTokenEntry> = LinkedHashMap(),
        val stepRequests: MutableMap<String, StepReplayRecord> = LinkedHashMap(),
        var idleTask: ScheduledFuture<*>? = null,
        var lastStepLabel: String = "",
        var skippedCount: Int = 0,
        var lastSkippedReason: String = "",
        var lastClickKey: String = "",
        var lastClickMs: Long = 0L,
        var lastScrollKey: String = "",
        var lastScrollMs: Long = 0L,
        var lastTextKey: String = "",
        var lastTextMs: Long = 0L,
        var stepSeq: Int = 0,
        var inputSeq: Int = 0,
    ) {
        fun invalidateTokens() {
            inspectionEpoch++
            tokens.clear()
        }
    }

    private val runPool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "shortcut-engine-run").apply { isDaemon = true }
    }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "shortcut-engine-timer").apply { isDaemon = true }
    }
    private val activeRuns = ConcurrentHashMap<String, ActiveRun>()
    private val lastEnvSignalState = ConcurrentHashMap<String, Boolean>()
    @Volatile private var triggerSchedulerFuture: ScheduledFuture<*>? = null
    private val recordingLock = Any()
    private var activeRecording: ActiveRecording? = null
    private val endedRecordings = LinkedHashMap<String, JSONObject>()

    private val sidekick: ShortcutSidekick = ShortcutSidekick(
        stateFile = store.sidekickStateFile,
        listShortcuts = { store.listAllShortcuts() },
        startLiveWatch = { listener -> env.uiBackend.startLiveWatch(listener) },
        readClipboard = {
            runCatching { env.readClipboard(env.nanoTime() + TimeUnit.SECONDS.toNanos(2)) }.getOrDefault("")
        },
        resolveAppLabel = { pkg ->
            env.resolveLaunchablePackage(pkg)?.label
                ?: pkg.substringAfterLast('.').replaceFirstChar { it.uppercaseChar() }
        },
        resolveForegroundApp = { env.resolveForegroundApp() },
        resolveAppContext = { pkg, eventType, eventTsMs, minNoteTsMs ->
            env.resolveSidekickContext(pkg, eventType, eventTsMs, minNoteTsMs)
        },
        awaitExecution = ::awaitSidekickExecution,
        executeShortcut = { record, revision, inputs, confirmedByUser ->
            executeForSidekick(record, revision, inputs, confirmedByUser)
        },
        clockMs = { env.clockMs() },
        saveNote = { text, sourcePackage, sourceLabel, sourceUrl ->
            env.requireOwnerUnlocked(env.nanoTime() + TimeUnit.SECONDS.toNanos(2))
            // Notebook titles the card from the text and files it in its default list.
            env.saveNotebookNote("", text, "", sourcePackage, sourceLabel, sourceUrl, env.nanoTime() + TimeUnit.SECONDS.toNanos(10))
        },
        askSystemAi = { prompt ->
            env.requireOwnerUnlocked(env.nanoTime() + TimeUnit.SECONDS.toNanos(2))
            env.answerWithSystemAi(prompt, SIDEKICK_TRANSLATE_TIMEOUT_MS, env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SIDEKICK_TRANSLATE_TIMEOUT_MS + 2_000L), "translate text")
        },
    )

    /** Performs Broker startup recovery: fails interrupted runs and reconciles abandoned hosts. */
    fun recoverOnStartup() {
        val abandoned = store.recoverOnStartup()
        for (item in abandoned) {
            val cleaned = env.reconcileAbandonedHost(item.screenKey, item.generation)
            if (item.runId != null) {
                store.updateReceipt(item.runId) { current ->
                    current.copy(
                        cleanupState = if (cleaned) ShortcutStore.CLEANUP_RELEASED else ShortcutStore.CLEANUP_FAILED,
                    )
                }
            }
        }
        if (env.enableTriggerScheduler && triggerSchedulerFuture == null) {
            triggerSchedulerFuture = scheduler.scheduleAtFixedRate(
                { evaluateTriggersSafe() },
                30L,
                30L,
                TimeUnit.SECONDS,
            )
        }
        sidekick.initialize()
    }

    /** Called on device lock or Android user change: clears all memory-only outputs and cancels active runs. */
    fun onOwnerUnavailable() {
        store.clearAllCachedOutputs()
        sidekick.onOwnerUnavailable()
        for (run in activeRuns.values) run.requestCancel()
    }

    /** Called when workspace policy blocks packages: evicts cached outputs and cancels affected runs. */
    fun onPackagesBlocked(blockedPackages: Set<String>) {
        sidekick.onPackagesBlocked(blockedPackages)
        if (blockedPackages.isEmpty()) return
        store.evictOutputsForPackages(blockedPackages)
        for (run in activeRuns.values) {
            val receipt = store.getReceipt(run.runId)
            if ((receipt != null && receipt.packageName in blockedPackages) ||
                run.packages.any { it in blockedPackages }
            ) {
                run.requestCancel()
            }
        }
    }

    /** Called when a chat turn ends, is interrupted, or loses its workspace. */
    fun cancelTurnRuns(threadId: String, turnId: String?) {
        for (run in activeRuns.values) {
            if (run.threadId == threadId && (turnId.isNullOrEmpty() || run.turnId == turnId)) {
                run.requestCancel()
            }
        }
    }

    fun shutdown() {
        for (run in activeRuns.values) run.requestCancel()
        synchronized(recordingLock) {
            activeRecording?.liveWatcher?.close()
            activeRecording?.idleTask?.cancel(false)
            activeRecording = null
        }
        sidekick.shutdown()
        scheduler.shutdownNow()
        runPool.shutdownNow()
    }

    // ---- Main Broker command dispatcher ----

    @Throws(IOException::class)
    fun dispatch(method: String, rawArg: String?): JSONObject {
        val input = if (rawArg.isNullOrBlank()) JSONObject() else ShortcutJson.parseObjectStrict(rawArg)
        return dispatch(method, input)
    }

    @Throws(IOException::class)
    fun dispatch(method: String, input: JSONObject): JSONObject {
        env.requireOwnerUnlocked(env.nanoTime() + TimeUnit.SECONDS.toNanos(5))
        return when (method) {
            "shortcuts/list" -> shortcutsList(input)
            "shortcuts/get" -> shortcutsGet(input)
            "shortcuts/save" -> shortcutsSave(input)
            "shortcuts/delete" -> shortcutsDelete(input)
            "shortcuts/run" -> shortcutsRun(input)
            "shortcuts/test" -> shortcutsTest(input)
            "shortcuts/runs" -> shortcutsRuns(input)
            "shortcuts/runStatus" -> shortcutsRunStatus(input)
            "shortcuts/runPreview" -> shortcutsRunPreview(input)
            "shortcuts/cancel" -> shortcutsCancel(input)
            "shortcuts/export" -> shortcutsExport(input)
            "shortcuts/import" -> shortcutsImport(input)
            "shortcuts/templates" -> shortcutsTemplates(input)
            "shortcuts/compileGoal" -> shortcutsCompileGoal(input)
            "shortcuts/applyHeal" -> shortcutsApplyHeal(input)
            "shortcuts/triggers/list" -> triggersList(input)
            "shortcuts/triggers/save" -> triggersSave(input)
            "shortcuts/triggers/delete" -> triggersDelete(input)
            "shortcuts/triggers/toggle" -> triggersToggle(input)
            "shortcuts/triggers/evaluate" -> triggersEvaluate(input)
            "shortcuts/kv/list" -> kvList(input)
            "shortcuts/kv/get" -> kvGet(input)
            "shortcuts/kv/set" -> kvSet(input)
            "shortcuts/kv/delete" -> kvDelete(input)
            "shortcuts/sidekick/config/get" -> sidekick.configuration(input, false)
            "shortcuts/sidekick/config/set" -> sidekick.configuration(input, true)
            "shortcuts/sidekick/show" -> sidekick.show(input)
            "shortcuts/sidekick/dismiss" -> {
                ShortcutJson.requireOnlyKeys(input, setOf("selectionId"))
                sidekick.dismiss(requireUuid(input, "selectionId"))
            }
            "shortcuts/sidekick/capture" -> sidekick.capture(input)
            "shortcuts/sidekick/status" -> sidekickStatus(input)
            "shortcuts/sidekick/setEnabled" -> sidekickSetEnabled(input)
            "shortcuts/sidekick/respond" -> sidekickRespond(input)
            "shortcuts/sidekick/run" -> sidekickRun(input)
            "shortcuts/sidekick/context" -> sidekickContext(input)
            "shortcuts/sidekick/quickAction" -> sidekickQuickAction(input)
            "recordings/start" -> recordingsStart(input)
            "recordings/preview" -> recordingsPreview(input)
            "recordings/inspect" -> recordingsInspect(input)
            "recordings/step" -> recordingsStep(input)
            "recordings/explore" -> recordingsExplore(input)
            "recordings/pause" -> recordingsPause(input)
            "recordings/status" -> recordingsStatus(input)
            "recordings/drafts" -> recordingsDrafts(input)
            "recordings/createDraft" -> recordingsCreateDraft(input)
            "recordings/get" -> recordingsGet(input)
            "recordings/update" -> recordingsUpdate(input)
            "recordings/end" -> recordingsEnd(input)
            "recordings/discard" -> recordingsDiscard(input)
            else -> throw IOException("INVALID_ARGUMENT")
        }
    }

    // ---- shortcuts/* ----

    private fun shortcutsList(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("cursor"))
        val cursor = ShortcutJson.optionalString(input, "cursor")
        val (entries, nextCursor) = store.listShortcuts(cursor, modelAllowedOnly = false)
        val arr = JSONArray()
        for (entry in entries) arr.put(entry.toSummaryJson())
        val res = JSONObject().put("shortcuts", arr)
        if (nextCursor != null) res.put("nextCursor", nextCursor)
        return res
    }

    private fun shortcutsGet(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId"))
        val shortcutId = requireUuid(input, "shortcutId")
        val record = store.getShortcut(shortcutId) ?: throw IOException("SHORTCUT_NOT_FOUND")
        return record.toFullJson()
    }

    private fun shortcutsSave(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(
            input,
            setOf("definition", "draftId", "draftRevision", "shortcutId", "ifRevision", "modelAllowed"),
        )
        val hasDefinition = input.has("definition")
        val hasDraft = input.has("draftId") || input.has("draftRevision")
        if (hasDefinition == hasDraft) throw IOException("INVALID_ARGUMENT")

        val definition = if (hasDefinition) {
            ShortcutDefinition.fromJson(ShortcutJson.requireObject(input, "definition"))
        } else {
            val draftId = requireUuid(input, "draftId")
            val draftRevision = ShortcutJson.requirePositiveInt(input, "draftRevision")
            val draft = store.getDraft(draftId) ?: throw IOException("DRAFT_NOT_FOUND")
            if (draft.draftRevision != draftRevision) throw IOException("REVISION_CHANGED")
            draft.definition
        }

        val shortcutId = if (input.has("shortcutId")) requireUuid(input, "shortcutId") else null
        val ifRevision = if (input.has("ifRevision")) ShortcutJson.requirePositiveInt(input, "ifRevision") else null
        if ((shortcutId == null) != (ifRevision == null)) throw IOException("INVALID_ARGUMENT")
        val modelAllowed = if (input.has("modelAllowed")) ShortcutJson.requireBoolean(input, "modelAllowed") else null

        // Verify all referenced apps (root app + switchApp targets) are installed and launchable before publishing.
        for ((pkg, normComp) in definition.referencedAppIds()) {
            env.requireLaunchableApp(pkg, normComp)
        }

        val (saved, modelRevoked) = store.saveShortcut(shortcutId, ifRevision, definition, modelAllowed)
        if (modelRevoked) {
            revokeModelAccess(saved.shortcutId)
        }
        return saved.toFullJson()
    }

    private fun shortcutsDelete(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId", "ifRevision"))
        val shortcutId = requireUuid(input, "shortcutId")
        val ifRevision = ShortcutJson.requirePositiveInt(input, "ifRevision")
        store.deleteShortcut(shortcutId, ifRevision)
        revokeModelAccess(shortcutId)
        return JSONObject().put("deleted", true).put("shortcutId", shortcutId)
    }

    private fun revokeModelAccess(shortcutId: String) {
        store.evictModelOutputsForShortcut(shortcutId)
        for (run in activeRuns.values) {
            if (run.shortcutId == shortcutId && run.callerScope.startsWith("model:")) {
                run.requestCancel()
            }
        }
        env.onModelAccessRevoked(shortcutId)
    }

    private fun shortcutsRun(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId", "revision", "requestId", "inputs", "confirmAppInput"))
        val shortcutId = requireUuid(input, "shortcutId")
        val revision = ShortcutJson.requirePositiveInt(input, "revision")
        val requestId = requireUuid(input, "requestId")
        val inputsObj = ShortcutJson.requireObject(input, "inputs")
        val confirmAppInput = ShortcutJson.optionalBoolean(input, "confirmAppInput", false)

        val digestPayload = ShortcutJson.canonicalize(
            JSONObject()
                .put("kind", "saved")
                .put("shortcutId", shortcutId)
                .put("revision", revision)
                .put("inputs", inputsObj)
                .put("confirmAppInput", confirmAppInput),
        )
        val digest = store.requestDigest(digestPayload)

        // Check duplicate identity BEFORE validating current revision so retries stay idempotent across edits.
        store.findDuplicateRequest("owner", requestId, digest)?.let { existing ->
            return JSONObject().put("runId", existing.runId).put("status", existing.status)
        }

        val record = store.getShortcut(shortcutId) ?: throw IOException("SHORTCUT_NOT_FOUND")
        if (record.revision != revision) throw IOException("REVISION_CHANGED")
        val def = record.definition
        if (def.effect == ShortcutDefinition.Effect.APP_INPUT && !confirmAppInput) {
            throw IOException("APP_INPUT_CONFIRMATION_REQUIRED")
        }
        val validatedInputs = HashMap(def.validateRunInputs(inputsObj))

        val now = env.clockMs()
        val runId = UUID.randomUUID().toString()
        val receipt = store.createReceipt(
            ShortcutStore.RunReceipt(
                runId = runId,
                requestId = requestId,
                callerScope = "owner",
                requestDigest = digest,
                kind = "saved",
                shortcutId = shortcutId,
                revision = revision,
                draftId = null,
                draftRevision = null,
                title = def.title,
                appId = def.appId,
                packageName = def.packageName,
                effect = def.effect.wire,
                status = ShortcutStore.STATUS_QUEUED,
                createdAtMs = now,
                startedAtMs = null,
                finishedAtMs = null,
                lastCompletedStepId = null,
                failedStepId = null,
                errorCode = null,
                interactionStatus = ShortcutStore.INTERACTION_NONE,
                pendingDispatchStepId = null,
                cleanupState = ShortcutStore.CLEANUP_PENDING,
                leaseScreenKey = null,
                leaseGeneration = null,
                leaseAllocationId = null,
                hasOutputs = false,
                pinnedDefinition = def,
            ),
        )
        launchStandaloneAsync(receipt, validatedInputs)
        return JSONObject().put("runId", receipt.runId).put("status", receipt.status)
    }

    private fun shortcutsTest(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("draftId", "draftRevision", "requestId", "inputs", "confirmAppInput"))
        val draftId = requireUuid(input, "draftId")
        val draftRevision = ShortcutJson.requirePositiveInt(input, "draftRevision")
        val requestId = requireUuid(input, "requestId")
        val inputsObj = ShortcutJson.requireObject(input, "inputs")
        val confirmAppInput = ShortcutJson.optionalBoolean(input, "confirmAppInput", false)

        val digestPayload = ShortcutJson.canonicalize(
            JSONObject()
                .put("kind", "test")
                .put("draftId", draftId)
                .put("draftRevision", draftRevision)
                .put("inputs", inputsObj)
                .put("confirmAppInput", confirmAppInput),
        )
        val digest = store.requestDigest(digestPayload)

        store.findDuplicateRequest("owner", requestId, digest)?.let { existing ->
            return JSONObject().put("runId", existing.runId).put("status", existing.status)
        }

        val draft = store.getDraft(draftId) ?: throw IOException("DRAFT_NOT_FOUND")
        if (draft.draftRevision != draftRevision) throw IOException("REVISION_CHANGED")
        val def = draft.definition
        if (def.effect == ShortcutDefinition.Effect.APP_INPUT && !confirmAppInput) {
            throw IOException("APP_INPUT_CONFIRMATION_REQUIRED")
        }
        val validatedInputs = HashMap(def.validateRunInputs(inputsObj))

        val now = env.clockMs()
        val runId = UUID.randomUUID().toString()
        val receipt = store.createReceipt(
            ShortcutStore.RunReceipt(
                runId = runId,
                requestId = requestId,
                callerScope = "owner",
                requestDigest = digest,
                kind = "test",
                shortcutId = draft.sourceShortcutId,
                revision = draft.sourceRevision,
                draftId = draftId,
                draftRevision = draftRevision,
                title = def.title,
                appId = def.appId,
                packageName = def.packageName,
                effect = def.effect.wire,
                status = ShortcutStore.STATUS_QUEUED,
                createdAtMs = now,
                startedAtMs = null,
                finishedAtMs = null,
                lastCompletedStepId = null,
                failedStepId = null,
                errorCode = null,
                interactionStatus = ShortcutStore.INTERACTION_NONE,
                pendingDispatchStepId = null,
                cleanupState = ShortcutStore.CLEANUP_PENDING,
                leaseScreenKey = null,
                leaseGeneration = null,
                leaseAllocationId = null,
                hasOutputs = false,
                pinnedDefinition = def,
            ),
        )
        launchStandaloneAsync(receipt, validatedInputs)
        return JSONObject().put("runId", receipt.runId).put("status", receipt.status)
    }

    private fun shortcutsRuns(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId", "cursor"))
        val shortcutId = if (input.has("shortcutId") && !input.isNull("shortcutId")) {
            requireUuid(input, "shortcutId")
        } else null
        val cursor = ShortcutJson.optionalString(input, "cursor")
        val (items, nextCursor) = store.listReceipts(shortcutId, cursor)
        val arr = JSONArray()
        for (receipt in items) {
            arr.put(receipt.toPublicJson(store.outputState(receipt.runId), outputs = null))
        }
        val res = JSONObject().put("runs", arr)
        if (nextCursor != null) res.put("nextCursor", nextCursor)
        return res
    }

    private fun shortcutsRunStatus(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("runId", "includeOutputs"))
        val runId = requireUuid(input, "runId")
        val includeOutputs = ShortcutJson.optionalBoolean(input, "includeOutputs", false)
        val receipt = store.getReceipt(runId) ?: throw IOException("RUN_NOT_FOUND")
        val json = if (includeOutputs && receipt.status == ShortcutStore.STATUS_SUCCEEDED) {
            val (outputState, outputs) = store.readOutputsIfAvailable(runId, "owner")
            receipt.toPublicJson(outputState, if (outputState == ShortcutStore.OUTPUT_AVAILABLE) outputs else null)
        } else {
            receipt.toPublicJson(store.outputState(runId), outputs = null)
        }
        val active = activeRuns[runId]
        if (active != null && !receipt.isTerminal) {
            json.put("currentStepId", active.currentStepId ?: JSONObject.NULL)
            json.put("currentStepLabel", active.currentStepLabel ?: JSONObject.NULL)
            json.put("currentStepIndex", active.currentStepIndex)
            json.put("totalSteps", active.totalSteps)
            json.put("hasLivePreview", active.lease != null)
        }
        return json
    }

    private fun shortcutsRunPreview(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("runId"))
        val runId = requireUuid(input, "runId")
        val active = activeRuns[runId] ?: throw IOException("RUN_NOT_FOUND")
        val lease = active.lease ?: throw IOException("RUN_NOT_FOUND")
        return JSONObject()
            .put("runId", runId)
            .put("lease", leaseToJson(lease))
    }

    private fun shortcutsCancel(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("runId"))
        val runId = requireUuid(input, "runId")
        val receipt = store.getReceipt(runId) ?: throw IOException("RUN_NOT_FOUND")
        if (receipt.isTerminal) {
            return receipt.toPublicJson(store.outputState(runId), outputs = null)
        }
        val active = activeRuns[runId]
        active?.requestCancel()
        val updated = store.updateReceipt(runId) { current ->
            if (current.isTerminal) current
            else if (current.status == ShortcutStore.STATUS_QUEUED) {
                current.copy(
                    status = ShortcutStore.STATUS_CANCELLED,
                    finishedAtMs = env.clockMs(),
                    cleanupState = if (current.leaseScreenKey == null) ShortcutStore.CLEANUP_RELEASED else current.cleanupState,
                )
            } else {
                current.copy(status = ShortcutStore.STATUS_STOPPING)
            }
        } ?: receipt
        return updated.toPublicJson(store.outputState(runId), outputs = null)
    }

    // ---- Portable Export / Import / Templates / Natural-Language Compiler / Self-Heal ----

    private fun shortcutsExport(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId"))
        val shortcutId = requireUuid(input, "shortcutId")
        val record = store.getShortcut(shortcutId) ?: throw IOException("SHORTCUT_NOT_FOUND")
        return JSONObject()
            .put("format", "taku.shortcut.bundle/1")
            .put("exportedAtMs", env.clockMs())
            .put("definition", record.definition.toPortableJson())
    }

    private fun shortcutsImport(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("definition", "bundle", "save", "modelAllowed"))
        val hasDef = input.has("definition")
        val hasBundle = input.has("bundle")
        if (hasDef == hasBundle) throw IOException("INVALID_ARGUMENT")
        val defObj = if (hasDef) {
            ShortcutJson.requireObject(input, "definition")
        } else {
            val bundle = ShortcutJson.requireObject(input, "bundle")
            ShortcutJson.requireObject(bundle, "definition")
        }
        val definition = ShortcutDefinition.fromJson(defObj)
        val saveDirectly = ShortcutJson.optionalBoolean(input, "save", false)
        val modelAllowed = if (input.has("modelAllowed")) ShortcutJson.requireBoolean(input, "modelAllowed") else false
        if (saveDirectly) {
            if (definition.sidekick?.enabled == true && definition.sidekick.triggers.any { it.autoRun } &&
                !definition.canAutoRunInSidekick) {
                throw IOException("APP_INPUT_CONFIRMATION_REQUIRED")
            }
            for ((pkg, normComp) in definition.referencedAppIds()) {
                env.requireLaunchableApp(pkg, normComp)
            }
            val (saved, _) = store.saveShortcut(null, null, definition, modelAllowed)
            return JSONObject().put("importedAs", "shortcut").put("shortcut", saved.toFullJson())
        }
        val draft = store.createDraft(definition = definition)
        return JSONObject().put("importedAs", "draft").put("draft", draft.toFullJson())
    }

    private fun shortcutsTemplates(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, emptySet())
        val apps = env.listLaunchableApps()
        return JSONObject().put("templates", ShortcutFlow.builtInTemplates(apps))
    }

    private fun shortcutsCompileGoal(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("goal", "createDraft"))
        val goal = ShortcutJson.requireString(input, "goal")
        val createDraft = ShortcutJson.optionalBoolean(input, "createDraft", false)
        val apps = env.listLaunchableApps()
        val deadline = env.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        val compiled = ShortcutFlow.compileGoal(goal, apps) { prompt ->
            env.compileWithSystemAi(prompt, 12_000, deadline)
        }
        if (createDraft) {
            val def = ShortcutDefinition.fromJson(compiled.getJSONObject("definition"))
            val draft = store.createDraft(definition = def)
            compiled.put("draft", draft.toFullJson())
        }
        return compiled
    }

    private fun shortcutsApplyHeal(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId", "ifRevision", "runId"))
        val shortcutId = requireUuid(input, "shortcutId")
        val ifRevision = ShortcutJson.requirePositiveInt(input, "ifRevision")
        val runId = requireUuid(input, "runId")
        val record = store.getShortcut(shortcutId) ?: throw IOException("SHORTCUT_NOT_FOUND")
        if (record.revision != ifRevision) throw IOException("REVISION_CHANGED")
        val receipt = store.getReceipt(runId) ?: throw IOException("RUN_NOT_FOUND")
        if (receipt.healedSteps.isEmpty()) throw IOException("INVALID_ARGUMENT")
        var updatedDef = record.definition
        for (healed in receipt.healedSteps) {
            updatedDef = updatedDef.withReplacedStepSelector(healed.stepId, healed.healedSelector)
        }
        val (saved, _) = store.saveShortcut(shortcutId, ifRevision, updatedDef, record.modelAllowed)
        return saved.toFullJson().put("healedCount", receipt.healedSteps.size)
    }

    // ---- Autonomous Triggers ----

    private fun triggersList(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId"))
        val shortcutId = if (input.has("shortcutId") && !input.isNull("shortcutId")) {
            requireUuid(input, "shortcutId")
        } else null
        val arr = JSONArray()
        for (t in store.listTriggers(shortcutId)) {
            val obj = t.toJson()
            val sc = store.getShortcut(t.shortcutId)
            if (sc != null) obj.put("shortcutTitle", sc.definition.title)
            arr.put(obj)
        }
        return JSONObject().put("triggers", arr)
    }

    private fun triggersSave(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(
            input,
            setOf(
                "triggerId", "shortcutId", "kind", "enabled", "everyMinutes",
                "hour", "minute", "daysOfWeek", "signal", "threshold",
                "inputs", "allowAutonomousAppInput", "cooldownMs",
            ),
        )
        val triggerId = if (input.has("triggerId") && !input.isNull("triggerId")) requireUuid(input, "triggerId") else null
        val shortcutId = requireUuid(input, "shortcutId")
        val record = store.getShortcut(shortcutId) ?: throw IOException("SHORTCUT_NOT_FOUND")
        val kind = ShortcutJson.requireString(input, "kind")
        val enabled = ShortcutJson.optionalBoolean(input, "enabled", true)
        val allowAppInput = ShortcutJson.optionalBoolean(input, "allowAutonomousAppInput", false)
        val cooldownMs = if (input.has("cooldownMs")) {
            val raw = input.get("cooldownMs")
            if (raw !is Number || raw is Double || raw is Float) throw IOException("INVALID_ARGUMENT")
            raw.toLong().also { if (it < 0L || it > 86_400_000L) throw IOException("INVALID_ARGUMENT") }
        } else 300_000L

        var everyMinutes: Int? = null
        var hour: Int? = null
        var minute: Int? = null
        val daysOfWeek = ArrayList<Int>()
        var signal: String? = null
        var threshold: Int? = null

        when (kind) {
            "interval" -> {
                everyMinutes = ShortcutJson.requireInt(input, "everyMinutes").also {
                    if (it < 1 || it > 1440) throw IOException("INVALID_ARGUMENT")
                }
            }
            "daily" -> {
                hour = ShortcutJson.requireInt(input, "hour").also {
                    if (it < 0 || it > 23) throw IOException("INVALID_ARGUMENT")
                }
                minute = ShortcutJson.requireInt(input, "minute").also {
                    if (it < 0 || it > 59) throw IOException("INVALID_ARGUMENT")
                }
                if (input.has("daysOfWeek")) {
                    val arr = ShortcutJson.requireArray(input, "daysOfWeek")
                    for (i in 0 until arr.length()) {
                        val d = arr.optInt(i, -1)
                        if (d !in 1..7) throw IOException("INVALID_ARGUMENT")
                        daysOfWeek.add(d)
                    }
                }
            }
            "environment" -> {
                signal = ShortcutJson.requireString(input, "signal").also {
                    if (it !in setOf(
                            "battery_below", "battery_above",
                            "charging_started", "charging_stopped",
                            "wifi_connected", "wifi_disconnected",
                        )
                    ) throw IOException("INVALID_ARGUMENT")
                }
                if (signal == "battery_below" || signal == "battery_above") {
                    threshold = ShortcutJson.requireInt(input, "threshold").also {
                        if (it < 1 || it > 99) throw IOException("INVALID_ARGUMENT")
                    }
                }
            }
            else -> throw IOException("INVALID_ARGUMENT")
        }

        val inputsObj = if (input.has("inputs")) ShortcutJson.requireObject(input, "inputs") else JSONObject()
        val validatedInputs = record.definition.validateRunInputs(inputsObj)

        val saved = store.saveTrigger(
            triggerId = triggerId,
            shortcutId = shortcutId,
            kind = kind,
            enabled = enabled,
            everyMinutes = everyMinutes,
            hour = hour,
            minute = minute,
            daysOfWeek = daysOfWeek,
            signal = signal,
            threshold = threshold,
            inputs = validatedInputs,
            allowAutonomousAppInput = allowAppInput,
            cooldownMs = cooldownMs,
        )
        return saved.toJson().put("shortcutTitle", record.definition.title)
    }

    private fun triggersToggle(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("triggerId", "enabled"))
        val triggerId = requireUuid(input, "triggerId")
        val enabled = ShortcutJson.requireBoolean(input, "enabled")
        return store.toggleTrigger(triggerId, enabled).toJson()
    }

    private fun triggersDelete(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("triggerId"))
        val triggerId = requireUuid(input, "triggerId")
        store.deleteTrigger(triggerId)
        lastEnvSignalState.remove(triggerId)
        return JSONObject().put("deleted", true).put("triggerId", triggerId)
    }

    private fun triggersEvaluate(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("triggerId"))
        val onlyTriggerId = if (input.has("triggerId") && !input.isNull("triggerId")) {
            requireUuid(input, "triggerId")
        } else null
        return evaluateTriggersInternal(onlyTriggerId)
    }

    // ---- Persistent Stateful KV Store Commands ----

    private fun resolveKvBucket(input: JSONObject): String {
        val scope = ShortcutJson.optionalString(input, "scope") ?: "global"
        return when (scope) {
            "global" -> "global"
            "shortcut" -> "shortcut:${requireUuid(input, "shortcutId")}"
            else -> throw IOException("INVALID_ARGUMENT")
        }
    }

    private fun kvList(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("scope", "shortcutId"))
        val bucket = resolveKvBucket(input)
        val map = store.kvList(bucket)
        val entries = JSONObject()
        for ((k, v) in map) entries.put(k, v)
        return JSONObject().put("bucket", bucket).put("entries", entries)
    }

    private fun kvGet(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("scope", "shortcutId", "key"))
        val bucket = resolveKvBucket(input)
        val key = ShortcutJson.requireString(input, "key")
        val value = store.kvGet(bucket, key)
        return JSONObject()
            .put("bucket", bucket)
            .put("key", key)
            .put("exists", value != null)
            .put("value", value ?: JSONObject.NULL)
    }

    private fun kvSet(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("scope", "shortcutId", "key", "value"))
        val bucket = resolveKvBucket(input)
        val key = ShortcutJson.requireString(input, "key")
        if (!Regex("^[a-zA-Z0-9_.:-]{1,64}$").matches(key)) throw IOException("INVALID_ARGUMENT")
        val value = ShortcutJson.requireString(input, "value")
        store.kvSet(bucket, key, value)
        return JSONObject().put("bucket", bucket).put("key", key).put("saved", true)
    }

    private fun kvDelete(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("scope", "shortcutId", "key"))
        val bucket = resolveKvBucket(input)
        val key = ShortcutJson.requireString(input, "key")
        val deleted = store.kvDelete(bucket, key)
        return JSONObject().put("bucket", bucket).put("key", key).put("deleted", deleted)
    }

    // ---- AI Sidekick Mode ----

    private fun sidekickStatus(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, emptySet())
        return sidekick.status()
    }

    private fun sidekickSetEnabled(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("enabled"))
        val enabled = ShortcutJson.requireBoolean(input, "enabled")
        return sidekick.setEnabled(enabled)
    }

    private fun sidekickRespond(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("suggestionId", "action"))
        val suggestionId = requireUuid(input, "suggestionId")
        val action = ShortcutJson.requireString(input, "action")
        return sidekick.respond(suggestionId, action)
    }

    private fun sidekickRun(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId", "inputs"))
        val shortcutId = requireUuid(input, "shortcutId")
        val explicitInputs = if (input.has("inputs") && !input.isNull("inputs")) {
            ShortcutJson.requireObject(input, "inputs")
        } else null
        return sidekick.runShortcut(shortcutId, explicitInputs)
    }

    private fun sidekickContext(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(
            input,
            setOf("type", "packageName", "appLabel", "screenName", "sourceUrl", "className", "resourceId", "elementText", "label", "selection", "text", "editable", "selector", "ts", "author", "sensitive", "isPassword"),
        )
        for (flag in listOf("editable", "sensitive", "isPassword")) if (input.has(flag)) ShortcutJson.requireBoolean(input, flag)
        return sidekick.onEvent(input)
    }

    private fun sidekickQuickAction(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("action", "selectionId", "text", "targetLanguage"))
        val action = ShortcutJson.requireString(input, "action")
        val selectionId = if (input.has("selectionId") && !input.isNull("selectionId")) requireUuid(input, "selectionId") else null
        val text = ShortcutJson.optionalString(input, "text")
        val targetLanguage = ShortcutJson.optionalString(input, "targetLanguage")
        return sidekick.quickAction(action, selectionId, text, targetLanguage)
    }

    private fun executeForSidekick(
        record: ShortcutStore.ShortcutRecord,
        expectedRevision: Int,
        inputs: JSONObject,
        confirmedByUser: Boolean,
    ): JSONObject {
        val reqId = UUID.randomUUID().toString()
        return shortcutsRun(
            JSONObject()
                .put("shortcutId", record.shortcutId)
                .put("revision", expectedRevision)
                .put("requestId", reqId)
                .put("inputs", inputs)
                .put("confirmAppInput", confirmedByUser),
        )
    }

    private fun awaitSidekickExecution(started: JSONObject): JSONObject {
        val runId = started.getString("runId")
        val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        var latest = started
        while (latest.optString("status") !in ShortcutStore.TERMINAL_STATUSES && System.nanoTime() < waitUntil) {
            try {
                Thread.sleep(60L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            latest = shortcutsRunStatus(JSONObject().put("runId", runId).put("includeOutputs", true))
        }
        return latest
    }

    private fun evaluateTriggersSafe() {
        try {
            env.requireOwnerUnlocked(env.nanoTime() + TimeUnit.SECONDS.toNanos(3))
            evaluateTriggersInternal(null)
        } catch (_: Exception) {
        }
    }

    private fun evaluateTriggersInternal(onlyTriggerId: String?): JSONObject {
        val nowMs = env.clockMs()
        val deadlineNanos = env.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val triggers = store.listTriggers().filter { it.enabled && (onlyTriggerId == null || it.triggerId == onlyTriggerId) }
        if (triggers.isEmpty()) {
            return JSONObject().put("evaluated", 0).put("fired", JSONArray())
        }
        val devEnv = try {
            env.readDeviceEnv(deadlineNanos)
        } catch (_: Exception) {
            JSONObject()
        }
        val fired = JSONArray()
        for (trigger in triggers) {
            val shortcut = store.getShortcut(trigger.shortcutId) ?: continue
            val def = shortcut.definition
            if (def.effect == ShortcutDefinition.Effect.APP_INPUT && !trigger.allowAutonomousAppInput) {
                continue
            }
            if (trigger.lastFiredAtMs != null && (nowMs - trigger.lastFiredAtMs) < trigger.cooldownMs) {
                continue
            }
            val shouldFire = when (trigger.kind) {
                "interval" -> {
                    val intervalMs = (trigger.everyMinutes ?: 60) * 60_000L
                    trigger.lastFiredAtMs == null || (nowMs - trigger.lastFiredAtMs) >= intervalMs
                }
                "daily" -> {
                    val curHour = devEnv.optInt("hour", -1)
                    val curMinute = devEnv.optInt("minute", -1)
                    val curDow = devEnv.optInt("dayOfWeekNum", 1)
                    val dayOk = trigger.daysOfWeek.isEmpty() || curDow in trigger.daysOfWeek
                    val timeOk = curHour == trigger.hour && curMinute == trigger.minute
                    val notFiredThisMinute = trigger.lastFiredAtMs == null || (nowMs - trigger.lastFiredAtMs) >= 60_000L
                    dayOk && timeOk && notFiredThisMinute
                }
                "environment" -> {
                    val curMatched = matchEnvironmentSignal(trigger, devEnv)
                    if (curMatched == null) {
                        false
                    } else {
                        val prevMatched = lastEnvSignalState.put(trigger.triggerId, curMatched)
                        curMatched && (prevMatched != true || trigger.lastFiredAtMs == null)
                    }
                }
                else -> false
            }
            if (!shouldFire) continue

            val requestId = UUID.randomUUID().toString()
            val inputsObj = JSONObject()
            for ((k, v) in trigger.inputs) inputsObj.put(k, v)
            val digest = store.requestDigest(
                ShortcutJson.canonicalize(
                    JSONObject()
                        .put("kind", "trigger")
                        .put("triggerId", trigger.triggerId)
                        .put("shortcutId", shortcut.shortcutId)
                        .put("revision", shortcut.revision)
                        .put("at", nowMs),
                ),
            )
            val runId = UUID.randomUUID().toString()
            val receipt = store.createReceipt(
                ShortcutStore.RunReceipt(
                    runId = runId,
                    requestId = requestId,
                    callerScope = "owner",
                    requestDigest = digest,
                    kind = "trigger",
                    shortcutId = shortcut.shortcutId,
                    revision = shortcut.revision,
                    draftId = null,
                    draftRevision = null,
                    title = def.title,
                    appId = def.appId,
                    packageName = def.packageName,
                    effect = def.effect.wire,
                    status = ShortcutStore.STATUS_QUEUED,
                    createdAtMs = nowMs,
                    startedAtMs = null,
                    finishedAtMs = null,
                    lastCompletedStepId = null,
                    failedStepId = null,
                    errorCode = null,
                    interactionStatus = ShortcutStore.INTERACTION_NONE,
                    pendingDispatchStepId = null,
                    cleanupState = ShortcutStore.CLEANUP_PENDING,
                    leaseScreenKey = null,
                    leaseGeneration = null,
                    leaseAllocationId = null,
                    hasOutputs = false,
                    pinnedDefinition = def,
                    triggerId = trigger.triggerId,
                ),
            )
            store.markTriggerFired(trigger.triggerId, nowMs, runId)
            launchStandaloneAsync(
                receipt = receipt,
                inputs = HashMap(trigger.inputs),
                allowAppInput = trigger.allowAutonomousAppInput,
            )
            fired.put(
                JSONObject()
                    .put("triggerId", trigger.triggerId)
                    .put("shortcutId", shortcut.shortcutId)
                    .put("runId", runId),
            )
        }
        return JSONObject().put("evaluated", triggers.size).put("fired", fired)
    }

    /** Null when the signal could not be read: the trigger neither fires nor changes edge state. */
    private fun matchEnvironmentSignal(trigger: ShortcutStore.TriggerRecord, devEnv: JSONObject): Boolean? {
        val battery = devEnv.opt("batteryLevel") as? Number
        val charging = devEnv.opt("charging") as? Boolean
        val wifi = devEnv.opt("wifiConnected") as? Boolean
        return when (trigger.signal) {
            "battery_below" -> battery?.let { it.toInt() < (trigger.threshold ?: 25) }
            "battery_above" -> battery?.let { it.toInt() > (trigger.threshold ?: 80) }
            "charging_started" -> charging
            "charging_stopped" -> charging?.not()
            "wifi_connected" -> wifi
            "wifi_disconnected" -> wifi?.not()
            else -> false
        }
    }

    // ---- Standalone Run Execution ----

    private class RunContext(
        val run: ActiveRun,
        val runId: String,
        val kvBucket: String,
        val isStandalone: Boolean,
        val allowAppInput: Boolean,
        val runDeadlineNanos: Long,
        val variables: MutableMap<String, Any>,
        val collectedOutputs: LinkedHashMap<String, ShortcutStore.CapturedOutput>,
        val healedSteps: MutableList<ShortcutStore.HealedStepRecord>,
        val trace: MutableList<ShortcutStore.StepTraceEntry>,
        val callStack: MutableSet<String>,
        var activeLease: DedicatedScreens.StandaloneLease? = null,
        var activeTarget: AndroidUiAccess.Target? = null,
        var activePackage: String? = null,
        var lastCompletedStepId: String? = null,
        var currentStepId: String? = null,
        var interactionStatus: String = ShortcutStore.INTERACTION_NONE,
        val turnRecheck: ((Long) -> Unit)? = null,
        val stateLock: Any = Any(),
        /** True inside a `parallel` branch, where no step may touch the UI (also via `callShortcut`). */
        val inParallelBranch: Boolean = false,
        /** Counts app input that took effect (or may have), shared by every branch of the run. */
        val appInputDispatches: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(),
    ) {
        /**
         * A context for one `parallel` branch: shares variables, outputs, trace and counters, but
         * has its own call stack so sibling branches can call the same Shortcut.
         */
        fun forParallelBranch(): RunContext = RunContext(
            run = run,
            runId = runId,
            kvBucket = kvBucket,
            isStandalone = isStandalone,
            allowAppInput = allowAppInput,
            runDeadlineNanos = runDeadlineNanos,
            variables = variables,
            collectedOutputs = collectedOutputs,
            healedSteps = healedSteps,
            trace = trace,
            callStack = LinkedHashSet(callStack),
            activeLease = activeLease,
            activeTarget = activeTarget,
            activePackage = activePackage,
            lastCompletedStepId = lastCompletedStepId,
            currentStepId = currentStepId,
            interactionStatus = interactionStatus,
            turnRecheck = turnRecheck,
            stateLock = stateLock,
            inParallelBranch = true,
            appInputDispatches = appInputDispatches,
        )

        /** Folds a finished branch's progress back into this context. */
        fun mergeBranch(branch: RunContext, failed: Boolean) = synchronized(stateLock) {
            if (branch.lastCompletedStepId != null) lastCompletedStepId = branch.lastCompletedStepId
            if (failed) currentStepId = branch.currentStepId
            interactionStatus = when {
                interactionStatus == ShortcutStore.INTERACTION_UNKNOWN ||
                    branch.interactionStatus == ShortcutStore.INTERACTION_UNKNOWN -> ShortcutStore.INTERACTION_UNKNOWN
                interactionStatus == ShortcutStore.INTERACTION_ACKNOWLEDGED ||
                    branch.interactionStatus == ShortcutStore.INTERACTION_ACKNOWLEDGED -> ShortcutStore.INTERACTION_ACKNOWLEDGED
                else -> interactionStatus
            }
        }

        fun addTrace(entry: ShortcutStore.StepTraceEntry) = synchronized(stateLock) {
            if (trace.size < 200) trace.add(entry)
        }

        fun withInputLock(deadline: Long, env: Environment, block: () -> StepExecutionOutcome?): StepExecutionOutcome? {
            if (!isStandalone) return block()
            val lease = activeLease ?: throw IOException("APP_NOT_OPENED_ON_SCREEN")
            val pkg = activePackage ?: throw IOException("APP_NOT_OPENED_ON_SCREEN")
            return env.withStandaloneInput(lease, pkg, deadline, block)
        }

        fun recheckLease(deadline: Long, env: Environment) {
            if (!isStandalone) {
                turnRecheck?.invoke(deadline)
                return
            }
            env.requireOwnerUnlocked(deadline)
            val lease = activeLease
            val pkg = activePackage
            if (lease != null && pkg != null) {
                env.checkStandaloneLease(lease, pkg, deadline)
            }
        }
    }

    private class EarlyReturnException : Exception()

    private fun launchStandaloneAsync(
        receipt: ShortcutStore.RunReceipt,
        inputs: MutableMap<String, String>,
        allowAppInput: Boolean = true,
    ) {
        val run = ActiveRun(
            runId = receipt.runId,
            callerScope = receipt.callerScope,
            shortcutId = receipt.shortcutId,
            threadId = null,
            turnId = null,
        )
        activeRuns[receipt.runId] = run
        val runDeadlineNanos = env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(env.runDeadlineMs)
        runPool.execute {
            run.workerThread = Thread.currentThread()
            val variables = LinkedHashMap<String, Any>()
            val inputsJson = JSONObject()
            for ((k, v) in inputs) {
                variables[k] = v
                inputsJson.put(k, v)
            }
            variables["inputs"] = inputsJson
            val callStack = LinkedHashSet<String>()
            if (receipt.shortcutId != null) callStack.add(receipt.shortcutId)
            val kvBucket = when {
                receipt.shortcutId != null -> "shortcut:${receipt.shortcutId}"
                receipt.draftId != null -> "draft:${receipt.draftId}"
                else -> "global"
            }

            val ctx = RunContext(
                run = run,
                runId = receipt.runId,
                kvBucket = kvBucket,
                isStandalone = true,
                allowAppInput = allowAppInput,
                runDeadlineNanos = runDeadlineNanos,
                variables = variables,
                collectedOutputs = LinkedHashMap(),
                healedSteps = ArrayList(),
                trace = ArrayList(),
                callStack = callStack,
            )
            try {
                if (run.cancelled.get() || store.getReceipt(receipt.runId)?.isTerminal == true) {
                    store.commitTerminal(receipt.runId, ShortcutStore.STATUS_CANCELLED)
                    return@execute
                }
                val started = store.updateReceipt(receipt.runId) { cur ->
                    if (cur.isTerminal) cur
                    else cur.copy(status = ShortcutStore.STATUS_RUNNING, startedAtMs = env.clockMs())
                }
                if (started == null || started.isTerminal) return@execute

                val def = receipt.pinnedDefinition
                run.totalSteps = def.steps.size
                checkRunActive(run, runDeadlineNanos)
                env.requireOwnerUnlocked(runDeadlineNanos)

                try {
                    executeStepList(ctx, def, def.steps, inputs, depth = 0)
                } catch (_: EarlyReturnException) {
                    // Clean early exit from `return` step
                }

                // Final owner + lease verification before publishing outputs atomically.
                checkRunActive(run, runDeadlineNanos)
                env.requireOwnerUnlocked(runDeadlineNanos)
                ctx.recheckLease(runDeadlineNanos, env)
                val (_, committed) = store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = ShortcutStore.STATUS_SUCCEEDED,
                    lastCompletedStepId = ctx.lastCompletedStepId,
                    interactionStatus = ctx.interactionStatus,
                    outputs = ctx.collectedOutputs,
                    outputPackages = run.packages,
                    healedSteps = ctx.healedSteps,
                    trace = ctx.trace,
                )
                if (committed && receipt.kind == "test" && receipt.draftId != null && receipt.draftRevision != null) {
                    store.markDraftTested(receipt.draftId, receipt.draftRevision)
                }
            } catch (cancelled: CancelledException) {
                store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = ShortcutStore.STATUS_CANCELLED,
                    lastCompletedStepId = ctx.lastCompletedStepId,
                    interactionStatus = ctx.interactionStatus,
                    healedSteps = ctx.healedSteps,
                    trace = ctx.trace,
                )
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = if (run.cancelled.get()) ShortcutStore.STATUS_CANCELLED else ShortcutStore.STATUS_FAILED,
                    errorCode = if (run.cancelled.get()) null else "UI_INSPECT_UNAVAILABLE",
                    failedStepId = if (run.cancelled.get()) null else ctx.currentStepId,
                    lastCompletedStepId = ctx.lastCompletedStepId,
                    interactionStatus = ctx.interactionStatus,
                    healedSteps = ctx.healedSteps,
                    trace = ctx.trace,
                )
            } catch (unknown: UncertainOutcomeException) {
                ctx.interactionStatus = ShortcutStore.INTERACTION_UNKNOWN
                store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = ShortcutStore.STATUS_FAILED,
                    errorCode = "ACTION_OUTCOME_UNKNOWN",
                    failedStepId = ctx.currentStepId,
                    lastCompletedStepId = ctx.lastCompletedStepId,
                    interactionStatus = ShortcutStore.INTERACTION_UNKNOWN,
                    healedSteps = ctx.healedSteps,
                    trace = ctx.trace,
                )
            } catch (failure: Exception) {
                val code = normalizeErrorCode(failure)
                val terminalStatus = if (run.cancelled.get() && code != "ACTION_OUTCOME_UNKNOWN") {
                    ShortcutStore.STATUS_CANCELLED
                } else {
                    ShortcutStore.STATUS_FAILED
                }
                store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = terminalStatus,
                    errorCode = if (terminalStatus == ShortcutStore.STATUS_CANCELLED) null else code,
                    failedStepId = if (terminalStatus == ShortcutStore.STATUS_CANCELLED) null else ctx.currentStepId,
                    lastCompletedStepId = ctx.lastCompletedStepId,
                    interactionStatus = ctx.interactionStatus,
                    healedSteps = ctx.healedSteps,
                    trace = ctx.trace,
                )
            } finally {
                // Always clear sensitive inputs and runtime variables immediately on completion.
                inputs.clear()
                variables.clear()
                run.lease = null
                activeRuns.remove(receipt.runId)
                // Standalone runs release their lease on every terminal path.
                val leaseToRelease = ctx.activeLease
                val released = if (leaseToRelease != null) {
                    val wasInterrupted = Thread.interrupted()
                    try {
                        env.releaseStandalone(
                            leaseToRelease.subjectId(),
                            leaseToRelease.screenKey(),
                            leaseToRelease.generation(),
                            leaseToRelease.allocationId(),
                        )
                    } finally {
                        if (wasInterrupted) Thread.currentThread().interrupt()
                    }
                } else {
                    true
                }
                store.updateReceipt(receipt.runId) { cur ->
                    cur.copy(
                        cleanupState = if (released) ShortcutStore.CLEANUP_RELEASED else ShortcutStore.CLEANUP_FAILED,
                    )
                }
            }
        }
    }

    private fun acquireOrSwitchStandaloneApp(
        ctx: RunContext,
        packageName: String,
        normalizedComponent: String,
        titleFallback: String,
    ) {
        if (!ctx.isStandalone) {
            if (ctx.activePackage != packageName) throw IOException("APP_NOT_ALLOWED")
            return
        }
        // Record the target before it opens, so a block that lands mid-launch still cancels.
        ctx.run.packages.add(packageName)
        val prevLease = ctx.activeLease
        if (prevLease != null) {
            env.releaseStandalone(
                prevLease.subjectId(),
                prevLease.screenKey(),
                prevLease.generation(),
                prevLease.allocationId(),
            )
            ctx.activeLease = null
            ctx.activeTarget = null
            ctx.activePackage = null
            ctx.run.lease = null
        }
        checkRunActive(ctx.run, ctx.runDeadlineNanos)
        env.requireOwnerUnlocked(ctx.runDeadlineNanos)
        val meta = env.requireLaunchableApp(packageName, normalizedComponent)
        checkRunActive(ctx.run, ctx.runDeadlineNanos)

        val boundLease = env.launchStandalone(
            subjectId = ctx.runId,
            subjectKind = DedicatedScreens.SubjectKind.SHORTCUT_RUN,
            packageName = packageName,
            normalizedComponent = normalizedComponent,
            label = meta.label.ifBlank { titleFallback },
        )
        ctx.activeLease = boundLease
        ctx.activePackage = packageName
        ctx.run.lease = boundLease
        ctx.activeTarget = AndroidUiAccess.Target.StandaloneShortcut(
            subjectId = boundLease.subjectId(),
            screenKey = boundLease.screenKey(),
            generation = boundLease.generation(),
            allocationId = boundLease.allocationId(),
            displayId = boundLease.displayId(),
            userId = boundLease.userId(),
            controlRevision = boundLease.controlRevision(),
            policyRevision = boundLease.policyRevision(),
            expectedPackage = packageName,
        )
        store.updateReceipt(ctx.runId) { cur ->
            cur.copy(
                leaseScreenKey = boundLease.screenKey(),
                leaseGeneration = boundLease.generation(),
                leaseAllocationId = boundLease.allocationId(),
            )
        }
    }

    private fun executeStepList(
        ctx: RunContext,
        def: ShortcutDefinition,
        steps: List<ShortcutDefinition.Step>,
        inputs: Map<String, String>,
        depth: Int,
        outputPrefix: String? = null,
    ) {
        if (depth > ShortcutDefinition.MAX_NESTING_DEPTH + 1) throw IOException("INVALID_ARGUMENT")
        for ((index, step) in steps.withIndex()) {
            ctx.currentStepId = step.id
            if (depth == 0) {
                ctx.run.currentStepIndex = index + 1
            }
            ctx.run.currentStepId = step.id
            ctx.run.currentStepLabel = step.label ?: when (step) {
                is ShortcutDefinition.Step.Launch -> "Opening ${def.title}"
                else -> step.id
            }
            checkRunActive(ctx.run, ctx.runDeadlineNanos)
            ctx.recheckLease(ctx.runDeadlineNanos, env)

            val maxAttempts = step.retry?.maxAttempts ?: 1
            val backoffMs = step.retry?.backoffMs ?: 300
            val startedMs = env.clockMs()
            var attempt = 0
            while (true) {
                attempt++
                val dispatchesBefore = ctx.appInputDispatches.get()
                try {
                    val detail = executeSingleStep(ctx, def, step, inputs, depth, outputPrefix)
                    val elapsed = (env.clockMs() - startedMs).coerceAtLeast(0L)
                    val healedThisStep = synchronized(ctx.stateLock) { ctx.healedSteps.any { it.stepId == step.id } }
                    ctx.addTrace(
                        ShortcutStore.StepTraceEntry(
                            stepId = step.id,
                            op = step.op,
                            status = if (healedThisStep) "healed" else "ok",
                            durationMs = elapsed,
                            detail = detail,
                        ),
                    )
                    markStepDone(ctx, step.id)
                    break
                } catch (ret: EarlyReturnException) {
                    val elapsed = (env.clockMs() - startedMs).coerceAtLeast(0L)
                    ctx.addTrace(
                        ShortcutStore.StepTraceEntry(
                            stepId = step.id,
                            op = step.op,
                            status = "returned",
                            durationMs = elapsed,
                        ),
                    )
                    markStepDone(ctx, step.id)
                    throw ret
                } catch (c: CancelledException) {
                    throw c
                } catch (u: UncertainOutcomeException) {
                    val elapsed = (env.clockMs() - startedMs).coerceAtLeast(0L)
                    ctx.addTrace(
                        ShortcutStore.StepTraceEntry(
                            stepId = step.id,
                            op = step.op,
                            status = "failed",
                            durationMs = elapsed,
                            errorCode = "ACTION_OUTCOME_UNKNOWN",
                        ),
                    )
                    throw u
                } catch (ie: InterruptedException) {
                    throw ie
                } catch (failure: Exception) {
                    val code = normalizeErrorCode(failure)
                    // Retry only attempts that changed nothing: a step (or block) that already
                    // clicked, typed, wrote a setting or sent a POST is not repeated.
                    if (attempt < maxAttempts && !ctx.run.cancelled.get() &&
                        ctx.appInputDispatches.get() == dispatchesBefore
                    ) {
                        val remMs = TimeUnit.NANOSECONDS.toMillis(ctx.runDeadlineNanos - env.nanoTime())
                        if (remMs > 0) {
                            Thread.sleep(minOf(backoffMs.toLong(), remMs))
                            checkRunActive(ctx.run, ctx.runDeadlineNanos)
                            ctx.recheckLease(ctx.runDeadlineNanos, env)
                            continue
                        }
                    }
                    val elapsed = (env.clockMs() - startedMs).coerceAtLeast(0L)
                    if (step.onError == ShortcutDefinition.ErrorPolicy.CONTINUE) {
                        ctx.addTrace(
                            ShortcutStore.StepTraceEntry(
                                stepId = step.id,
                                op = step.op,
                                status = "continued",
                                durationMs = elapsed,
                                errorCode = code,
                            ),
                        )
                        markStepDone(ctx, step.id)
                        break
                    }
                    ctx.addTrace(
                        ShortcutStore.StepTraceEntry(
                            stepId = step.id,
                            op = step.op,
                            status = "failed",
                            durationMs = elapsed,
                            errorCode = code,
                        ),
                    )
                    throw failure
                }
            }
        }
    }

    private fun executeSingleStep(
        ctx: RunContext,
        def: ShortcutDefinition,
        step: ShortcutDefinition.Step,
        inputs: Map<String, String>,
        depth: Int,
        outputPrefix: String?,
    ): String? {
        // The validator keeps UI steps out of `parallel`; this also covers Shortcuts reached
        // through `callShortcut`, whose steps are only known at run time.
        if (ctx.inParallelBranch && step.usesUi()) throw IOException("INVALID_ARGUMENT")
        val varsSnapshot = synchronized(ctx.stateLock) { HashMap(ctx.variables) }
        return when (step) {
            is ShortcutDefinition.Step.Launch -> {
                if (ctx.isStandalone) {
                    acquireOrSwitchStandaloneApp(ctx, def.packageName, def.normalizedComponent, def.title)
                }
                def.packageName
            }
            is ShortcutDefinition.Step.SwitchApp -> {
                acquireOrSwitchStandaloneApp(ctx, step.packageName, step.normalizedComponent, step.appId)
                step.packageName
            }
            is ShortcutDefinition.Step.SetVar -> {
                val value = ShortcutFlow.evaluateTransform(step, varsSnapshot)
                recordOutput(ctx, step.output, value, outputPrefix)
                step.transform.wire
            }
            is ShortcutDefinition.Step.IfBranch -> {
                val branchTaken = ShortcutFlow.evaluateCondition(step.condition, varsSnapshot) { sel ->
                    checkUiExists(ctx, sel)
                }
                val chosen = if (branchTaken) step.thenSteps else step.elseSteps
                if (chosen.isNotEmpty()) {
                    executeStepList(ctx, def, chosen, inputs, depth + 1, outputPrefix)
                }
                if (branchTaken) "then" else "else"
            }
            is ShortcutDefinition.Step.RepeatLoop -> {
                val items: List<Any> = if (step.count != null) {
                    (0 until minOf(step.count, step.maxIterations, ShortcutDefinition.MAX_LOOP_ITERATIONS)).toList()
                } else {
                    val resolved = ShortcutFlow.resolveExpression(step.over.orEmpty(), varsSnapshot)
                    val rawList: List<Any> = when (resolved) {
                        is JSONArray -> (0 until resolved.length()).mapNotNull { i ->
                            if (resolved.isNull(i)) null else resolved.get(i)
                        }
                        else -> ShortcutFlow.stringifyValue(resolved)
                            .split(step.delimiter)
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                    }
                    rawList.take(minOf(step.maxIterations, ShortcutDefinition.MAX_LOOP_ITERATIONS))
                }
                for ((iterIdx, item) in items.withIndex()) {
                    checkRunActive(ctx.run, ctx.runDeadlineNanos)
                    synchronized(ctx.stateLock) {
                        ctx.variables["loop_index"] = iterIdx
                        ctx.variables[step.itemVar] = item
                    }
                    executeStepList(ctx, def, step.steps, inputs, depth + 1, outputPrefix)
                }
                "${items.size}x"
            }
            is ShortcutDefinition.Step.TryCatch -> {
                try {
                    executeStepList(ctx, def, step.trySteps, inputs, depth + 1, outputPrefix)
                    "try"
                } catch (e: CancelledException) {
                    throw e
                } catch (e: UncertainOutcomeException) {
                    throw e
                } catch (e: EarlyReturnException) {
                    throw e
                } catch (e: InterruptedException) {
                    throw e
                } catch (failure: Exception) {
                    val code = normalizeErrorCode(failure)
                    val errObj = JSONObject()
                        .put("code", code)
                        .put("stepId", ctx.currentStepId ?: step.id)
                    synchronized(ctx.stateLock) {
                        ctx.variables[step.errorVar] = errObj
                    }
                    executeStepList(ctx, def, step.catchSteps, inputs, depth + 1, outputPrefix)
                    "caught:$code"
                }
            }
            is ShortcutDefinition.Step.Parallel -> {
                val futures = step.branches.map { branchSteps ->
                    val branchCtx = ctx.forParallelBranch()
                    runPool.submit<Unit> {
                        var failed = true
                        try {
                            executeStepList(branchCtx, def, branchSteps, inputs, depth + 1, outputPrefix)
                            failed = false
                        } finally {
                            ctx.mergeBranch(branchCtx, failed)
                        }
                    }
                }
                try {
                    for (f in futures) {
                        val remNs = (ctx.runDeadlineNanos - env.nanoTime()).coerceAtLeast(1L)
                        try {
                            f.get(remNs, TimeUnit.NANOSECONDS)
                        } catch (ex: java.util.concurrent.ExecutionException) {
                            val cause = ex.cause
                            if (cause is Exception) throw cause else throw IOException("UI_INSPECT_UNAVAILABLE")
                        } catch (_: java.util.concurrent.TimeoutException) {
                            throw IOException("RUN_TIMEOUT")
                        }
                    }
                } finally {
                    for (f in futures) if (!f.isDone) f.cancel(true)
                }
                "${step.branches.size} branches"
            }
            is ShortcutDefinition.Step.Delay -> {
                var remaining = step.ms.toLong()
                while (remaining > 0L) {
                    checkRunActive(ctx.run, ctx.runDeadlineNanos)
                    val slice = minOf(remaining, 100L)
                    Thread.sleep(slice)
                    remaining -= slice
                }
                "${step.ms}ms"
            }
            is ShortcutDefinition.Step.Return -> {
                for ((k, tmpl) in step.outputs) {
                    val v = ShortcutFlow.resolveExpression(tmpl, varsSnapshot) ?: ""
                    recordOutput(ctx, k, v, outputPrefix)
                }
                throw EarlyReturnException()
            }
            is ShortcutDefinition.Step.CallShortcut -> {
                if (ctx.callStack.size >= 4) throw IOException("INVALID_ARGUMENT")
                if (!ctx.callStack.add(step.shortcutId)) throw IOException("CYCLE_DETECTED")
                try {
                    val subRecord = store.getShortcut(step.shortcutId) ?: throw IOException("SHORTCUT_NOT_FOUND")
                    val subDef = subRecord.definition
                    // A conversation may only reach Shortcuts the user enabled for conversations.
                    if (ctx.run.callerScope.startsWith("model:") && !subRecord.modelAllowed) {
                        throw IOException("MODEL_ACCESS_DISABLED")
                    }
                    if (subDef.effect == ShortcutDefinition.Effect.APP_INPUT && !ctx.allowAppInput) {
                        throw IOException("APP_INPUT_CONFIRMATION_REQUIRED")
                    }
                    val subInputsObj = JSONObject()
                    for ((k, tmpl) in step.inputs) {
                        subInputsObj.put(k, ShortcutFlow.interpolate(tmpl, varsSnapshot))
                    }
                    val subInputs = subDef.validateRunInputs(subInputsObj)
                    val savedVars = synchronized(ctx.stateLock) {
                        val copy = HashMap(ctx.variables)
                        for ((k, v) in subInputs) ctx.variables[k] = v
                        copy
                    }
                    try {
                        val combinedPrefix = when {
                            outputPrefix != null && step.outputPrefix != null -> "${outputPrefix}_${step.outputPrefix}"
                            step.outputPrefix != null -> step.outputPrefix
                            else -> outputPrefix
                        }
                        try {
                            executeStepList(ctx, subDef, subDef.steps, subInputs, depth + 1, combinedPrefix)
                        } catch (_: EarlyReturnException) {
                            // Subroutine returned early cleanly
                        }
                    } finally {
                        synchronized(ctx.stateLock) {
                            for ((k, v) in savedVars) {
                                if (!ctx.collectedOutputs.containsKey(k)) ctx.variables[k] = v
                            }
                        }
                    }
                    subDef.title
                } finally {
                    ctx.callStack.remove(step.shortcutId)
                }
            }
            is ShortcutDefinition.Step.KvGet -> {
                val bucket = if (step.scope == "global") "global" else ctx.kvBucket
                val stored = store.kvGet(bucket, step.key)
                val value = stored ?: step.defaultValue?.let { ShortcutFlow.interpolate(it, varsSnapshot) } ?: ""
                recordOutput(ctx, step.output, value, outputPrefix)
                if (stored != null) "hit" else "default"
            }
            is ShortcutDefinition.Step.KvSet -> {
                val bucket = if (step.scope == "global") "global" else ctx.kvBucket
                val value = ShortcutFlow.interpolate(step.value, varsSnapshot)
                store.kvSet(bucket, step.key, value)
                "${step.scope}:${step.key}"
            }
            is ShortcutDefinition.Step.DeviceEnv -> {
                val envJson = env.readDeviceEnv(ctx.runDeadlineNanos)
                recordOutput(ctx, step.output, envJson, outputPrefix)
                (envJson.opt("batteryLevel") as? Number)?.let { "bat=$it%" } ?: "bat=unknown"
            }
            is ShortcutDefinition.Step.SettingGet -> {
                val value = env.readSetting(step.namespace, step.key, ctx.runDeadlineNanos) ?: ""
                recordOutput(ctx, step.output, value, outputPrefix)
                "${step.namespace}/${step.key}"
            }
            is ShortcutDefinition.Step.SettingSet -> {
                if (step.key !in ShortcutDefinition.SAFE_WRITABLE_SETTINGS) {
                    throw IOException("SETTING_NOT_ALLOWED")
                }
                val resolvedVal = ShortcutFlow.interpolate(step.value, varsSnapshot)
                ctx.appInputDispatches.incrementAndGet()
                val ok = env.writeSetting(step.namespace, step.key, resolvedVal, ctx.runDeadlineNanos)
                if (!ok) throw IOException("ACTION_REJECTED")
                ctx.interactionStatus = ShortcutStore.INTERACTION_ACKNOWLEDGED
                "${step.namespace}/${step.key}"
            }
            is ShortcutDefinition.Step.ClipboardGet -> {
                val text = env.readClipboard(ctx.runDeadlineNanos)
                recordOutput(ctx, step.output, text, outputPrefix)
                "${text.length} chars"
            }
            is ShortcutDefinition.Step.ClipboardSet -> {
                val value = ShortcutFlow.interpolate(step.value, varsSnapshot)
                ctx.appInputDispatches.incrementAndGet()
                if (!env.writeClipboard(value, ctx.runDeadlineNanos)) {
                    throw IOException("CLIPBOARD_UNAVAILABLE")
                }
                ctx.interactionStatus = ShortcutStore.INTERACTION_ACKNOWLEDGED
                "copied"
            }
            is ShortcutDefinition.Step.MediaControl -> {
                ctx.appInputDispatches.incrementAndGet()
                if (!env.sendMediaControl(step.action, ctx.runDeadlineNanos)) {
                    throw IOException("ACTION_REJECTED")
                }
                ctx.interactionStatus = ShortcutStore.INTERACTION_ACKNOWLEDGED
                step.action
            }
            is ShortcutDefinition.Step.HttpFetch -> {
                // Vault placeholders count only where the Shortcut's author wrote them. They are
                // swapped for unguessable markers before runtime variables are interpolated, so
                // text from an SMS, notification or earlier response that contains
                // `{{vault:...}}` stays literal and is never resolved to a secret.
                val vaultMarkers = LinkedHashMap<String, Pair<String, String>>()
                val markerPrefix = "vaultref" + java.util.UUID.randomUUID().toString().replace("-", "")
                fun markVault(template: String): String {
                    val m = VAULT_HTTP_PLACEHOLDER.matcher(template)
                    val out = StringBuffer()
                    while (m.find()) {
                        val ref = (m.group(1) ?: throw IOException("INVALID_ARGUMENT")) to
                            (m.group(2) ?: throw IOException("INVALID_ARGUMENT"))
                        val marker = markerPrefix + "x" + vaultMarkers.size + "x"
                        vaultMarkers[marker] = ref
                        m.appendReplacement(out, marker)
                    }
                    m.appendTail(out)
                    return out.toString()
                }
                val resolvedUrl = ShortcutFlow.interpolate(markVault(step.url), varsSnapshot).trim()
                if (!ShortcutFlow.isAllowedHttpUrl(resolvedUrl)) throw IOException("INVALID_ARGUMENT")
                val resolvedHeaders = LinkedHashMap<String, String>(step.headers.size)
                for ((k, v) in step.headers) {
                    resolvedHeaders[k] = ShortcutFlow.interpolate(markVault(v), varsSnapshot)
                }
                val resolvedBody = step.body?.let { ShortcutFlow.interpolate(markVault(it), varsSnapshot) }
                val vaultSecrets = ArrayList<String>()
                var allowedHosts: MutableSet<String>? = null
                val resolvedSecrets = HashMap<String, String>()
                fun bindVault(text: String): String {
                    if (vaultMarkers.isEmpty() || !text.contains(markerPrefix)) return text
                    val uri = try { java.net.URI(resolvedUrl) } catch (_: Exception) { throw IOException("INVALID_ARGUMENT") }
                    val scheme = uri.scheme?.lowercase(java.util.Locale.US).orEmpty()
                    val host = uri.host?.lowercase(java.util.Locale.US).orEmpty()
                    if (scheme != "https" || host.isEmpty() || host.contains(markerPrefix)) {
                        throw IOException(if (scheme != "https") "HTTPS_REQUIRED" else "HOST_NOT_ALLOWED")
                    }
                    var out = text
                    for ((marker, ref) in vaultMarkers) {
                        if (!out.contains(marker)) continue
                        val value = resolvedSecrets[marker] ?: run {
                            val resolved = env.resolveVaultHttpSecret(resolvedUrl, ref.first, ref.second)
                            val currentAllowed = allowedHosts
                            if (currentAllowed == null) {
                                allowedHosts = HashSet(resolved.allowedHosts)
                            } else {
                                currentAllowed.retainAll(resolved.allowedHosts)
                            }
                            val effectiveAllowed = allowedHosts ?: emptySet()
                            if (effectiveAllowed.isEmpty() || host !in effectiveAllowed) {
                                throw IOException("HOST_NOT_ALLOWED")
                            }
                            vaultSecrets.add(resolved.value)
                            resolvedSecrets[marker] = resolved.value
                            resolved.value
                        }
                        out = out.replace(marker, value)
                    }
                    return out
                }
                val finalUrl = bindVault(resolvedUrl)
                val finalHeaders = LinkedHashMap<String, String>(resolvedHeaders.size)
                for ((k, v) in resolvedHeaders) {
                    finalHeaders[k] = bindVault(v)
                }
                val finalBody = resolvedBody?.let { bindVault(it) }
                val stepDeadline = minOf(
                    env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(step.timeoutMs.toLong()),
                    ctx.runDeadlineNanos,
                )
                // A POST/PUT that fails may still have reached the server, so it is never retried.
                if (step.method != "GET") ctx.appInputDispatches.incrementAndGet()
                val rawResp = if (allowedHosts != null) {
                    env.httpFetchWithAllowedHosts(step.method, finalUrl, finalHeaders, finalBody, step.timeoutMs, stepDeadline, allowedHosts)
                } else {
                    env.httpFetch(step.method, finalUrl, finalHeaders, finalBody, step.timeoutMs, stepDeadline)
                }
                val resp = if (vaultSecrets.isNotEmpty()) scrubHttpResponse(rawResp, vaultSecrets) else rawResp
                if (step.method != "GET") ctx.interactionStatus = ShortcutStore.INTERACTION_ACKNOWLEDGED
                recordOutput(ctx, step.output, resp, outputPrefix)
                "${step.method} ${resp.optInt("status", 0)}"
            }
            is ShortcutDefinition.Step.MemorySearch -> {
                val query = ShortcutFlow.interpolate(step.query, varsSnapshot)
                val memResult = env.searchMemory(query, step.limit, ctx.runDeadlineNanos)
                recordOutput(ctx, step.output, memResult, outputPrefix)
                "${memResult.optInt("count", 0)} items"
            }
            is ShortcutDefinition.Step.AiTransform -> {
                val renderedPrompt = ShortcutFlow.interpolate(step.prompt, varsSnapshot)
                val fullPrompt = buildAiPrompt(step.mode, renderedPrompt, step.choices)
                val stepDeadline = minOf(
                    env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(step.timeoutMs.toLong()),
                    ctx.runDeadlineNanos,
                )
                val rawAi = try {
                    env.runSystemAi(fullPrompt, step.timeoutMs, stepDeadline)
                } catch (_: Exception) {
                    null
                }
                val resultText = if (!rawAi.isNullOrBlank()) {
                    normalizeAiOutput(rawAi.trim(), step.choices)
                } else if (step.fallbackTemplate != null) {
                    ShortcutFlow.interpolate(step.fallbackTemplate, varsSnapshot)
                } else {
                    throw IOException("AI_UNAVAILABLE")
                }
                recordOutput(ctx, step.output, resultText, outputPrefix)
                if (!rawAi.isNullOrBlank()) "system_ai" else "fallback"
            }
            is ShortcutDefinition.Step.Notify -> {
                val title = ShortcutFlow.interpolate(step.title, varsSnapshot)
                val body = ShortcutFlow.interpolate(step.body, varsSnapshot)
                env.postNotification(title, body, step.channel, ctx.runDeadlineNanos)
                step.channel
            }
            is ShortcutDefinition.Step.NotebookSave -> {
                val title = ShortcutFlow.interpolate(step.title, varsSnapshot)
                val body = ShortcutFlow.interpolate(step.body, varsSnapshot)
                if (body.isBlank()) throw IOException("VALUE_UNAVAILABLE")
                val category = ShortcutFlow.interpolate(step.category, varsSnapshot)
                val srcPkg = ShortcutFlow.interpolate(step.sourcePackage, varsSnapshot)
                val srcLabel = ShortcutFlow.interpolate(step.sourceLabel, varsSnapshot)
                val srcUrl = ShortcutFlow.interpolate(step.sourceUrl, varsSnapshot)
                val saved = env.saveNotebookNote(
                    title = title,
                    body = body,
                    category = category,
                    sourcePackage = srcPkg,
                    sourceLabel = srcLabel,
                    sourceUrl = srcUrl,
                    deadlineNanos = ctx.runDeadlineNanos,
                )
                step.output?.let { outName -> recordOutput(ctx, outName, saved, outputPrefix) }
                saved.optString("id").takeIf { it.isNotEmpty() } ?: "saved"
            }
            is ShortcutDefinition.Step.WaitFor,
            is ShortcutDefinition.Step.Read,
            is ShortcutDefinition.Step.Click,
            is ShortcutDefinition.Step.Scroll,
            is ShortcutDefinition.Step.SetText,
            -> {
                val target = ctx.activeTarget ?: throw IOException("APP_NOT_OPENED_ON_SCREEN")
                val outcome = executeUiStep(
                    ctx = ctx,
                    target = target,
                    step = step,
                    inputs = inputs,
                )
                if (outcome.interactionStatus != null) {
                    if (outcome.interactionStatus != ShortcutStore.INTERACTION_NONE) ctx.appInputDispatches.incrementAndGet()
                    ctx.interactionStatus = outcome.interactionStatus
                }
                if (outcome.healed != null) {
                    synchronized(ctx.stateLock) { ctx.healedSteps.add(outcome.healed) }
                }
                if (outcome.outputName != null && outcome.outputValue != null) {
                    val key = if (outputPrefix != null) "${outputPrefix}_${outcome.outputName}" else outcome.outputName
                    synchronized(ctx.stateLock) {
                        ctx.variables[outcome.outputName] = outcome.outputValue.value
                        ctx.variables[key] = outcome.outputValue.value
                        ctx.collectedOutputs[key] = outcome.outputValue
                    }
                }
                if (outcome.healed != null) "healed" else null
            }
        }
    }

    private fun recordOutput(ctx: RunContext, name: String, value: Any, outputPrefix: String?) {
        val key = if (outputPrefix != null) "${outputPrefix}_$name" else name
        synchronized(ctx.stateLock) {
            ctx.variables[name] = value
            ctx.variables[key] = value
            ctx.collectedOutputs[key] = ShortcutStore.CapturedOutput(value, env.clockMs())
        }
    }

    private fun markStepDone(ctx: RunContext, stepId: String) {
        ctx.lastCompletedStepId = stepId
        val healedCopy = synchronized(ctx.stateLock) { ctx.healedSteps.toList() }
        store.updateReceipt(ctx.runId) { cur ->
            cur.copy(
                lastCompletedStepId = stepId,
                interactionStatus = ctx.interactionStatus,
                pendingDispatchStepId = null,
                healedSteps = if (healedCopy.isEmpty()) cur.healedSteps else healedCopy,
            )
        }
    }

    private fun checkUiExists(ctx: RunContext, selector: ShortcutDefinition.Selector): Boolean {
        val target = ctx.activeTarget ?: return false
        val deadline = minOf(
            env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OBSERVATION_LIMIT_MS),
            ctx.runDeadlineNanos,
        )
        return try {
            val found = ctx.withInputLock(deadline, env) {
                val snap = env.uiBackend.snapshot(target, deadline, includeActions = false)
                if (!snap.snapshot.truncated && ShortcutMatcher.findMatches(snap.snapshot, selector).isNotEmpty()) {
                    StepExecutionOutcome(interactionStatus = "FOUND")
                } else null
            }
            found != null
        } catch (_: Exception) {
            false
        }
    }

    private fun buildAiPrompt(mode: ShortcutDefinition.AiMode, prompt: String, choices: List<String>): String {
        val prefix = when (mode) {
            ShortcutDefinition.AiMode.EXTRACT -> "Extract ONLY the requested value concisely:\n"
            ShortcutDefinition.AiMode.SUMMARIZE -> "Summarize concisely in plain text:\n"
            ShortcutDefinition.AiMode.CLASSIFY -> "Classify into exactly one category:\n"
            ShortcutDefinition.AiMode.DECIDE -> "Choose the best decision:\n"
            ShortcutDefinition.AiMode.GENERATE -> ""
        }
        val suffix = if (choices.isNotEmpty()) {
            "\nRespond with ONLY one of these exact choices: ${choices.joinToString(", ")}"
        } else ""
        return prefix + prompt + suffix
    }

    private fun normalizeAiOutput(raw: String, choices: List<String>): String {
        if (choices.isEmpty()) return raw
        val cleaned = raw.trim().trim('"', '\'', '.', ' ')
        choices.firstOrNull { it.equals(cleaned, ignoreCase = true) }?.let { return it }
        choices.firstOrNull { cleaned.contains(it, ignoreCase = true) }?.let { return it }
        return cleaned
    }

    // ---- Model Tools: taku_phone.list_shortcuts & taku_phone.run_shortcut ----

    fun listModelShortcuts(): JSONObject {
        val (entries, _) = store.listShortcuts(cursor = null, modelAllowedOnly = true)
        val arr = JSONArray()
        for (entry in entries) {
            val inputsObj = JSONObject()
            for ((k, v) in entry.definition.inputs) inputsObj.put(k, v.toJson())
            arr.put(
                JSONObject()
                    .put("shortcutId", entry.shortcutId)
                    .put("revision", entry.revision)
                    .put("title", entry.definition.title)
                    .put("appId", entry.definition.appId)
                    .put("inputs", inputsObj)
                    .put("outputs", JSONArray(entry.definition.outputNames))
                    .put("effect", entry.definition.effect.wire),
            )
        }
        return JSONObject().put("shortcuts", arr)
    }

    @Throws(IOException::class)
    fun prepareModelRun(threadId: String, turnId: String, arguments: JSONObject): PreparedModelRun {
        ShortcutJson.requireOnlyKeys(arguments, setOf("shortcutId", "revision", "requestId", "inputs"))
        val shortcutId = requireUuid(arguments, "shortcutId")
        val revision = ShortcutJson.requirePositiveInt(arguments, "revision")
        val requestId = requireUuid(arguments, "requestId")
        val inputsObj = ShortcutJson.requireObject(arguments, "inputs")

        val digestPayload = ShortcutJson.canonicalize(
            JSONObject()
                .put("kind", "turn")
                .put("threadId", threadId)
                .put("shortcutId", shortcutId)
                .put("revision", revision)
                .put("inputs", inputsObj),
        )
        val digest = store.requestDigest(digestPayload)

        val record = store.getShortcut(shortcutId) ?: throw IOException("SHORTCUT_NOT_FOUND")
        if (!record.modelAllowed) throw IOException("MODEL_ACCESS_DISABLED")
        if (record.revision != revision) throw IOException("REVISION_CHANGED")
        val validated = HashMap(record.definition.validateRunInputs(inputsObj))
        return PreparedModelRun(
            shortcutId = shortcutId,
            revision = revision,
            requestId = requestId,
            threadId = threadId,
            turnId = turnId,
            title = record.definition.title,
            appId = record.definition.appId,
            effect = record.definition.effect,
            definition = record.definition,
            inputs = validated,
            requestDigest = digest,
        )
    }

    /**
     * Runs a model-enabled Shortcut on the calling turn's already-authorized BScreen.
     * Revalidates `modelAllowed`, revision, turn activity, and lease before dispatch and again
     * before publishing outputs.
     */
    fun executeModelRun(prepared: PreparedModelRun, requireTurnActive: () -> Unit): JSONObject {
        val callerScope = "model:${prepared.threadId}"
        val runDeadlineNanos = env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(env.runDeadlineMs)
        try {
            env.requireOwnerUnlocked(runDeadlineNanos)
            requireTurnActive()

            // Duplicate requestId check before revision/modelAllowed check for idempotent replay.
            store.findDuplicateRequest(callerScope, prepared.requestId, prepared.requestDigest)?.let { existing ->
                val currentShortcut = store.getShortcut(prepared.shortcutId)
                if (currentShortcut == null || !currentShortcut.modelAllowed) {
                    throw IOException("MODEL_ACCESS_DISABLED")
                }
                val (outputState, outputs) = store.readOutputsIfAvailable(existing.runId, callerScope)
                return existing.toPublicJson(
                    outputState,
                    if (outputState == ShortcutStore.OUTPUT_AVAILABLE) outputs else null,
                )
            }

            // Revalidate shortcut still exists, modelAllowed is still true, and revision matches.
            val currentRecord = store.getShortcut(prepared.shortcutId) ?: throw IOException("MODEL_ACCESS_DISABLED")
            if (!currentRecord.modelAllowed) throw IOException("MODEL_ACCESS_DISABLED")
            if (currentRecord.revision != prepared.revision) throw IOException("REVISION_CHANGED")

            val def = prepared.definition
            val runId = UUID.randomUUID().toString()
            val now = env.clockMs()
            store.createReceipt(
                ShortcutStore.RunReceipt(
                    runId = runId,
                    requestId = prepared.requestId,
                    callerScope = callerScope,
                    requestDigest = prepared.requestDigest,
                    kind = "turn",
                    shortcutId = prepared.shortcutId,
                    revision = prepared.revision,
                    draftId = null,
                    draftRevision = null,
                    title = def.title,
                    appId = def.appId,
                    packageName = def.packageName,
                    effect = def.effect.wire,
                    status = ShortcutStore.STATUS_RUNNING,
                    createdAtMs = now,
                    startedAtMs = now,
                    finishedAtMs = null,
                    lastCompletedStepId = null,
                    failedStepId = null,
                    errorCode = null,
                    interactionStatus = ShortcutStore.INTERACTION_NONE,
                    pendingDispatchStepId = null,
                    cleanupState = ShortcutStore.CLEANUP_PARENT_OWNED,
                    leaseScreenKey = null,
                    leaseGeneration = null,
                    leaseAllocationId = null,
                    hasOutputs = false,
                    pinnedDefinition = def,
                ),
            )

            val run = ActiveRun(
                runId = runId,
                callerScope = callerScope,
                shortcutId = prepared.shortcutId,
                threadId = prepared.threadId,
                turnId = prepared.turnId,
                workerThread = Thread.currentThread(),
            )
            activeRuns[runId] = run
            val variables = LinkedHashMap<String, Any>()
            val inputsJson = JSONObject()
            for ((k, v) in prepared.inputs) {
                variables[k] = v
                inputsJson.put(k, v)
            }
            variables["inputs"] = inputsJson
            val callStack = LinkedHashSet<String>().apply { add(prepared.shortcutId) }
            val ctx = RunContext(
                run = run,
                runId = runId,
                kvBucket = "shortcut:${prepared.shortcutId}",
                isStandalone = false,
                allowAppInput = def.effect == ShortcutDefinition.Effect.APP_INPUT,
                runDeadlineNanos = runDeadlineNanos,
                variables = variables,
                collectedOutputs = LinkedHashMap(),
                healedSteps = ArrayList(),
                trace = ArrayList(),
                callStack = callStack,
            )
            return try {
                val runInside: (DedicatedScreens.InspectionLease?, (() -> Unit)?) -> JSONObject = { lease, recheck ->
                    if (lease != null) {
                        store.updateReceipt(runId) { cur ->
                            cur.copy(
                                leaseScreenKey = lease.screenKey(),
                                leaseGeneration = lease.generation(),
                                leaseAllocationId = lease.allocationId(),
                            )
                        }
                        ctx.activePackage = def.packageName
                        run.packages.add(def.packageName)
                        ctx.activeTarget = AndroidUiAccess.Target.AgentWorkspace(
                            subjectId = lease.threadId(),
                            turnId = lease.turnId(),
                            screenKey = lease.screenKey(),
                            generation = lease.generation(),
                            allocationId = lease.allocationId(),
                            displayId = lease.displayId(),
                            userId = lease.userId(),
                            controlRevision = lease.controlRevision(),
                            policyRevision = lease.policyRevision(),
                            expectedPackage = def.packageName,
                        )
                    }

                    val recheckAll: (Long) -> Unit = { deadline ->
                        env.requireOwnerUnlocked(deadline)
                        requireTurnActive()
                        val latest = store.getShortcut(prepared.shortcutId)
                        if (latest == null || !latest.modelAllowed) throw IOException("MODEL_ACCESS_DISABLED")
                        if (recheck != null) {
                            try {
                                recheck()
                            } catch (wrapped: RuntimeException) {
                                val cause = wrapped.cause
                                if (cause is IOException) throw cause
                                if (cause is InterruptedException) throw cause
                                throw wrapped
                            }
                        }
                    }

                    val runCtx = RunContext(
                        run = ctx.run,
                        runId = ctx.runId,
                        kvBucket = ctx.kvBucket,
                        isStandalone = false,
                        allowAppInput = ctx.allowAppInput,
                        runDeadlineNanos = ctx.runDeadlineNanos,
                        variables = ctx.variables,
                        collectedOutputs = ctx.collectedOutputs,
                        healedSteps = ctx.healedSteps,
                        trace = ctx.trace,
                        callStack = ctx.callStack,
                        activeTarget = ctx.activeTarget,
                        activePackage = ctx.activePackage,
                        turnRecheck = recheckAll,
                        stateLock = ctx.stateLock,
                        appInputDispatches = ctx.appInputDispatches,
                    )
                    try {
                        try {
                            executeStepList(runCtx, def, def.steps, prepared.inputs, depth = 0)
                        } catch (_: EarlyReturnException) {
                            // Clean early exit from `return` step
                        }
                    } finally {
                        ctx.lastCompletedStepId = runCtx.lastCompletedStepId
                        ctx.currentStepId = runCtx.currentStepId
                        ctx.interactionStatus = runCtx.interactionStatus
                    }

                    // Final check before publishing outputs to the model turn.
                    checkRunActive(run, runDeadlineNanos)
                    recheckAll(runDeadlineNanos)
                    val (terminal, _) = store.commitTerminal(
                        runId = runId,
                        terminalStatus = ShortcutStore.STATUS_SUCCEEDED,
                        lastCompletedStepId = ctx.lastCompletedStepId,
                        interactionStatus = ctx.interactionStatus,
                        outputs = ctx.collectedOutputs,
                        outputPackages = run.packages,
                        healedSteps = ctx.healedSteps,
                        trace = ctx.trace,
                    )
                    val (outputState, outputs) = store.readOutputsIfAvailable(runId, callerScope)
                    terminal.toPublicJson(
                        outputState,
                        if (outputState == ShortcutStore.OUTPUT_AVAILABLE) outputs else null,
                    )
                }

                if (def.packageName.isEmpty()) {
                    runInside(null, null)
                } else {
                    env.withTurnShortcut(
                        threadId = prepared.threadId,
                        turnId = prepared.turnId,
                        expectedPackage = def.packageName,
                        appInput = def.effect == ShortcutDefinition.Effect.APP_INPUT,
                        deadlineNanos = runDeadlineNanos,
                    ) { lease, recheck ->
                        runInside(lease, recheck)
                    }
                }
            } catch (cancelled: CancelledException) {
                val (terminal, _) = store.commitTerminal(
                    runId = runId,
                    terminalStatus = ShortcutStore.STATUS_CANCELLED,
                    lastCompletedStepId = ctx.lastCompletedStepId,
                    interactionStatus = ctx.interactionStatus,
                    healedSteps = ctx.healedSteps,
                    trace = ctx.trace,
                )
                terminal.toPublicJson(ShortcutStore.OUTPUT_NONE, null)
            } catch (unknown: UncertainOutcomeException) {
                val (terminal, _) = store.commitTerminal(
                    runId = runId,
                    terminalStatus = ShortcutStore.STATUS_FAILED,
                    errorCode = "ACTION_OUTCOME_UNKNOWN",
                    failedStepId = ctx.currentStepId,
                    lastCompletedStepId = ctx.lastCompletedStepId,
                    interactionStatus = ShortcutStore.INTERACTION_UNKNOWN,
                    healedSteps = ctx.healedSteps,
                    trace = ctx.trace,
                )
                terminal.toPublicJson(ShortcutStore.OUTPUT_NONE, null)
            } catch (failure: Exception) {
                val code = normalizeErrorCode(failure)
                val (terminal, _) = store.commitTerminal(
                    runId = runId,
                    terminalStatus = if (run.cancelled.get()) ShortcutStore.STATUS_CANCELLED else ShortcutStore.STATUS_FAILED,
                    errorCode = if (run.cancelled.get()) null else code,
                    failedStepId = if (run.cancelled.get()) null else ctx.currentStepId,
                    lastCompletedStepId = ctx.lastCompletedStepId,
                    interactionStatus = ctx.interactionStatus,
                    healedSteps = ctx.healedSteps,
                    trace = ctx.trace,
                )
                terminal.toPublicJson(ShortcutStore.OUTPUT_NONE, null)
            } finally {
                variables.clear()
                activeRuns.remove(runId)
            }
        } finally {
            prepared.clearInputs()
        }
    }

    private data class StepExecutionOutcome(
        val interactionStatus: String? = null,
        val outputName: String? = null,
        val outputValue: ShortcutStore.CapturedOutput? = null,
        val healed: ShortcutStore.HealedStepRecord? = null,
    )

    private class CancelledException : Exception()
    private class UncertainOutcomeException : Exception()

    private fun checkRunActive(run: ActiveRun, runDeadlineNanos: Long) {
        if (run.cancelled.get() || Thread.currentThread().isInterrupted) throw CancelledException()
        if (env.nanoTime() >= runDeadlineNanos) throw IOException("RUN_TIMEOUT")
    }

    private fun executeUiStep(
        ctx: RunContext,
        target: AndroidUiAccess.Target,
        step: ShortcutDefinition.Step,
        inputs: Map<String, String>,
    ): StepExecutionOutcome {
        val run = ctx.run
        val runId = ctx.runId
        val runDeadlineNanos = ctx.runDeadlineNanos
        val timeoutMs = step.stepTimeoutMs() ?: DEFAULT_STEP_TIMEOUT_MS
        val stepDeadlineNanos = minOf(
            env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong()),
            runDeadlineNanos,
        )
        var lastPendingCode = "TARGET_NOT_FOUND"
        var sawPending = false
        var attemptCount = 0

        val beforeDispatch: (Int, Int) -> Boolean = { _, _ ->
            if (run.cancelled.get() || Thread.currentThread().isInterrupted) false
            else if (env.nanoTime() >= stepDeadlineNanos) false
            else {
                ctx.recheckLease(stepDeadlineNanos, env)
                val persisted = store.updateReceipt(runId) { cur ->
                    if (cur.isTerminal || cur.status == ShortcutStore.STATUS_STOPPING) cur
                    else cur.copy(pendingDispatchStepId = step.id)
                }
                persisted != null && !persisted.isTerminal &&
                    persisted.status != ShortcutStore.STATUS_STOPPING && !run.cancelled.get()
            }
        }

        while (true) {
            checkRunActive(run, runDeadlineNanos)
            val now = env.nanoTime()
            if (now >= stepDeadlineNanos) {
                throw IOException(if (now >= runDeadlineNanos) "RUN_TIMEOUT" else lastPendingCode)
            }
            val attemptDeadline = minOf(
                now + TimeUnit.MILLISECONDS.toNanos(OBSERVATION_LIMIT_MS),
                stepDeadlineNanos,
            )
            val allowHealThisAttempt = step.stepHealEnabled() &&
                (attemptCount >= 1 || TimeUnit.NANOSECONDS.toMillis(stepDeadlineNanos - now) <= env.pollIntervalMs * 2)

            val attemptOutcome = try {
                ctx.withInputLock(attemptDeadline, env) {
                    checkRunActive(run, runDeadlineNanos)
                    ctx.recheckLease(attemptDeadline, env)
                    when (step) {
                        is ShortcutDefinition.Step.WaitFor, is ShortcutDefinition.Step.Read -> {
                            val snap = env.uiBackend.snapshot(target, attemptDeadline, includeActions = false)
                            checkRunActive(run, runDeadlineNanos)
                            ctx.recheckLease(attemptDeadline, env)
                            when (val eval = ShortcutMatcher.evaluateStep(snap.snapshot, step)) {
                                is ShortcutMatcher.StepEvaluation.Matched -> {
                                    if (step is ShortcutDefinition.Step.Read) {
                                        val value = eval.readValue ?: throw IOException("VALUE_UNAVAILABLE")
                                        StepExecutionOutcome(
                                            outputName = step.output,
                                            outputValue = ShortcutStore.CapturedOutput(value, snap.snapshot.capturedAtMs),
                                        )
                                    } else {
                                        StepExecutionOutcome()
                                    }
                                }
                                is ShortcutMatcher.StepEvaluation.Pending -> {
                                    // Try fallback selectors first, then semantic self-healing when enabled.
                                    var fallbackOutcome: StepExecutionOutcome? = null
                                    for (fbSel in step.stepFallbackSelectors()) {
                                        val fbEval = ShortcutMatcher.evaluateStepWithSelector(snap.snapshot, step, fbSel)
                                        if (fbEval is ShortcutMatcher.StepEvaluation.Matched) {
                                            fallbackOutcome = if (step is ShortcutDefinition.Step.Read) {
                                                val v = fbEval.readValue ?: continue
                                                StepExecutionOutcome(
                                                    outputName = step.output,
                                                    outputValue = ShortcutStore.CapturedOutput(v, snap.snapshot.capturedAtMs),
                                                )
                                            } else StepExecutionOutcome()
                                            break
                                        }
                                    }
                                    if (fallbackOutcome != null) {
                                        fallbackOutcome
                                    } else if (allowHealThisAttempt && eval.timeoutCode == "TARGET_NOT_FOUND") {
                                        val healed = ShortcutMatcher.healSelector(snap.snapshot, step)
                                        if (healed != null) {
                                            val record = ShortcutStore.HealedStepRecord(
                                                stepId = step.id,
                                                originalSelector = step.stepSelector()!!,
                                                healedSelector = healed.healedSelector,
                                                confidence = healed.confidence,
                                                reason = healed.reason,
                                            )
                                            if (step is ShortcutDefinition.Step.Read) {
                                                val v = healed.readValue ?: throw IOException("VALUE_UNAVAILABLE")
                                                StepExecutionOutcome(
                                                    outputName = step.output,
                                                    outputValue = ShortcutStore.CapturedOutput(v, snap.snapshot.capturedAtMs),
                                                    healed = record,
                                                )
                                            } else {
                                                StepExecutionOutcome(healed = record)
                                            }
                                        } else {
                                            sawPending = true
                                            lastPendingCode = eval.timeoutCode
                                            null
                                        }
                                    } else {
                                        sawPending = true
                                        lastPendingCode = eval.timeoutCode
                                        null
                                    }
                                }
                                is ShortcutMatcher.StepEvaluation.Failed -> throw IOException(eval.code)
                            }
                        }
                        is ShortcutDefinition.Step.Click,
                        is ShortcutDefinition.Step.Scroll,
                        is ShortcutDefinition.Step.SetText,
                        -> {
                            val inputVal = if (step is ShortcutDefinition.Step.SetText) {
                                when {
                                    step.template != null -> ShortcutFlow.interpolate(step.template, ctx.variables)
                                    step.input.isNotEmpty() -> inputs[step.input]
                                    else -> ""
                                }
                            } else null

                            val actResult = env.uiBackend.act(
                                target = target,
                                step = step,
                                inputValue = inputVal,
                                deadlineNanos = attemptDeadline,
                                beforeCommit = beforeDispatch,
                            )
                            when (actResult) {
                                is AndroidUiAccess.ActResult.Acknowledged -> {
                                    StepExecutionOutcome(interactionStatus = ShortcutStore.INTERACTION_ACKNOWLEDGED)
                                }
                                is AndroidUiAccess.ActResult.Pending -> {
                                    var recovered: StepExecutionOutcome? = null
                                    val canHealAct = step.stepHealEnabled()
                                    val canTryRecovery = step.stepFallbackSelectors().isNotEmpty() || canHealAct
                                    if (canTryRecovery && actResult.timeoutCode == "TARGET_NOT_FOUND") {
                                        val recoveryDeadline = minOf(
                                            env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OBSERVATION_LIMIT_MS),
                                            runDeadlineNanos,
                                        )
                                        val snap = env.uiBackend.snapshot(target, recoveryDeadline, includeActions = true)
                                        // 1. Try fallback selectors
                                        for (fbSel in step.stepFallbackSelectors()) {
                                            val fbEval = ShortcutMatcher.evaluateStepWithSelector(snap.snapshot, step, fbSel)
                                            if (fbEval is ShortcutMatcher.StepEvaluation.Matched) {
                                                val fbAct = env.uiBackend.act(
                                                    target = target,
                                                    step = step.withReplacedSelector(fbSel),
                                                    inputValue = inputVal,
                                                    deadlineNanos = minOf(
                                                        env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OBSERVATION_LIMIT_MS),
                                                        runDeadlineNanos,
                                                    ),
                                                    beforeCommit = beforeDispatch,
                                                )
                                                recovered = handleActRecoveryResult(runId, fbAct, healedRecord = null)
                                                if (recovered != null) break
                                            }
                                        }
                                        // 2. Try semantic self-healing
                                        if (recovered == null && canHealAct) {
                                            val healed = ShortcutMatcher.healSelector(snap.snapshot, step)
                                            if (healed != null) {
                                                val healedRecord = ShortcutStore.HealedStepRecord(
                                                    stepId = step.id,
                                                    originalSelector = step.stepSelector()!!,
                                                    healedSelector = healed.healedSelector,
                                                    confidence = healed.confidence,
                                                    reason = healed.reason,
                                                )
                                                val healAct = env.uiBackend.act(
                                                    target = target,
                                                    step = step.withReplacedSelector(healed.healedSelector),
                                                    inputValue = inputVal,
                                                    deadlineNanos = minOf(
                                                        env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OBSERVATION_LIMIT_MS),
                                                        runDeadlineNanos,
                                                    ),
                                                    beforeCommit = beforeDispatch,
                                                )
                                                recovered = handleActRecoveryResult(runId, healAct, healedRecord = healedRecord)
                                            }
                                        }
                                    }
                                    if (recovered != null) {
                                        recovered
                                    } else {
                                        sawPending = true
                                        lastPendingCode = actResult.timeoutCode
                                        null
                                    }
                                }
                                is AndroidUiAccess.ActResult.Failed -> {
                                    store.updateReceipt(runId) { cur -> cur.copy(pendingDispatchStepId = null) }
                                    throw IOException(actResult.code)
                                }
                                is AndroidUiAccess.ActResult.OutcomeUnknown -> {
                                    throw UncertainOutcomeException()
                                }
                            }
                        }
                        else -> StepExecutionOutcome()
                    }
                }
            } catch (e: IOException) {
                if (e.message == "UI_INSPECT_TIMEOUT" && sawPending && env.nanoTime() >= stepDeadlineNanos) {
                    throw IOException(if (env.nanoTime() >= runDeadlineNanos) "RUN_TIMEOUT" else lastPendingCode)
                }
                throw e
            }
            if (attemptOutcome != null) return attemptOutcome
            attemptCount++

            val remainingMs = TimeUnit.NANOSECONDS.toMillis(stepDeadlineNanos - env.nanoTime())
            if (remainingMs <= 0) {
                throw IOException(if (env.nanoTime() >= runDeadlineNanos) "RUN_TIMEOUT" else lastPendingCode)
            }
            Thread.sleep(minOf(env.pollIntervalMs, remainingMs))
        }
    }

    private fun handleActRecoveryResult(
        runId: String,
        actResult: AndroidUiAccess.ActResult,
        healedRecord: ShortcutStore.HealedStepRecord?,
    ): StepExecutionOutcome? = when (actResult) {
        is AndroidUiAccess.ActResult.Acknowledged -> StepExecutionOutcome(
            interactionStatus = ShortcutStore.INTERACTION_ACKNOWLEDGED,
            healed = healedRecord,
        )
        is AndroidUiAccess.ActResult.Pending -> null
        is AndroidUiAccess.ActResult.Failed -> {
            store.updateReceipt(runId) { cur -> cur.copy(pendingDispatchStepId = null) }
            throw IOException(actResult.code)
        }
        is AndroidUiAccess.ActResult.OutcomeUnknown -> throw UncertainOutcomeException()
    }

    // ---- recordings/* ----

    private fun recordingsStart(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("appId", "draftId", "draftRevision", "mode"))
        val mode = ShortcutJson.optionalString(input, "mode") ?: "bscreen"
        if (mode != "bscreen" && mode != "live") throw IOException("INVALID_ARGUMENT")
        val hasAppId = input.has("appId")
        val hasDraft = input.has("draftId") || input.has("draftRevision")

        synchronized(recordingLock) {
            if (activeRecording != null) throw IOException("RECORDING_BUSY")
        }

        if (mode == "live") {
            if (hasAppId && hasDraft) throw IOException("INVALID_ARGUMENT")
            val recordingId = UUID.randomUUID().toString()
            val appBound: Boolean
            val draft = when {
                hasDraft -> {
                    val draftId = requireUuid(input, "draftId")
                    val draftRevision = ShortcutJson.requirePositiveInt(input, "draftRevision")
                    val existing = store.getDraft(draftId) ?: throw IOException("DRAFT_NOT_FOUND")
                    if (existing.draftRevision != draftRevision) throw IOException("REVISION_CHANGED")
                    if (existing.activeRecordingId != null) throw IOException("RECORDING_BUSY")
                    appBound = true
                    existing
                }
                hasAppId -> {
                    val appId = ShortcutJson.requireString(input, "appId")
                    val (pkg, normalized) = ShortcutDefinition.parseAppId(appId)
                    val meta = env.requireLaunchableApp(pkg, normalized)
                    appBound = true
                    store.createDraft(ShortcutDefinition.initialDraft(appId, meta.label))
                }
                else -> {
                    appBound = false
                    store.createDraft(ShortcutDefinition.initialDraft("org.taku.pending/.PendingActivity", "New Shortcut"))
                }
            }

            sidekick.pauseForLiveRecording()
            val watcher = env.uiBackend.startLiveWatch { event ->
                handleLiveWatchEvent(recordingId, event)
            }
            var installed = false
            try {
                synchronized(recordingLock) {
                    if (activeRecording != null) throw IOException("RECORDING_BUSY")
                    val rec = ActiveRecording(
                        recordingId = recordingId,
                        draftId = draft.draftId,
                        packageName = if (appBound) draft.definition.packageName else "",
                        normalizedComponent = if (appBound) draft.definition.normalizedComponent else "",
                        title = draft.definition.title,
                        lease = null,
                        liveMode = true,
                        liveWatcher = watcher,
                        appBound = appBound,
                        lastActivityMs = env.clockMs(),
                    )
                    activeRecording = rec
                    scheduleRecordingIdleLocked(rec)
                    installed = true
                }
                val updatedDraft = store.setDraftRecording(
                    draftId = draft.draftId,
                    recordingId = recordingId,
                    lease = null,
                )
                return JSONObject()
                    .put("recordingId", recordingId)
                    .put("draftId", updatedDraft.draftId)
                    .put("draftRevision", updatedDraft.draftRevision)
                    .put("mode", "live")
                    .put("appBound", appBound)
                    .put("appId", if (appBound) updatedDraft.definition.appId else JSONObject.NULL)
                    .put("paused", false)
            } catch (failure: Exception) {
                if (installed) {
                    synchronized(recordingLock) {
                        if (activeRecording?.recordingId == recordingId) {
                            activeRecording?.idleTask?.cancel(false)
                            activeRecording = null
                        }
                    }
                }
                watcher.close()
                if (!appBound) {
                    try {
                        store.discardDraft(draft.draftId, draft.draftRevision)
                    } catch (_: Exception) {
                    }
                }
                throw failure
            }
        }

        if (hasAppId == hasDraft) throw IOException("INVALID_ARGUMENT")

        val draft = if (hasAppId) {
            val appId = ShortcutJson.requireString(input, "appId")
            val (pkg, normalized) = ShortcutDefinition.parseAppId(appId)
            val meta = env.requireLaunchableApp(pkg, normalized)
            store.createDraft(ShortcutDefinition.initialDraft(appId, meta.label))
        } else {
            val draftId = requireUuid(input, "draftId")
            val draftRevision = ShortcutJson.requirePositiveInt(input, "draftRevision")
            val existing = store.getDraft(draftId) ?: throw IOException("DRAFT_NOT_FOUND")
            if (existing.draftRevision != draftRevision) throw IOException("REVISION_CHANGED")
            if (existing.activeRecordingId != null) throw IOException("RECORDING_BUSY")
            existing
        }

        val def = draft.definition
        val meta = env.requireLaunchableApp(def.packageName, def.normalizedComponent)
        val recordingId = UUID.randomUUID().toString()
        val lease = env.launchStandalone(
            subjectId = recordingId,
            subjectKind = DedicatedScreens.SubjectKind.RECORDING,
            packageName = def.packageName,
            normalizedComponent = def.normalizedComponent,
            label = meta.label,
        )

        var installed = false
        try {
            synchronized(recordingLock) {
                if (activeRecording != null) throw IOException("RECORDING_BUSY")
                val rec = ActiveRecording(
                    recordingId = recordingId,
                    draftId = draft.draftId,
                    packageName = def.packageName,
                    normalizedComponent = def.normalizedComponent,
                    title = def.title,
                    lease = lease,
                    liveMode = false,
                    lastActivityMs = env.clockMs(),
                )
                activeRecording = rec
                scheduleRecordingIdleLocked(rec)
                installed = true
            }
            val updatedDraft = store.setDraftRecording(
                draftId = draft.draftId,
                recordingId = recordingId,
                lease = ShortcutStore.ActiveRecordingLease(
                    recordingId = recordingId,
                    draftId = draft.draftId,
                    screenKey = lease.screenKey(),
                    generation = lease.generation(),
                    allocationId = lease.allocationId(),
                ),
            )
            return JSONObject()
                .put("recordingId", recordingId)
                .put("draftId", updatedDraft.draftId)
                .put("draftRevision", updatedDraft.draftRevision)
                .put("appId", updatedDraft.definition.appId)
                .put("lease", leaseToJson(lease))
        } catch (failure: Exception) {
            if (installed) {
                synchronized(recordingLock) {
                    if (activeRecording?.recordingId == recordingId) {
                        activeRecording?.idleTask?.cancel(false)
                        activeRecording = null
                    }
                }
            }
            env.releaseStandalone(lease.subjectId(), lease.screenKey(), lease.generation(), lease.allocationId())
            throw failure
        }
    }

    private fun recordingsPause(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("recordingId", "paused"))
        val recordingId = requireUuid(input, "recordingId")
        val paused = ShortcutJson.requireBoolean(input, "paused")
        synchronized(recordingLock) {
            val rec = activeRecording
            if (rec == null || rec.recordingId != recordingId) throw IOException("RECORDING_NOT_FOUND")
            rec.paused = paused
            touchRecordingLocked(rec)
            return JSONObject()
                .put("recordingId", recordingId)
                .put("paused", rec.paused)
        }
    }

    private fun recordingsStatus(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("recordingId"))
        val recordingId = requireUuid(input, "recordingId")
        val rec = requireActiveRecording(recordingId)
        val draft = store.getDraft(rec.draftId)
        val stepCount = if (rec.appBound && draft != null) draft.definition.steps.size else 0
        return JSONObject()
            .put("recordingId", rec.recordingId)
            .put("draftId", rec.draftId)
            .put("draftRevision", draft?.draftRevision ?: 1)
            .put("mode", if (rec.liveMode) "live" else "bscreen")
            .put("appBound", rec.appBound)
            .put("appId", if (rec.appBound && draft != null) draft.definition.appId else JSONObject.NULL)
            .put("title", if (rec.appBound) rec.title else "")
            .put("paused", rec.paused)
            .put("stepCount", stepCount)
            .put("lastStepLabel", rec.lastStepLabel)
            .put("skippedCount", rec.skippedCount)
            .put("lastSkippedReason", rec.lastSkippedReason)
            .put("active", true)
    }

    private fun handleLiveWatchEvent(recordingId: String, event: JSONObject) {
        val rec = synchronized(recordingLock) {
            val current = activeRecording
            if (current == null || current.recordingId != recordingId || !current.liveMode || current.paused) {
                return
            }
            touchRecordingLocked(current)
            current
        }

        val pkg = event.optString("packageName").trim()
        val type = event.optString("type").trim()
        if (type.isEmpty()) return

        // Soft-keyboard submit (Go / Search / Enter / Done) marks the preceding SetText step with submit=true.
        if (type == "ime_submit") {
            if (!rec.appBound) return
            val draft = store.getDraft(rec.draftId) ?: return
            val steps = draft.definition.steps
            val last = steps.lastOrNull() as? ShortcutDefinition.Step.SetText ?: return
            if (last.submit) return
            val updatedSteps = steps.dropLast(1) + last.copy(submit = true)
            val candidate = try {
                ShortcutDefinition.fromJson(draft.definition.copy(steps = updatedSteps).toPortableJson())
            } catch (_: Exception) {
                return
            }
            try {
                store.updateDraft(rec.draftId, draft.draftRevision, candidate, tested = false)
            } catch (_: Exception) {
            }
            return
        }

        if (pkg.isEmpty()) return

        // Auto-bind to the first launchable non-blocked app the user opens from Home.
        if (!rec.appBound) {
            val meta = env.resolveLaunchablePackage(pkg) ?: return
            val (boundPkg, boundComp) = try {
                ShortcutDefinition.parseAppId(meta.launchComponent)
            } catch (_: Exception) {
                return
            }
            val draft = store.getDraft(rec.draftId) ?: return
            val boundDef = ShortcutDefinition.initialDraft(meta.launchComponent, meta.label)
            try {
                store.updateDraft(rec.draftId, draft.draftRevision, boundDef, tested = false)
            } catch (_: Exception) {
                return
            }
            synchronized(recordingLock) {
                if (activeRecording !== rec) return
                rec.packageName = boundPkg
                rec.normalizedComponent = boundComp
                rec.title = meta.label
                rec.appBound = true
                rec.lastStepLabel = "Opened ${meta.label}"
            }
            if (type == "window") return
        }

        if (pkg != rec.packageName) return
        if (type == "window") return

        if (type == "skipped") {
            val reason = event.optString("reason").trim().ifEmpty { "Interaction could not be recorded" }.take(120)
            synchronized(recordingLock) {
                if (activeRecording !== rec || rec.paused) return
                rec.skippedCount++
                rec.lastSkippedReason = reason
            }
            return
        }

        val now = env.clockMs()
        val draft = store.getDraft(rec.draftId) ?: return
        val selectorObj = event.optJSONObject("selector") ?: return
        val selector = try {
            ShortcutDefinition.parseSelector(selectorObj)
        } catch (_: Exception) {
            return
        }
        val selectorKey = ShortcutJson.canonicalize(selector.toJson())

        val prevStep = draft.definition.steps.lastOrNull()
        val stepTimeoutMs = if (prevStep is ShortcutDefinition.Step.SetText && prevStep.submit) {
            10_000
        } else {
            DEFAULT_STEP_TIMEOUT_MS
        }

        when (type) {
            "click" -> {
                synchronized(recordingLock) {
                    if (activeRecording !== rec || rec.paused) return
                    if (rec.lastClickKey == selectorKey && now - rec.lastClickMs < 250L) return
                    rec.lastClickKey = selectorKey
                    rec.lastClickMs = now
                }
                val rawLabel = event.optString("label").trim().ifEmpty { "control" }.take(40)
                val stepLabel = "Tap $rawLabel"
                val stepId = nextLiveStepId(rec, draft.definition.steps, "click")
                val step = ShortcutDefinition.Step.Click(
                    id = stepId,
                    label = stepLabel,
                    selector = selector,
                    timeoutMs = stepTimeoutMs,
                    heal = true,
                )
                // If the user explicitly clicked a submit/load/search button right after an auto-submitting
                // SetText, clear submit on the SetText so replay does not double-submit.
                val lowerClick = rawLabel.lowercase()
                val looksLikeExplicitSubmit = lowerClick.contains("load") || lowerClick == "go" ||
                    lowerClick == "search" || lowerClick == "submit" || lowerClick == "send"
                val baseSteps = if (looksLikeExplicitSubmit && prevStep is ShortcutDefinition.Step.SetText && prevStep.submit) {
                    draft.definition.steps.dropLast(1) + prevStep.copy(submit = false)
                } else {
                    draft.definition.steps
                }
                val candidate = try {
                    ShortcutDefinition.fromJson(draft.definition.copy(steps = baseSteps + step).toPortableJson())
                } catch (_: Exception) {
                    return
                }
                try {
                    store.updateDraft(rec.draftId, draft.draftRevision, candidate, tested = false)
                    synchronized(recordingLock) {
                        if (activeRecording === rec) rec.lastStepLabel = stepLabel
                    }
                } catch (_: Exception) {
                }
            }
            "scroll" -> {
                val dir = try {
                    ShortcutDefinition.ScrollDirection.fromWire(event.optString("direction", "forward"))
                } catch (_: Exception) {
                    ShortcutDefinition.ScrollDirection.FORWARD
                }
                val scrollKey = "$selectorKey:${dir.wire}"
                synchronized(recordingLock) {
                    if (activeRecording !== rec || rec.paused) return
                    if (rec.lastScrollKey == scrollKey && now - rec.lastScrollMs < 900L) {
                        rec.lastScrollMs = now
                        return
                    }
                    rec.lastScrollKey = scrollKey
                    rec.lastScrollMs = now
                }
                val stepLabel = if (dir == ShortcutDefinition.ScrollDirection.FORWARD) "Scroll down" else "Scroll up"
                val stepId = nextLiveStepId(rec, draft.definition.steps, "scroll")
                val step = ShortcutDefinition.Step.Scroll(
                    id = stepId,
                    label = stepLabel,
                    selector = selector,
                    direction = dir,
                    timeoutMs = stepTimeoutMs,
                    heal = true,
                )
                appendLiveStep(rec, draft, step, stepLabel)
            }
            "text" -> {
                // Coalesce consecutive edits on the exact same text field regardless of typing pauses.
                if (prevStep is ShortcutDefinition.Step.SetText &&
                    ShortcutJson.canonicalize(prevStep.selector.toJson()) == selectorKey
                ) {
                    synchronized(recordingLock) {
                        if (activeRecording === rec) {
                            rec.lastTextKey = selectorKey
                            rec.lastTextMs = now
                        }
                    }
                    return
                }
                synchronized(recordingLock) {
                    if (activeRecording !== rec || rec.paused) return
                    rec.lastTextKey = selectorKey
                    rec.lastTextMs = now
                }
                val fieldLabel = event.optString("label").trim().ifEmpty { "text field" }.take(32)
                val autoSubmit = event.optBoolean("autoSubmit", false)
                val existingInputs = draft.definition.inputs.toMutableMap()
                var inputName: String
                synchronized(recordingLock) {
                    do {
                        rec.inputSeq++
                        inputName = "input_${rec.inputSeq}"
                    } while (inputName in existingInputs)
                }
                existingInputs[inputName] = ShortcutDefinition.InputSpec(
                    type = "string",
                    label = "Text for $fieldLabel",
                )
                val stepLabel = "Type into $fieldLabel"
                val stepId = nextLiveStepId(rec, draft.definition.steps, "type")
                val step = ShortcutDefinition.Step.SetText(
                    id = stepId,
                    label = stepLabel,
                    selector = selector,
                    input = inputName,
                    timeoutMs = stepTimeoutMs,
                    submit = autoSubmit,
                    heal = true,
                )
                val candidate = try {
                    ShortcutDefinition.fromJson(
                        draft.definition.copy(inputs = existingInputs, steps = draft.definition.steps + step).toPortableJson(),
                    )
                } catch (_: Exception) {
                    return
                }
                try {
                    store.updateDraft(rec.draftId, draft.draftRevision, candidate, tested = false)
                    synchronized(recordingLock) {
                        if (activeRecording === rec) rec.lastStepLabel = stepLabel
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun nextLiveStepId(
        rec: ActiveRecording,
        existingSteps: List<ShortcutDefinition.Step>,
        prefix: String,
    ): String {
        val used = existingSteps.map { it.id }.toHashSet()
        synchronized(recordingLock) {
            while (true) {
                rec.stepSeq++
                val candidate = "${prefix}_${rec.stepSeq}"
                if (candidate !in used) return candidate
            }
        }
    }

    private fun appendLiveStep(
        rec: ActiveRecording,
        draft: ShortcutStore.DraftRecord,
        step: ShortcutDefinition.Step,
        stepLabel: String,
    ) {
        val candidate = try {
            ShortcutDefinition.fromJson(
                draft.definition.copy(steps = draft.definition.steps + step).toPortableJson(),
            )
        } catch (_: Exception) {
            return
        }
        try {
            store.updateDraft(rec.draftId, draft.draftRevision, candidate, tested = false)
            synchronized(recordingLock) {
                if (activeRecording === rec) rec.lastStepLabel = stepLabel
            }
        } catch (_: Exception) {
        }
    }

    private fun recordingsPreview(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("recordingId"))
        val recordingId = requireUuid(input, "recordingId")
        val rec = requireActiveRecording(recordingId)
        val lease = rec.lease ?: throw IOException("INVALID_ARGUMENT")
        val deadline = env.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        env.checkStandaloneLease(lease, rec.packageName, deadline)
        touchRecording(rec)
        return JSONObject()
            .put("recordingId", rec.recordingId)
            .put("draftId", rec.draftId)
            .put("lease", leaseToJson(lease))
    }

    private fun recordingsInspect(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("recordingId"))
        val recordingId = requireUuid(input, "recordingId")
        val rec = requireActiveRecording(recordingId)
        val deadline = env.nanoTime() + TimeUnit.SECONDS.toNanos(OBSERVATION_LIMIT_MS)

        val snapResult = if (rec.liveMode) {
            val watcher = rec.liveWatcher ?: throw IOException("UI_INSPECT_UNAVAILABLE")
            val expected = if (rec.appBound) rec.packageName else ""
            watcher.inspect(expected, deadline)
        } else {
            val lease = rec.lease ?: throw IOException("UI_INSPECT_UNAVAILABLE")
            env.withStandaloneInput(lease, rec.packageName, deadline) {
                val target = recorderTarget(rec)
                env.uiBackend.snapshot(target, deadline, includeActions = true)
            }
        }

        val now = env.clockMs()
        val expiresAtMs = now + env.selectionTokenTtlMs
        val tokenRows = JSONArray()
        synchronized(recordingLock) {
            if (activeRecording !== rec) throw IOException("RECORDING_NOT_FOUND")
            // Every new inspection invalidates all prior selection tokens.
            rec.invalidateTokens()
            touchRecordingLocked(rec)
            for (node in snapResult.snapshot.nodes) {
                val eligibleOps = eligibleOpsForNode(node)
                if (eligibleOps.isEmpty()) continue
                val token = UUID.randomUUID().toString()
                rec.tokens[token] = SelectionTokenEntry(
                    token = token,
                    nodeId = node.id,
                    windowId = snapResult.snapshot.windowId,
                    snapshot = snapResult.snapshot,
                    expiresAtMs = expiresAtMs,
                )
                val readFields = JSONArray()
                val previewValues = JSONObject()
                for (rf in node.eligibleReadFields()) {
                    readFields.put(rf.wire)
                    node.readValue(rf)?.let { previewValues.put(rf.wire, it) }
                }
                tokenRows.put(
                    JSONObject()
                        .put("token", token)
                        .put("nodeId", node.id)
                        .put("eligibleOps", JSONArray(eligibleOps))
                        .put("readFields", readFields)
                        .put("previewValues", previewValues)
                        .put("bounds", node.bounds.toJson()),
                )
            }
        }
        return JSONObject()
            .put("recordingId", rec.recordingId)
            .put("snapshot", snapResult.rawInspectJson)
            .put("tokens", tokenRows)
            .put("expiresAtMs", expiresAtMs)
    }

    private fun recordingsStep(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("recordingId", "draftRevision", "requestId", "step"))
        val recordingId = requireUuid(input, "recordingId")
        val draftRevision = ShortcutJson.requirePositiveInt(input, "draftRevision")
        val requestId = requireUuid(input, "requestId")
        val stepObj = ShortcutJson.requireObject(input, "step")
        val rec = requireActiveRecording(recordingId)

        val requestDigest = store.requestDigest(
            ShortcutJson.canonicalize(
                JSONObject()
                    .put("recordingId", recordingId)
                    .put("draftRevision", draftRevision)
                    .put("step", stepObj),
            ),
        )
        synchronized(recordingLock) {
            val prev = rec.stepRequests[requestId]
            if (prev != null) {
                if (prev.digest != requestDigest) throw IOException("REQUEST_ID_CONFLICT")
                return JSONObject(prev.response.toString())
            }
        }

        val draft = store.getDraft(rec.draftId) ?: throw IOException("DRAFT_NOT_FOUND")
        if (draft.draftRevision != draftRevision) throw IOException("REVISION_CHANGED")

        val op = ShortcutJson.requireString(stepObj, "op")
        val stepId = ShortcutJson.requireString(stepObj, "id")
        if (!ShortcutJson.isIdentifier(stepId)) throw IOException("INVALID_ARGUMENT")
        val hasToken = stepObj.has("targetToken")
        val hasExplicitSelector = stepObj.has("selector")
        if (!hasToken && !hasExplicitSelector) throw IOException("INVALID_ARGUMENT")

        val deadline = env.nanoTime() + TimeUnit.SECONDS.toNanos(OBSERVATION_LIMIT_MS)
        val excludedReadField = if (op == ShortcutDefinition.OP_READ) {
            ShortcutDefinition.ReadField.fromWire(ShortcutJson.requireString(stepObj, "field"))
        } else null

        var sampleInput: String? = null
        try {
            val resolvedSelector: ShortcutDefinition.Selector
            var storesTextOrDesc: Boolean
            val chosenTokenEntry: SelectionTokenEntry?

            if (hasToken) {
                val tokenStr = ShortcutJson.requireString(stepObj, "targetToken")
                chosenTokenEntry = synchronized(recordingLock) {
                    if (activeRecording !== rec) throw IOException("RECORDING_NOT_FOUND")
                    val entry = rec.tokens[tokenStr] ?: throw IOException("TARGET_STALE")
                    if (env.clockMs() >= entry.expiresAtMs) {
                        rec.tokens.remove(tokenStr)
                        throw IOException("TARGET_STALE")
                    }
                    entry
                }
            } else {
                chosenTokenEntry = null
            }

            if (hasExplicitSelector) {
                resolvedSelector = ShortcutDefinition.parseSelector(ShortcutJson.requireObject(stepObj, "selector"))
                storesTextOrDesc = resolvedSelector.storesTextOrDescription()
                // Validate selector is unique on a fresh snapshot.
                val fresh = snapshotRecording(rec, deadline)
                if (fresh.truncated) throw IOException("SNAPSHOT_INCOMPLETE")
                if (chosenTokenEntry != null && fresh.packageName != chosenTokenEntry.snapshot.packageName) {
                    throw IOException("TARGET_STALE")
                }
                val matches = ShortcutMatcher.findMatches(fresh, resolvedSelector)
                if (matches.isEmpty()) throw IOException("TARGET_STALE")
                if (matches.size > 1) throw IOException("TARGET_AMBIGUOUS")
            } else {
                val tokenEntry = chosenTokenEntry!!
                val targetNode = tokenEntry.snapshot.nodeById(tokenEntry.nodeId) ?: throw IOException("TARGET_STALE")
                val derived = ShortcutMatcher.deriveSelector(tokenEntry.snapshot, targetNode, excludedReadField)
                when (derived) {
                    is ShortcutMatcher.DerivedSelector.Unique -> {
                        resolvedSelector = derived.selector
                        storesTextOrDesc = derived.storesTextOrDescription
                    }
                    is ShortcutMatcher.DerivedSelector.Ambiguous -> {
                        throw AmbiguousSelectorException(derived.candidates)
                    }
                    is ShortcutMatcher.DerivedSelector.Unselectable -> {
                        throw IOException(derived.reason)
                    }
                }
                // Verify selector matches uniquely on a current live snapshot (same window).
                val fresh = snapshotRecording(rec, deadline)
                if (fresh.truncated) throw IOException("SNAPSHOT_INCOMPLETE")
                if (fresh.packageName != tokenEntry.snapshot.packageName) throw IOException("TARGET_STALE")
                val matches = ShortcutMatcher.findMatches(fresh, resolvedSelector)
                if (matches.isEmpty()) throw IOException("TARGET_STALE")
                if (matches.size > 1) throw IOException("TARGET_AMBIGUOUS")
            }

            val nextDefinition: ShortcutDefinition
            val resultStepJson: JSONObject

            when (op) {
                "addStopIf" -> {
                    ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "targetToken", "selector", "code"))
                    val code = ShortcutDefinition.StopCode.fromWire(ShortcutJson.requireString(stepObj, "code"))
                    val idx = draft.definition.steps.indexOfFirst { it.id == stepId }
                    if (idx <= 0) throw IOException("INVALID_ARGUMENT")
                    val updatedSteps = draft.definition.steps.toMutableList()
                    val guard = ShortcutDefinition.StopIf(resolvedSelector, code)
                    updatedSteps[idx] = updatedSteps[idx].withStopIfAppended(guard)
                    nextDefinition = draft.definition.copy(steps = updatedSteps)
                    resultStepJson = updatedSteps[idx].toJson()
                }
                "replaceTarget" -> {
                    ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "targetToken", "selector"))
                    val idx = draft.definition.steps.indexOfFirst { it.id == stepId }
                    if (idx <= 0) throw IOException("INVALID_ARGUMENT")
                    val updatedSteps = draft.definition.steps.toMutableList()
                    updatedSteps[idx] = updatedSteps[idx].withReplacedSelector(resolvedSelector)
                    nextDefinition = draft.definition.copy(steps = updatedSteps)
                    resultStepJson = updatedSteps[idx].toJson()
                }
                else -> {
                    val label = if (stepObj.has("label")) {
                        ShortcutDefinition.validateDisplayString(
                            ShortcutJson.requireString(stepObj, "label"),
                            ShortcutDefinition.MAX_LABEL_CODE_POINTS,
                        )
                    } else null
                    val timeoutMs = if (stepObj.has("timeoutMs")) {
                        ShortcutJson.requireInt(stepObj, "timeoutMs").also {
                            if (it < ShortcutDefinition.MIN_TIMEOUT_MS || it > ShortcutDefinition.MAX_TIMEOUT_MS) {
                                throw IOException("INVALID_ARGUMENT")
                            }
                        }
                    } else DEFAULT_STEP_TIMEOUT_MS

                    val newStep: ShortcutDefinition.Step = when (op) {
                        ShortcutDefinition.OP_WAIT_FOR -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "timeoutMs"))
                            ShortcutDefinition.Step.WaitFor(stepId, label, resolvedSelector, timeoutMs, heal = true)
                        }
                        ShortcutDefinition.OP_READ -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "field", "output", "timeoutMs"))
                            val field = excludedReadField!!
                            val output = ShortcutJson.requireString(stepObj, "output")
                            if (!ShortcutJson.isIdentifier(output)) throw IOException("INVALID_ARGUMENT")
                            ShortcutDefinition.Step.Read(stepId, label, resolvedSelector, field, output, timeoutMs, heal = true)
                        }
                        ShortcutDefinition.OP_CLICK -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "timeoutMs"))
                            ShortcutDefinition.Step.Click(stepId, label, resolvedSelector, timeoutMs, heal = true)
                        }
                        ShortcutDefinition.OP_SCROLL -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "direction", "timeoutMs"))
                            val dir = ShortcutDefinition.ScrollDirection.fromWire(ShortcutJson.requireString(stepObj, "direction"))
                            ShortcutDefinition.Step.Scroll(stepId, label, resolvedSelector, dir, timeoutMs, heal = true)
                        }
                        ShortcutDefinition.OP_SET_TEXT -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "input", "sampleInput", "timeoutMs"))
                            val inputName = ShortcutJson.requireString(stepObj, "input")
                            if (inputName !in draft.definition.inputs) throw IOException("INVALID_ARGUMENT")
                            sampleInput = ShortcutJson.requireString(stepObj, "sampleInput")
                            if (ShortcutJson.codePointCount(sampleInput) > ShortcutDefinition.MAX_INPUT_VALUE_CODE_POINTS) {
                                throw IOException("INVALID_ARGUMENT")
                            }
                            ShortcutDefinition.Step.SetText(stepId, label, resolvedSelector, inputName, timeoutMs, heal = true)
                        }
                        else -> throw IOException("INVALID_ARGUMENT")
                    }

                    // Validate complete resulting definition BEFORE executing any live app action!
                    val candidateSteps = draft.definition.steps + newStep
                    val candidateDef = ShortcutDefinition.fromJson(
                        draft.definition.copy(steps = candidateSteps).toPortableJson(),
                    )

                    // For action steps (click, scroll, setText) in BScreen mode, execute ONCE in
                    // the live preview and save the draft step ONLY after Android accepts it.
                    if (newStep.isAppInput() && !rec.liveMode) {
                        val lease = rec.lease ?: throw IOException("UI_INSPECT_UNAVAILABLE")
                        val actResult = env.withStandaloneInput(lease, rec.packageName, deadline) {
                            env.uiBackend.act(
                                target = recorderTarget(rec),
                                step = newStep,
                                inputValue = sampleInput,
                                deadlineNanos = deadline,
                            ) { _, _ ->
                                env.requireOwnerUnlocked(deadline)
                                env.checkStandaloneLease(lease, rec.packageName, deadline)
                                true
                            }
                        }
                        when (actResult) {
                            is AndroidUiAccess.ActResult.Acknowledged -> Unit
                            is AndroidUiAccess.ActResult.Pending -> throw IOException(actResult.timeoutCode)
                            is AndroidUiAccess.ActResult.Failed -> throw IOException(actResult.code)
                            is AndroidUiAccess.ActResult.OutcomeUnknown -> {
                                synchronized(recordingLock) { rec.invalidateTokens() }
                                throw IOException("ACTION_OUTCOME_UNKNOWN")
                            }
                        }
                    }

                    nextDefinition = candidateDef
                    resultStepJson = newStep.toJson()
                }
            }

            // Re-validate portable definition structurally and commit atomically.
            val validatedDef = ShortcutDefinition.fromJson(nextDefinition.toPortableJson())
            val updatedDraft = store.updateDraft(draft.draftId, draftRevision, validatedDef, tested = false)

            val response = JSONObject()
                .put("recordingId", rec.recordingId)
                .put("draftId", updatedDraft.draftId)
                .put("draftRevision", updatedDraft.draftRevision)
                .put("step", resultStepJson)
                .put("storesTextOrDescription", storesTextOrDesc)
                .put("definition", updatedDraft.definition.toPortableJson())

            synchronized(recordingLock) {
                if (activeRecording === rec) {
                    rec.stepRequests[requestId] = StepReplayRecord(requestDigest, response)
                    // Action steps mutated the UI, so invalidate stale tokens.
                    if (op in setOf(ShortcutDefinition.OP_CLICK, ShortcutDefinition.OP_SCROLL, ShortcutDefinition.OP_SET_TEXT)) {
                        rec.invalidateTokens()
                    }
                    touchRecordingLocked(rec)
                }
            }
            return response
        } finally {
            sampleInput = null
        }
    }

    private fun recordingsExplore(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("recordingId", "input"))
        val recordingId = requireUuid(input, "recordingId")
        val gesture = ShortcutJson.requireObject(input, "input")
        val rec = requireActiveRecording(recordingId)
        val lease = rec.lease ?: throw IOException("INVALID_ARGUMENT")
        val deadline = env.nanoTime() + TimeUnit.SECONDS.toNanos(OBSERVATION_LIMIT_MS)

        env.sendExploreInput(lease, rec.packageName, gesture, deadline)
        store.markDraftUntested(rec.draftId)
        synchronized(recordingLock) {
            if (activeRecording === rec) {
                rec.invalidateTokens()
                touchRecordingLocked(rec)
            }
        }
        return JSONObject()
            .put("recordingId", rec.recordingId)
            .put("draftId", rec.draftId)
            .put("applied", true)
    }

    private fun recordingsDrafts(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("cursor"))
        val cursor = ShortcutJson.optionalString(input, "cursor")
        val (items, nextCursor) = store.listDrafts(cursor)
        val arr = JSONArray()
        for (draft in items) arr.put(draft.toSummaryJson())
        val res = JSONObject().put("drafts", arr)
        if (nextCursor != null) res.put("nextCursor", nextCursor)
        return res
    }

    private fun recordingsCreateDraft(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("shortcutId", "revision"))
        val shortcutId = requireUuid(input, "shortcutId")
        val revision = ShortcutJson.requirePositiveInt(input, "revision")
        val record = store.getShortcut(shortcutId) ?: throw IOException("SHORTCUT_NOT_FOUND")
        if (record.revision != revision) throw IOException("REVISION_CHANGED")
        val draft = store.createDraft(
            definition = record.definition,
            sourceShortcutId = shortcutId,
            sourceRevision = revision,
        )
        return draft.toFullJson()
    }

    private fun recordingsGet(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("draftId"))
        val draftId = requireUuid(input, "draftId")
        val draft = store.getDraft(draftId) ?: throw IOException("DRAFT_NOT_FOUND")
        return draft.toFullJson()
    }

    private fun recordingsUpdate(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("draftId", "ifRevision", "definition"))
        val draftId = requireUuid(input, "draftId")
        val ifRevision = ShortcutJson.requirePositiveInt(input, "ifRevision")
        val defObj = ShortcutJson.requireObject(input, "definition")
        val definition = ShortcutDefinition.fromJson(defObj)
        val updated = store.updateDraft(draftId, ifRevision, definition, tested = false)
        return updated.toFullJson()
    }

    private fun recordingsEnd(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("recordingId"))
        val recordingId = requireUuid(input, "recordingId")
        return endRecordingInternal(recordingId)
    }

    private fun endRecordingInternal(recordingId: String): JSONObject {
        val rec: ActiveRecording
        synchronized(recordingLock) {
            endedRecordings[recordingId]?.let { return JSONObject(it.toString()) }
            val current = activeRecording
            if (current == null || current.recordingId != recordingId) {
                throw IOException("RECORDING_NOT_FOUND")
            }
            rec = current
            rec.idleTask?.cancel(false)
            rec.invalidateTokens()
            activeRecording = null
        }

        val cleanupState = if (rec.liveMode) {
            try {
                rec.liveWatcher?.close()
            } catch (_: Exception) {
            }
            rec.liveWatcher = null
            sidekick.resumeAfterLiveRecording()
            ShortcutStore.CLEANUP_RELEASED
        } else {
            val lease = rec.lease
            val released = if (lease != null) {
                env.releaseStandalone(
                    lease.subjectId(),
                    lease.screenKey(),
                    lease.generation(),
                    lease.allocationId(),
                )
            } else true
            if (released) ShortcutStore.CLEANUP_RELEASED else ShortcutStore.CLEANUP_FAILED
        }

        val discardedEmpty = rec.liveMode && !rec.appBound
        val draft = try {
            store.setDraftRecording(rec.draftId, null, null)
        } catch (_: IOException) {
            store.clearActiveRecordingLease(recordingId)
            null
        }
        if (discardedEmpty && draft != null) {
            try {
                store.discardDraft(draft.draftId, draft.draftRevision)
            } catch (_: Exception) {
            }
        }
        val receipt = JSONObject()
            .put("recordingId", recordingId)
            .put("draftId", rec.draftId)
            .put("draftRevision", draft?.draftRevision ?: 1)
            .put("cleanupState", cleanupState)
            .put("discarded", discardedEmpty)
        synchronized(recordingLock) {
            endedRecordings[recordingId] = receipt
            while (endedRecordings.size > 64) {
                val oldest = endedRecordings.keys.iterator().next()
                endedRecordings.remove(oldest)
            }
        }
        return JSONObject(receipt.toString())
    }

    private fun recordingsDiscard(input: JSONObject): JSONObject {
        ShortcutJson.requireOnlyKeys(input, setOf("draftId", "ifRevision"))
        val draftId = requireUuid(input, "draftId")
        val ifRevision = ShortcutJson.requirePositiveInt(input, "ifRevision")
        store.discardDraft(draftId, ifRevision)
        return JSONObject().put("discarded", true).put("draftId", draftId)
    }

    // ---- Recording helpers ----

    class AmbiguousSelectorException(val candidates: List<ShortcutDefinition.Selector>) :
        IOException("TARGET_AMBIGUOUS")

    private fun requireActiveRecording(recordingId: String): ActiveRecording = synchronized(recordingLock) {
        val current = activeRecording
        if (current == null || current.recordingId != recordingId) {
            throw IOException("RECORDING_NOT_FOUND")
        }
        current
    }

    private fun touchRecording(rec: ActiveRecording) = synchronized(recordingLock) {
        if (activeRecording === rec) touchRecordingLocked(rec)
    }

    private fun touchRecordingLocked(rec: ActiveRecording) {
        rec.lastActivityMs = env.clockMs()
        scheduleRecordingIdleLocked(rec)
    }

    private fun scheduleRecordingIdleLocked(rec: ActiveRecording) {
        rec.idleTask?.cancel(false)
        rec.idleTask = scheduler.schedule(
            {
                try {
                    endRecordingInternal(rec.recordingId)
                } catch (_: Exception) {
                }
            },
            env.recordingIdleMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun snapshotRecording(rec: ActiveRecording, deadlineNanos: Long): ShortcutMatcher.Snapshot {
        if (rec.liveMode) {
            val watcher = rec.liveWatcher ?: throw IOException("UI_INSPECT_UNAVAILABLE")
            val expected = if (rec.appBound) rec.packageName else ""
            return watcher.inspect(expected, deadlineNanos).snapshot
        }
        val lease = rec.lease ?: throw IOException("UI_INSPECT_UNAVAILABLE")
        return env.withStandaloneInput(lease, rec.packageName, deadlineNanos) {
            env.uiBackend.snapshot(recorderTarget(rec), deadlineNanos, includeActions = true).snapshot
        }
    }

    private fun recorderTarget(rec: ActiveRecording): AndroidUiAccess.Target.RecorderSession {
        val lease = rec.lease ?: throw IOException("UI_INSPECT_UNAVAILABLE")
        return AndroidUiAccess.Target.RecorderSession(
            subjectId = lease.subjectId(),
            recordingId = rec.recordingId,
            screenKey = lease.screenKey(),
            generation = lease.generation(),
            allocationId = lease.allocationId(),
            displayId = lease.displayId(),
            userId = lease.userId(),
            controlRevision = lease.controlRevision(),
            policyRevision = lease.policyRevision(),
            expectedPackage = rec.packageName,
        )
    }

    private fun eligibleOpsForNode(node: ShortcutMatcher.UiNode): List<String> {
        val ops = ArrayList<String>(6)
        ops.add(ShortcutDefinition.OP_WAIT_FOR)
        if (node.eligibleReadFields().isNotEmpty()) ops.add(ShortcutDefinition.OP_READ)
        if (node.enabled && node.supportsClick) ops.add(ShortcutDefinition.OP_CLICK)
        if (node.enabled && (node.supportsScrollForward || node.supportsScrollBackward)) {
            ops.add(ShortcutDefinition.OP_SCROLL)
        }
        if (node.enabled && node.editable && node.supportsSetText) ops.add(ShortcutDefinition.OP_SET_TEXT)
        return ops
    }

    private fun leaseToJson(lease: DedicatedScreens.StandaloneLease): JSONObject = JSONObject()
        .put("subjectId", lease.subjectId())
        .put("subjectKind", lease.subjectKind().name)
        .put("screenKey", lease.screenKey())
        .put("generation", lease.generation())
        .put("allocationId", lease.allocationId())
        .put("displayId", lease.displayId())
        .put("userId", lease.userId())
        .put("controlRevision", lease.controlRevision())
        .put("mirrorSocket", lease.mirrorSocket())

    private fun requireUuid(obj: JSONObject, key: String): String {
        val value = ShortcutJson.requireString(obj, key)
        if (!ShortcutJson.isLowercaseUuid(value)) throw IOException("INVALID_ARGUMENT")
        return value
    }
}

/** Parses the shell outputs the device environment reads. Unreadable values are null. */
internal object ShortcutDeviceSignals {
    /** `dumpsys battery` -> (level 0..100, charging). */
    fun parseBattery(output: String): Pair<Int?, Boolean?> {
        var level: Int? = null
        var charging: Boolean? = null
        for (rawLine in output.lines()) {
            val line = rawLine.trim()
            val value = line.substringAfter(':', "").trim()
            when {
                line.startsWith("level:") -> level = value.toIntOrNull()?.takeIf { it in 0..100 }
                line.startsWith("status:") -> when (value.toIntOrNull()) {
                    // BatteryManager.BATTERY_STATUS_CHARGING / _FULL
                    2, 5 -> charging = true
                    // _DISCHARGING / _NOT_CHARGING
                    3, 4 -> if (charging == null) charging = false
                }
                line.startsWith("AC powered:") || line.startsWith("USB powered:") ||
                    line.startsWith("Wireless powered:") || line.startsWith("Dock powered:") -> when (value) {
                    "true" -> charging = true
                    "false" -> if (charging == null) charging = false
                }
            }
        }
        return level to charging
    }

    /** `cmd wifi status` -> connected to a network, or null when the output is not recognised. */
    fun parseWifiStatus(output: String): Boolean? {
        val lines = output.lines().map { it.trim() }
        return when {
            lines.any { it.startsWith("Wifi is connected to") } -> true
            lines.any { it == "Wifi is not connected" || it == "Wifi is disabled" } -> false
            else -> null
        }
    }
}

/**
 * A Shortcut error with a machine-readable [reason] and a user-facing [detail], returned next to
 * the error code (`{ok:false,code,reason,message}`) so callers can say what to fix.
 */
internal class ShortcutFailure(code: String, val reason: String, val detail: String) : IOException(code)
