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
        )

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
    private val recordingLock = Any()
    private var activeRecording: ActiveRecording? = null
    private val endedRecordings = LinkedHashMap<String, JSONObject>()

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
    }

    /** Called on device lock or Android user change: clears all memory-only outputs and cancels active runs. */
    fun onOwnerUnavailable() {
        store.clearAllCachedOutputs()
        for (run in activeRuns.values) run.requestCancel()
    }

    /** Called when workspace policy blocks packages: evicts cached outputs and cancels affected runs. */
    fun onPackagesBlocked(blockedPackages: Set<String>) {
        if (blockedPackages.isEmpty()) return
        store.evictOutputsForPackages(blockedPackages)
        for (run in activeRuns.values) {
            val receipt = store.getReceipt(run.runId)
            if (receipt != null && receipt.packageName in blockedPackages) {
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

        // Verify target app is installed and launchable before publishing.
        env.requireLaunchableApp(definition.packageName, definition.normalizedComponent)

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

    // ---- Standalone Run Execution ----

    private fun launchStandaloneAsync(receipt: ShortcutStore.RunReceipt, inputs: MutableMap<String, String>) {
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
            var lease: DedicatedScreens.StandaloneLease? = null
            var lastCompletedStepId: String? = null
            var currentStepId: String? = null
            var interactionStatus = ShortcutStore.INTERACTION_NONE
            val collectedOutputs = LinkedHashMap<String, ShortcutStore.CapturedOutput>()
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
                val launchStep = def.steps[0]
                currentStepId = launchStep.id
                run.totalSteps = def.steps.size
                run.currentStepIndex = 1
                run.currentStepId = launchStep.id
                run.currentStepLabel = "Opening ${def.title}"
                checkRunActive(run, runDeadlineNanos)
                env.requireOwnerUnlocked(runDeadlineNanos)
                val meta = env.requireLaunchableApp(def.packageName, def.normalizedComponent)
                checkRunActive(run, runDeadlineNanos)

                // Single admission attempt; workspace errors preserved in receipt.
                lease = env.launchStandalone(
                    subjectId = receipt.runId,
                    subjectKind = DedicatedScreens.SubjectKind.SHORTCUT_RUN,
                    packageName = def.packageName,
                    normalizedComponent = def.normalizedComponent,
                    label = meta.label,
                )
                val boundLease = lease
                run.lease = boundLease
                store.updateReceipt(receipt.runId) { cur ->
                    cur.copy(
                        leaseScreenKey = boundLease.screenKey(),
                        leaseGeneration = boundLease.generation(),
                        leaseAllocationId = boundLease.allocationId(),
                        lastCompletedStepId = launchStep.id,
                    )
                }
                lastCompletedStepId = launchStep.id

                val target = AndroidUiAccess.Target.StandaloneShortcut(
                    subjectId = boundLease.subjectId(),
                    screenKey = boundLease.screenKey(),
                    generation = boundLease.generation(),
                    allocationId = boundLease.allocationId(),
                    displayId = boundLease.displayId(),
                    userId = boundLease.userId(),
                    controlRevision = boundLease.controlRevision(),
                    policyRevision = boundLease.policyRevision(),
                    expectedPackage = def.packageName,
                )

                for (index in 1 until def.steps.size) {
                    val step = def.steps[index]
                    currentStepId = step.id
                    run.currentStepIndex = index + 1
                    run.currentStepId = step.id
                    run.currentStepLabel = step.label ?: step.id
                    checkRunActive(run, runDeadlineNanos)
                    val outcome = executeStep(
                        run = run,
                        runId = receipt.runId,
                        target = target,
                        step = step,
                        inputs = inputs,
                        runDeadlineNanos = runDeadlineNanos,
                        withInputLock = { deadline, block ->
                            env.withStandaloneInput(boundLease, def.packageName, deadline, block)
                        },
                        recheckLease = { deadline ->
                            env.requireOwnerUnlocked(deadline)
                            env.checkStandaloneLease(boundLease, def.packageName, deadline)
                        },
                    )
                    if (outcome.interactionStatus != null) {
                        interactionStatus = outcome.interactionStatus
                    }
                    if (outcome.outputName != null && outcome.outputValue != null) {
                        collectedOutputs[outcome.outputName] = outcome.outputValue
                    }
                    lastCompletedStepId = step.id
                    store.updateReceipt(receipt.runId) { cur ->
                        cur.copy(
                            lastCompletedStepId = lastCompletedStepId,
                            interactionStatus = interactionStatus,
                            pendingDispatchStepId = null,
                        )
                    }
                }

                // Final owner + lease verification before publishing outputs atomically.
                checkRunActive(run, runDeadlineNanos)
                env.requireOwnerUnlocked(runDeadlineNanos)
                env.checkStandaloneLease(boundLease, def.packageName, runDeadlineNanos)
                val (_, committed) = store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = ShortcutStore.STATUS_SUCCEEDED,
                    lastCompletedStepId = lastCompletedStepId,
                    interactionStatus = interactionStatus,
                    outputs = collectedOutputs,
                )
                if (committed && receipt.kind == "test" && receipt.draftId != null && receipt.draftRevision != null) {
                    store.markDraftTested(receipt.draftId, receipt.draftRevision)
                }
            } catch (cancelled: CancelledException) {
                store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = ShortcutStore.STATUS_CANCELLED,
                    lastCompletedStepId = lastCompletedStepId,
                    interactionStatus = interactionStatus,
                )
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = if (run.cancelled.get()) ShortcutStore.STATUS_CANCELLED else ShortcutStore.STATUS_FAILED,
                    errorCode = if (run.cancelled.get()) null else "UI_INSPECT_UNAVAILABLE",
                    failedStepId = if (run.cancelled.get()) null else currentStepId,
                    lastCompletedStepId = lastCompletedStepId,
                    interactionStatus = interactionStatus,
                )
            } catch (unknown: UncertainOutcomeException) {
                interactionStatus = ShortcutStore.INTERACTION_UNKNOWN
                store.commitTerminal(
                    runId = receipt.runId,
                    terminalStatus = ShortcutStore.STATUS_FAILED,
                    errorCode = "ACTION_OUTCOME_UNKNOWN",
                    failedStepId = currentStepId,
                    lastCompletedStepId = lastCompletedStepId,
                    interactionStatus = ShortcutStore.INTERACTION_UNKNOWN,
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
                    failedStepId = if (terminalStatus == ShortcutStore.STATUS_CANCELLED) null else currentStepId,
                    lastCompletedStepId = lastCompletedStepId,
                    interactionStatus = interactionStatus,
                )
            } finally {
                // Always clear sensitive inputs from run memory immediately on completion.
                inputs.clear()
                run.lease = null
                activeRuns.remove(receipt.runId)
                // Standalone runs release their lease on every terminal path.
                val released = if (lease != null) {
                    val wasInterrupted = Thread.interrupted()
                    try {
                        env.releaseStandalone(
                            lease.subjectId(),
                            lease.screenKey(),
                            lease.generation(),
                            lease.allocationId(),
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
            var lastCompletedStepId: String? = null
            var currentStepId: String? = def.steps[0].id
            var interactionStatus = ShortcutStore.INTERACTION_NONE
            val collectedOutputs = LinkedHashMap<String, ShortcutStore.CapturedOutput>()
            return try {
                env.withTurnShortcut(
                    threadId = prepared.threadId,
                    turnId = prepared.turnId,
                    expectedPackage = def.packageName,
                    appInput = def.effect == ShortcutDefinition.Effect.APP_INPUT,
                    deadlineNanos = runDeadlineNanos,
                ) { lease, recheck ->
                    store.updateReceipt(runId) { cur ->
                        cur.copy(
                            leaseScreenKey = lease.screenKey(),
                            leaseGeneration = lease.generation(),
                            leaseAllocationId = lease.allocationId(),
                            lastCompletedStepId = def.steps[0].id,
                        )
                    }
                    lastCompletedStepId = def.steps[0].id
                    val target = AndroidUiAccess.Target.AgentWorkspace(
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

                    val recheckAll: (Long) -> Unit = { deadline ->
                        env.requireOwnerUnlocked(deadline)
                        requireTurnActive()
                        val latest = store.getShortcut(prepared.shortcutId)
                        if (latest == null || !latest.modelAllowed) throw IOException("MODEL_ACCESS_DISABLED")
                        try {
                            recheck()
                        } catch (wrapped: RuntimeException) {
                            val cause = wrapped.cause
                            if (cause is IOException) throw cause
                            if (cause is InterruptedException) throw cause
                            throw wrapped
                        }
                    }

                    for (index in 1 until def.steps.size) {
                        val step = def.steps[index]
                        currentStepId = step.id
                        checkRunActive(run, runDeadlineNanos)
                        recheckAll(runDeadlineNanos)
                        val outcome = executeStep(
                            run = run,
                            runId = runId,
                            target = target,
                            step = step,
                            inputs = prepared.inputs,
                            runDeadlineNanos = runDeadlineNanos,
                            withInputLock = { _, block -> block() }, // Turn child already holds screen input lock.
                            recheckLease = recheckAll,
                        )
                        if (outcome.interactionStatus != null) interactionStatus = outcome.interactionStatus
                        if (outcome.outputName != null && outcome.outputValue != null) {
                            collectedOutputs[outcome.outputName] = outcome.outputValue
                        }
                        lastCompletedStepId = step.id
                        store.updateReceipt(runId) { cur ->
                            cur.copy(
                                lastCompletedStepId = lastCompletedStepId,
                                interactionStatus = interactionStatus,
                                pendingDispatchStepId = null,
                            )
                        }
                    }

                    // Final check before publishing outputs to the model turn.
                    checkRunActive(run, runDeadlineNanos)
                    recheckAll(runDeadlineNanos)
                    val (terminal, _) = store.commitTerminal(
                        runId = runId,
                        terminalStatus = ShortcutStore.STATUS_SUCCEEDED,
                        lastCompletedStepId = lastCompletedStepId,
                        interactionStatus = interactionStatus,
                        outputs = collectedOutputs,
                    )
                    val (outputState, outputs) = store.readOutputsIfAvailable(runId, callerScope)
                    terminal.toPublicJson(
                        outputState,
                        if (outputState == ShortcutStore.OUTPUT_AVAILABLE) outputs else null,
                    )
                }
            } catch (cancelled: CancelledException) {
                val (terminal, _) = store.commitTerminal(
                    runId = runId,
                    terminalStatus = ShortcutStore.STATUS_CANCELLED,
                    lastCompletedStepId = lastCompletedStepId,
                    interactionStatus = interactionStatus,
                )
                terminal.toPublicJson(ShortcutStore.OUTPUT_NONE, null)
            } catch (unknown: UncertainOutcomeException) {
                val (terminal, _) = store.commitTerminal(
                    runId = runId,
                    terminalStatus = ShortcutStore.STATUS_FAILED,
                    errorCode = "ACTION_OUTCOME_UNKNOWN",
                    failedStepId = currentStepId,
                    lastCompletedStepId = lastCompletedStepId,
                    interactionStatus = ShortcutStore.INTERACTION_UNKNOWN,
                )
                terminal.toPublicJson(ShortcutStore.OUTPUT_NONE, null)
            } catch (failure: Exception) {
                val code = normalizeErrorCode(failure)
                val (terminal, _) = store.commitTerminal(
                    runId = runId,
                    terminalStatus = if (run.cancelled.get()) ShortcutStore.STATUS_CANCELLED else ShortcutStore.STATUS_FAILED,
                    errorCode = if (run.cancelled.get()) null else code,
                    failedStepId = if (run.cancelled.get()) null else currentStepId,
                    lastCompletedStepId = lastCompletedStepId,
                    interactionStatus = interactionStatus,
                )
                terminal.toPublicJson(ShortcutStore.OUTPUT_NONE, null)
            } finally {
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
    )

    private class CancelledException : Exception()
    private class UncertainOutcomeException : Exception()

    private fun checkRunActive(run: ActiveRun, runDeadlineNanos: Long) {
        if (run.cancelled.get() || Thread.currentThread().isInterrupted) throw CancelledException()
        if (env.nanoTime() >= runDeadlineNanos) throw IOException("RUN_TIMEOUT")
    }

    private fun executeStep(
        run: ActiveRun,
        runId: String,
        target: AndroidUiAccess.Target,
        step: ShortcutDefinition.Step,
        inputs: Map<String, String>,
        runDeadlineNanos: Long,
        withInputLock: (deadlineNanos: Long, block: () -> StepExecutionOutcome?) -> StepExecutionOutcome?,
        recheckLease: (deadlineNanos: Long) -> Unit,
    ): StepExecutionOutcome {
        val timeoutMs = step.stepTimeoutMs() ?: DEFAULT_STEP_TIMEOUT_MS
        val stepDeadlineNanos = minOf(
            env.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong()),
            runDeadlineNanos,
        )
        var lastPendingCode = "TARGET_NOT_FOUND"
        var sawPending = false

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

            val attemptOutcome = try {
                withInputLock(attemptDeadline) {
                    checkRunActive(run, runDeadlineNanos)
                    recheckLease(attemptDeadline)
                    when (step) {
                        is ShortcutDefinition.Step.WaitFor, is ShortcutDefinition.Step.Read -> {
                            val snap = env.uiBackend.snapshot(target, attemptDeadline, includeActions = false)
                            checkRunActive(run, runDeadlineNanos)
                            recheckLease(attemptDeadline)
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
                                    sawPending = true
                                    lastPendingCode = eval.timeoutCode
                                    null
                                }
                                is ShortcutMatcher.StepEvaluation.Failed -> throw IOException(eval.code)
                            }
                        }
                        is ShortcutDefinition.Step.Click,
                        is ShortcutDefinition.Step.Scroll,
                        is ShortcutDefinition.Step.SetText,
                        -> {
                            val inputVal = if (step is ShortcutDefinition.Step.SetText) inputs[step.input] else null
                            val actResult = env.uiBackend.act(
                                target = target,
                                step = step,
                                inputValue = inputVal,
                                deadlineNanos = attemptDeadline,
                            ) { _, _ ->
                                if (run.cancelled.get() || Thread.currentThread().isInterrupted) return@act false
                                if (env.nanoTime() >= stepDeadlineNanos) return@act false
                                recheckLease(attemptDeadline)
                                // Persist dispatch marker BEFORE Android action submission so restart recovery sees it.
                                val persisted = store.updateReceipt(runId) { cur ->
                                    if (cur.isTerminal || cur.status == ShortcutStore.STATUS_STOPPING) cur
                                    else cur.copy(pendingDispatchStepId = step.id)
                                }
                                persisted != null && !persisted.isTerminal &&
                                    persisted.status != ShortcutStore.STATUS_STOPPING && !run.cancelled.get()
                            }
                            when (actResult) {
                                is AndroidUiAccess.ActResult.Acknowledged -> {
                                    StepExecutionOutcome(interactionStatus = ShortcutStore.INTERACTION_ACKNOWLEDGED)
                                }
                                is AndroidUiAccess.ActResult.Pending -> {
                                    sawPending = true
                                    lastPendingCode = actResult.timeoutCode
                                    null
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
                        is ShortcutDefinition.Step.Launch -> StepExecutionOutcome()
                    }
                }
            } catch (e: IOException) {
                if (e.message == "UI_INSPECT_TIMEOUT" && sawPending && env.nanoTime() >= stepDeadlineNanos) {
                    throw IOException(if (env.nanoTime() >= runDeadlineNanos) "RUN_TIMEOUT" else lastPendingCode)
                }
                throw e
            }
            if (attemptOutcome != null) return attemptOutcome

            val remainingMs = TimeUnit.NANOSECONDS.toMillis(stepDeadlineNanos - env.nanoTime())
            if (remainingMs <= 0) {
                throw IOException(if (env.nanoTime() >= runDeadlineNanos) "RUN_TIMEOUT" else lastPendingCode)
            }
            Thread.sleep(minOf(env.pollIntervalMs, remainingMs))
        }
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
                            ShortcutDefinition.Step.WaitFor(stepId, label, resolvedSelector, timeoutMs)
                        }
                        ShortcutDefinition.OP_READ -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "field", "output", "timeoutMs"))
                            val field = excludedReadField!!
                            val output = ShortcutJson.requireString(stepObj, "output")
                            if (!ShortcutJson.isIdentifier(output)) throw IOException("INVALID_ARGUMENT")
                            ShortcutDefinition.Step.Read(stepId, label, resolvedSelector, field, output, timeoutMs)
                        }
                        ShortcutDefinition.OP_CLICK -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "timeoutMs"))
                            ShortcutDefinition.Step.Click(stepId, label, resolvedSelector, timeoutMs)
                        }
                        ShortcutDefinition.OP_SCROLL -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "direction", "timeoutMs"))
                            val dir = ShortcutDefinition.ScrollDirection.fromWire(ShortcutJson.requireString(stepObj, "direction"))
                            ShortcutDefinition.Step.Scroll(stepId, label, resolvedSelector, dir, timeoutMs)
                        }
                        ShortcutDefinition.OP_SET_TEXT -> {
                            ShortcutJson.requireOnlyKeys(stepObj, setOf("op", "id", "label", "targetToken", "selector", "input", "sampleInput", "timeoutMs"))
                            val inputName = ShortcutJson.requireString(stepObj, "input")
                            if (inputName !in draft.definition.inputs) throw IOException("INVALID_ARGUMENT")
                            sampleInput = ShortcutJson.requireString(stepObj, "sampleInput")
                            if (ShortcutJson.codePointCount(sampleInput) > ShortcutDefinition.MAX_INPUT_VALUE_CODE_POINTS) {
                                throw IOException("INVALID_ARGUMENT")
                            }
                            ShortcutDefinition.Step.SetText(stepId, label, resolvedSelector, inputName, timeoutMs)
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
