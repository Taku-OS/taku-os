package org.agentos.lab

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Per-user transactional store for Shortcut definitions, recording drafts, and 7-day run receipts,
 * plus the 5-minute memory-only output cache.
 *
 * Plain run inputs, output values, frame pixels, and inspect trees are strictly absent from all
 * durable files. Sensitive request fields are compared using a per-store HMAC-SHA256 digest.
 */
internal class ShortcutStore(
    private val rootDir: File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val PAGE_SIZE = 32
        const val RECEIPT_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
        const val OUTPUT_TTL_MS = 5L * 60L * 1000L

        const val STATUS_QUEUED = "queued"
        const val STATUS_RUNNING = "running"
        const val STATUS_STOPPING = "stopping"
        const val STATUS_SUCCEEDED = "succeeded"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELLED = "cancelled"

        const val INTERACTION_NONE = "none"
        const val INTERACTION_ACKNOWLEDGED = "acknowledged"
        const val INTERACTION_UNKNOWN = "unknown"

        const val CLEANUP_PENDING = "pending"
        const val CLEANUP_RELEASED = "released"
        const val CLEANUP_FAILED = "failed"
        const val CLEANUP_PARENT_OWNED = "parentOwned"

        const val OUTPUT_NONE = "none"
        const val OUTPUT_AVAILABLE = "available"
        const val OUTPUT_EXPIRED = "expired"

        val TERMINAL_STATUSES = setOf(STATUS_SUCCEEDED, STATUS_FAILED, STATUS_CANCELLED)
    }

    data class ShortcutRecord(
        val shortcutId: String,
        val revision: Int,
        val modelAllowed: Boolean,
        val definition: ShortcutDefinition,
        val createdAtMs: Long,
        val updatedAtMs: Long,
    ) {
        fun toSummaryJson(): JSONObject = JSONObject()
            .put("shortcutId", shortcutId)
            .put("revision", revision)
            .put("title", definition.title)
            .put("appId", definition.appId)
            .put("inputs", JSONArray(definition.inputNames))
            .put("outputs", JSONArray(definition.outputNames))
            .put("effect", definition.effect.wire)
            .put("modelAllowed", modelAllowed)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)

        fun toFullJson(): JSONObject = toSummaryJson().put("definition", definition.toPortableJson())

        fun toPersistedJson(): JSONObject = JSONObject()
            .put("shortcutId", shortcutId)
            .put("revision", revision)
            .put("modelAllowed", modelAllowed)
            .put("definition", definition.toPortableJson())
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
    }

    data class DraftRecord(
        val draftId: String,
        val draftRevision: Int,
        val sourceShortcutId: String?,
        val sourceRevision: Int?,
        val definition: ShortcutDefinition,
        val tested: Boolean,
        val activeRecordingId: String?,
        val updatedAtMs: Long,
    ) {
        fun toSummaryJson(): JSONObject = JSONObject()
            .put("draftId", draftId)
            .put("draftRevision", draftRevision)
            .put("title", definition.title)
            .put("appId", definition.appId)
            .put("effect", definition.effect.wire)
            .put("sourceShortcutId", sourceShortcutId ?: JSONObject.NULL)
            .put("sourceRevision", sourceRevision ?: JSONObject.NULL)
            .put("tested", tested)
            .put("recordingActive", activeRecordingId != null)
            .put("recordingId", activeRecordingId ?: JSONObject.NULL)
            .put("updatedAtMs", updatedAtMs)

        fun toFullJson(): JSONObject = toSummaryJson()
            .put("definition", definition.toPortableJson())
            .put("validation", JSONObject().put("valid", true).put("errors", JSONArray()))

        fun toPersistedJson(): JSONObject = JSONObject()
            .put("draftId", draftId)
            .put("draftRevision", draftRevision)
            .put("sourceShortcutId", sourceShortcutId ?: JSONObject.NULL)
            .put("sourceRevision", sourceRevision ?: JSONObject.NULL)
            .put("definition", definition.toPortableJson())
            .put("tested", tested)
            .put("activeRecordingId", activeRecordingId ?: JSONObject.NULL)
            .put("updatedAtMs", updatedAtMs)
    }

    data class CapturedOutput(
        val value: Any,
        val capturedAtMs: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("value", value)
            .put("capturedAtMs", capturedAtMs)
    }

    data class RunReceipt(
        val runId: String,
        val requestId: String,
        val callerScope: String,
        val requestDigest: String,
        val kind: String,
        val shortcutId: String?,
        val revision: Int?,
        val draftId: String?,
        val draftRevision: Int?,
        val title: String,
        val appId: String,
        val packageName: String,
        val effect: String,
        val status: String,
        val createdAtMs: Long,
        val startedAtMs: Long?,
        val finishedAtMs: Long?,
        val lastCompletedStepId: String?,
        val failedStepId: String?,
        val errorCode: String?,
        val interactionStatus: String,
        val pendingDispatchStepId: String?,
        val cleanupState: String,
        val leaseScreenKey: String?,
        val leaseGeneration: String?,
        val leaseAllocationId: String?,
        val hasOutputs: Boolean,
        val pinnedDefinition: ShortcutDefinition,
    ) {
        val isTerminal: Boolean get() = status in TERMINAL_STATUSES

        fun toPublicJson(outputState: String, outputs: Map<String, CapturedOutput>?): JSONObject {
            val obj = JSONObject()
                .put("runId", runId)
                .put("requestId", requestId)
                .put("kind", kind)
                .put("title", title)
                .put("appId", appId)
                .put("effect", effect)
                .put("status", status)
                .put("createdAtMs", createdAtMs)
                .put("startedAtMs", startedAtMs ?: JSONObject.NULL)
                .put("finishedAtMs", finishedAtMs ?: JSONObject.NULL)
                .put("lastCompletedStepId", lastCompletedStepId ?: JSONObject.NULL)
                .put("failedStepId", failedStepId ?: JSONObject.NULL)
                .put("errorCode", errorCode ?: JSONObject.NULL)
                .put("interactionStatus", interactionStatus)
                .put("cleanupState", cleanupState)
                .put("outputState", outputState)
            if (shortcutId != null) obj.put("shortcutId", shortcutId)
            if (revision != null) obj.put("revision", revision)
            if (draftId != null) obj.put("draftId", draftId)
            if (draftRevision != null) obj.put("draftRevision", draftRevision)
            if (outputs != null) {
                val outObj = JSONObject()
                for ((k, v) in outputs) outObj.put(k, v.toJson())
                obj.put("outputs", outObj)
            }
            return obj
        }

        fun toPersistedJson(): JSONObject = JSONObject()
            .put("runId", runId)
            .put("requestId", requestId)
            .put("callerScope", callerScope)
            .put("requestDigest", requestDigest)
            .put("kind", kind)
            .put("shortcutId", shortcutId ?: JSONObject.NULL)
            .put("revision", revision ?: JSONObject.NULL)
            .put("draftId", draftId ?: JSONObject.NULL)
            .put("draftRevision", draftRevision ?: JSONObject.NULL)
            .put("title", title)
            .put("appId", appId)
            .put("packageName", packageName)
            .put("effect", effect)
            .put("status", status)
            .put("createdAtMs", createdAtMs)
            .put("startedAtMs", startedAtMs ?: JSONObject.NULL)
            .put("finishedAtMs", finishedAtMs ?: JSONObject.NULL)
            .put("lastCompletedStepId", lastCompletedStepId ?: JSONObject.NULL)
            .put("failedStepId", failedStepId ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("interactionStatus", interactionStatus)
            .put("pendingDispatchStepId", pendingDispatchStepId ?: JSONObject.NULL)
            .put("cleanupState", cleanupState)
            .put("leaseScreenKey", leaseScreenKey ?: JSONObject.NULL)
            .put("leaseGeneration", leaseGeneration ?: JSONObject.NULL)
            .put("leaseAllocationId", leaseAllocationId ?: JSONObject.NULL)
            .put("hasOutputs", hasOutputs)
            .put("pinnedDefinition", pinnedDefinition.toPortableJson())
    }

    data class ActiveRecordingLease(
        val recordingId: String,
        val draftId: String,
        val screenKey: String,
        val generation: String,
        val allocationId: String,
    )

    data class AbandonedLease(
        val runId: String?,
        val recordingId: String?,
        val screenKey: String,
        val generation: String,
    )

    private data class CachedOutputs(
        val runId: String,
        val callerScope: String,
        val shortcutId: String?,
        val packageName: String,
        val outputs: Map<String, CapturedOutput>,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val shortcuts = LinkedHashMap<String, ShortcutRecord>()
    private val drafts = LinkedHashMap<String, DraftRecord>()
    private val receipts = LinkedHashMap<String, RunReceipt>()
    private val activeRecordingLeases = LinkedHashMap<String, ActiveRecordingLease>()
    private val outputCache = HashMap<String, CachedOutputs>()
    private val digestKey: ByteArray

    private val shortcutsFile = File(rootDir, "shortcuts.json")
    private val draftsFile = File(rootDir, "drafts.json")
    private val receiptsFile = File(rootDir, "receipts.json")
    private val recordingsFile = File(rootDir, "active-recordings.json")
    private val keyFile = File(rootDir, "digest.key")

    init {
        ensureDirectory()
        digestKey = loadOrCreateKey()
        loadAll()
    }

    fun requestDigest(canonicalPayload: String): String =
        ShortcutJson.hmacSha256Hex(digestKey, canonicalPayload)

    /**
     * Startup recovery: marks every non-terminal receipt `BROKER_RESTARTED` (promoting any
     * outstanding dispatch to `interactionStatus = "unknown"`), clears active recording flags on
     * drafts while preserving accepted draft steps, and returns abandoned hosts to reconcile.
     */
    fun recoverOnStartup(): List<AbandonedLease> = synchronized(lock) {
        val now = clockMs()
        val abandoned = ArrayList<AbandonedLease>()
        var receiptsDirty = false
        for ((runId, receipt) in receipts.entries.toList()) {
            if (!receipt.isTerminal) {
                val uncertainStep = receipt.pendingDispatchStepId
                val updated = receipt.copy(
                    status = STATUS_FAILED,
                    finishedAtMs = now,
                    failedStepId = uncertainStep ?: receipt.failedStepId,
                    errorCode = "BROKER_RESTARTED",
                    interactionStatus = if (uncertainStep != null) INTERACTION_UNKNOWN else receipt.interactionStatus,
                    pendingDispatchStepId = null,
                )
                receipts[runId] = updated
                receiptsDirty = true
                if (updated.leaseScreenKey != null && updated.leaseGeneration != null &&
                    updated.cleanupState != CLEANUP_PARENT_OWNED && updated.cleanupState != CLEANUP_RELEASED
                ) {
                    abandoned.add(
                        AbandonedLease(
                            runId = runId,
                            recordingId = null,
                            screenKey = updated.leaseScreenKey,
                            generation = updated.leaseGeneration,
                        ),
                    )
                }
            }
        }
        var draftsDirty = false
        for ((draftId, draft) in drafts.entries.toList()) {
            if (draft.activeRecordingId != null) {
                drafts[draftId] = draft.copy(activeRecordingId = null, updatedAtMs = now)
                draftsDirty = true
            }
        }
        for (rec in activeRecordingLeases.values) {
            abandoned.add(
                AbandonedLease(
                    runId = null,
                    recordingId = rec.recordingId,
                    screenKey = rec.screenKey,
                    generation = rec.generation,
                ),
            )
        }
        val hadActiveRecordings = activeRecordingLeases.isNotEmpty()
        activeRecordingLeases.clear()
        pruneExpiredReceiptsLocked(now)
        if (receiptsDirty) persistReceiptsLocked()
        if (draftsDirty) persistDraftsLocked()
        if (hadActiveRecordings) persistActiveRecordingsLocked()
        abandoned
    }

    // ---- Library CRUD ----

    fun listShortcuts(cursor: String?, modelAllowedOnly: Boolean = false): Pair<List<ShortcutRecord>, String?> =
        synchronized(lock) {
            val all = shortcuts.values
                .filter { !modelAllowedOnly || it.modelAllowed }
                .sortedWith(compareByDescending<ShortcutRecord> { it.updatedAtMs }.thenBy { it.shortcutId })
            paginate(all, cursor)
        }

    fun getShortcut(shortcutId: String): ShortcutRecord? = synchronized(lock) { shortcuts[shortcutId] }

    @Throws(IOException::class)
    fun saveShortcut(
        shortcutId: String?,
        ifRevision: Int?,
        definition: ShortcutDefinition,
        modelAllowed: Boolean?,
    ): Pair<ShortcutRecord, Boolean> = synchronized(lock) {
        val now = clockMs()
        if (shortcutId == null) {
            val id = java.util.UUID.randomUUID().toString()
            val record = ShortcutRecord(
                shortcutId = id,
                revision = 1,
                modelAllowed = modelAllowed ?: false,
                definition = definition,
                createdAtMs = now,
                updatedAtMs = now,
            )
            shortcuts[id] = record
            persistShortcutsLocked()
            return@synchronized record to false
        }
        val existing = shortcuts[shortcutId] ?: throw IOException("SHORTCUT_NOT_FOUND")
        if (ifRevision == null || existing.revision != ifRevision) {
            throw IOException("REVISION_CHANGED")
        }
        val nextModelAllowed = modelAllowed ?: existing.modelAllowed
        val modelRevoked = existing.modelAllowed && !nextModelAllowed
        val updated = existing.copy(
            revision = existing.revision + 1,
            modelAllowed = nextModelAllowed,
            definition = definition,
            updatedAtMs = now,
        )
        shortcuts[shortcutId] = updated
        persistShortcutsLocked()
        if (modelRevoked) evictModelOutputsForShortcutLocked(shortcutId)
        updated to modelRevoked
    }

    @Throws(IOException::class)
    fun deleteShortcut(shortcutId: String, ifRevision: Int): ShortcutRecord = synchronized(lock) {
        val existing = shortcuts[shortcutId] ?: throw IOException("SHORTCUT_NOT_FOUND")
        if (existing.revision != ifRevision) throw IOException("REVISION_CHANGED")
        shortcuts.remove(shortcutId)
        persistShortcutsLocked()
        evictModelOutputsForShortcutLocked(shortcutId)
        existing
    }

    // ---- Draft CRUD ----

    fun listDrafts(cursor: String?): Pair<List<DraftRecord>, String?> = synchronized(lock) {
        val all = drafts.values
            .sortedWith(compareByDescending<DraftRecord> { it.updatedAtMs }.thenBy { it.draftId })
        paginate(all, cursor)
    }

    fun getDraft(draftId: String): DraftRecord? = synchronized(lock) { drafts[draftId] }

    fun createDraft(
        definition: ShortcutDefinition,
        sourceShortcutId: String? = null,
        sourceRevision: Int? = null,
    ): DraftRecord = synchronized(lock) {
        val now = clockMs()
        val id = java.util.UUID.randomUUID().toString()
        val draft = DraftRecord(
            draftId = id,
            draftRevision = 1,
            sourceShortcutId = sourceShortcutId,
            sourceRevision = sourceRevision,
            definition = definition,
            tested = false,
            activeRecordingId = null,
            updatedAtMs = now,
        )
        drafts[id] = draft
        persistDraftsLocked()
        draft
    }

    @Throws(IOException::class)
    fun updateDraft(
        draftId: String,
        ifRevision: Int,
        definition: ShortcutDefinition,
        tested: Boolean = false,
    ): DraftRecord = synchronized(lock) {
        val existing = drafts[draftId] ?: throw IOException("DRAFT_NOT_FOUND")
        if (existing.draftRevision != ifRevision) throw IOException("REVISION_CHANGED")
        if (existing.activeRecordingId != null &&
            existing.definition.packageName != "org.taku.pending" &&
            existing.definition.normalizedComponent != definition.normalizedComponent
        ) {
            throw IOException("INVALID_ARGUMENT")
        }
        val updated = existing.copy(
            draftRevision = existing.draftRevision + 1,
            definition = definition,
            tested = tested,
            updatedAtMs = clockMs(),
        )
        drafts[draftId] = updated
        persistDraftsLocked()
        updated
    }

    fun markDraftTested(draftId: String, expectedRevision: Int) = synchronized(lock) {
        val existing = drafts[draftId] ?: return@synchronized
        if (existing.draftRevision != expectedRevision) return@synchronized
        if (!existing.tested) {
            drafts[draftId] = existing.copy(tested = true, updatedAtMs = clockMs())
            persistDraftsLocked()
        }
    }

    fun markDraftUntested(draftId: String) = synchronized(lock) {
        val existing = drafts[draftId] ?: return@synchronized
        if (existing.tested) {
            drafts[draftId] = existing.copy(tested = false, updatedAtMs = clockMs())
            persistDraftsLocked()
        }
    }

    fun setDraftRecording(
        draftId: String,
        recordingId: String?,
        lease: ActiveRecordingLease?,
    ): DraftRecord = synchronized(lock) {
        val existing = drafts[draftId] ?: throw IOException("DRAFT_NOT_FOUND")
        val updated = existing.copy(activeRecordingId = recordingId, updatedAtMs = clockMs())
        drafts[draftId] = updated
        if (recordingId != null && lease != null) {
            activeRecordingLeases[recordingId] = lease
        } else if (existing.activeRecordingId != null) {
            activeRecordingLeases.remove(existing.activeRecordingId)
        }
        persistDraftsLocked()
        persistActiveRecordingsLocked()
        updated
    }

    fun clearActiveRecordingLease(recordingId: String) = synchronized(lock) {
        if (activeRecordingLeases.remove(recordingId) != null) {
            persistActiveRecordingsLocked()
        }
    }

    @Throws(IOException::class)
    fun discardDraft(draftId: String, ifRevision: Int): DraftRecord = synchronized(lock) {
        val existing = drafts[draftId] ?: throw IOException("DRAFT_NOT_FOUND")
        if (existing.activeRecordingId != null) throw IOException("RECORDING_ACTIVE")
        if (existing.draftRevision != ifRevision) throw IOException("REVISION_CHANGED")
        drafts.remove(draftId)
        persistDraftsLocked()
        existing
    }

    // ---- Run Receipts & Idempotency ----

    /**
     * Checks duplicate `requestId` within the 7-day receipt window for the same caller scope.
     * MUST be called BEFORE validating current shortcut/draft revision so retries remain idempotent
     * across subsequent edits!
     */
    @Throws(IOException::class)
    fun findDuplicateRequest(callerScope: String, requestId: String, requestDigest: String): RunReceipt? =
        synchronized(lock) {
            val now = clockMs()
            pruneExpiredReceiptsLocked(now)
            val existing = receipts.values.firstOrNull {
                it.callerScope == callerScope && it.requestId == requestId
            } ?: return@synchronized null
            if (existing.requestDigest != requestDigest) {
                throw IOException("REQUEST_ID_CONFLICT")
            }
            existing
        }

    fun createReceipt(receipt: RunReceipt): RunReceipt = synchronized(lock) {
        pruneExpiredReceiptsLocked(clockMs())
        receipts[receipt.runId] = receipt
        persistReceiptsLocked()
        receipt
    }

    fun getReceipt(runId: String): RunReceipt? = synchronized(lock) {
        pruneExpiredReceiptsLocked(clockMs())
        receipts[runId]
    }

    fun listReceipts(shortcutId: String?, cursor: String?): Pair<List<RunReceipt>, String?> = synchronized(lock) {
        pruneExpiredReceiptsLocked(clockMs())
        val all = receipts.values
            .filter { shortcutId == null || it.shortcutId == shortcutId }
            .sortedWith(compareByDescending<RunReceipt> { it.createdAtMs }.thenByDescending { it.runId })
        paginate(all, cursor)
    }

    fun updateReceipt(runId: String, transform: (RunReceipt) -> RunReceipt): RunReceipt? = synchronized(lock) {
        val current = receipts[runId] ?: return@synchronized null
        val next = transform(current)
        if (next != current) {
            receipts[runId] = next
            persistReceiptsLocked()
        }
        next
    }

    /**
     * First-terminal-commit-wins transition. Returns `(updatedReceipt, committedTerminal)` where
     * `committedTerminal` is true only if this call transitioned from a non-terminal state.
     */
    fun commitTerminal(
        runId: String,
        terminalStatus: String,
        errorCode: String? = null,
        failedStepId: String? = null,
        lastCompletedStepId: String? = null,
        interactionStatus: String? = null,
        outputs: Map<String, CapturedOutput>? = null,
    ): Pair<RunReceipt, Boolean> = synchronized(lock) {
        val current = receipts[runId] ?: throw IOException("RUN_NOT_FOUND")
        if (current.isTerminal) return@synchronized current to false
        val now = clockMs()
        val hasOutputs = terminalStatus == STATUS_SUCCEEDED && !outputs.isNullOrEmpty()
        val next = current.copy(
            status = terminalStatus,
            finishedAtMs = now,
            errorCode = errorCode ?: current.errorCode,
            failedStepId = failedStepId ?: current.failedStepId,
            lastCompletedStepId = lastCompletedStepId ?: current.lastCompletedStepId,
            interactionStatus = interactionStatus ?: current.interactionStatus,
            pendingDispatchStepId = null,
            hasOutputs = hasOutputs,
        )
        receipts[runId] = next
        persistReceiptsLocked()
        if (hasOutputs) {
            outputCache[runId] = CachedOutputs(
                runId = runId,
                callerScope = next.callerScope,
                shortcutId = next.shortcutId,
                packageName = next.packageName,
                outputs = LinkedHashMap(outputs),
                expiresAtMs = now + OUTPUT_TTL_MS,
            )
        }
        next to true
    }

    fun readOutputsIfAvailable(runId: String, callerScope: String): Pair<String, Map<String, CapturedOutput>?> =
        synchronized(lock) {
            val now = clockMs()
            evictExpiredOutputsLocked(now)
            val receipt = receipts[runId] ?: throw IOException("RUN_NOT_FOUND")
            if (!receipt.hasOutputs || receipt.status != STATUS_SUCCEEDED) {
                return@synchronized OUTPUT_NONE to null
            }
            val cached = outputCache[runId]
            if (cached == null || now >= cached.expiresAtMs) {
                outputCache.remove(runId)
                return@synchronized OUTPUT_EXPIRED to null
            }
            if (cached.callerScope != callerScope && callerScope != "owner") {
                return@synchronized OUTPUT_EXPIRED to null
            }
            OUTPUT_AVAILABLE to cached.outputs
        }

    fun outputState(runId: String): String = synchronized(lock) {
        val now = clockMs()
        evictExpiredOutputsLocked(now)
        val receipt = receipts[runId] ?: return@synchronized OUTPUT_NONE
        if (!receipt.hasOutputs || receipt.status != STATUS_SUCCEEDED) return@synchronized OUTPUT_NONE
        val cached = outputCache[runId]
        if (cached != null && now < cached.expiresAtMs) OUTPUT_AVAILABLE else OUTPUT_EXPIRED
    }

    fun clearAllCachedOutputs() = synchronized(lock) { outputCache.clear() }

    fun evictOutputsForPackages(packages: Set<String>) = synchronized(lock) {
        if (packages.isEmpty()) return@synchronized
        outputCache.entries.removeIf { it.value.packageName in packages }
    }

    fun evictModelOutputsForShortcut(shortcutId: String) = synchronized(lock) {
        evictModelOutputsForShortcutLocked(shortcutId)
    }

    private fun evictModelOutputsForShortcutLocked(shortcutId: String) {
        outputCache.entries.removeIf {
            it.value.shortcutId == shortcutId && it.value.callerScope.startsWith("model:")
        }
    }

    private fun evictExpiredOutputsLocked(now: Long) {
        outputCache.entries.removeIf { now >= it.value.expiresAtMs }
    }

    private fun pruneExpiredReceiptsLocked(now: Long) {
        val cutoff = now - RECEIPT_RETENTION_MS
        val removed = receipts.entries.removeIf { it.value.isTerminal && it.value.createdAtMs < cutoff }
        if (removed) persistReceiptsLocked()
    }

    // ---- Pagination (opaque Base64 offset cursor) ----

    private fun <T> paginate(items: List<T>, cursor: String?): Pair<List<T>, String?> {
        val offset = if (cursor == null) 0 else decodeCursor(cursor)
        if (offset >= items.size) return emptyList<T>() to null
        val end = minOf(offset + PAGE_SIZE, items.size)
        val nextCursor = if (end < items.size) encodeCursor(end) else null
        return items.subList(offset, end) to nextCursor
    }

    private fun encodeCursor(offset: Int): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString("v1:$offset".toByteArray(StandardCharsets.UTF_8))

    private fun decodeCursor(cursor: String): Int {
        if (cursor.isEmpty() || cursor.length > 64) throw IOException("INVALID_ARGUMENT")
        val decoded = try {
            String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            throw IOException("INVALID_ARGUMENT")
        }
        if (!decoded.startsWith("v1:")) throw IOException("INVALID_ARGUMENT")
        val offset = decoded.substring(3).toIntOrNull() ?: throw IOException("INVALID_ARGUMENT")
        if (offset < 0) throw IOException("INVALID_ARGUMENT")
        return offset
    }

    // ---- Atomic persistence ----

    private fun ensureDirectory() {
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            throw IOException("Could not create shortcut store directory")
        }
        rootDir.setReadable(false, false)
        rootDir.setWritable(false, false)
        rootDir.setExecutable(false, false)
        rootDir.setReadable(true, true)
        rootDir.setWritable(true, true)
        rootDir.setExecutable(true, true)
    }

    private fun loadOrCreateKey(): ByteArray {
        if (keyFile.isFile) {
            val bytes = readBytes(keyFile, 128)
            if (bytes.size == 32) return bytes
        }
        val key = ByteArray(32)
        SecureRandom().nextBytes(key)
        writeAtomic(keyFile, key)
        return key
    }

    private fun loadAll() {
        if (shortcutsFile.isFile) {
            val arr = JSONArray(String(readBytes(shortcutsFile, 4 * 1024 * 1024), StandardCharsets.UTF_8))
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val rec = ShortcutRecord(
                    shortcutId = obj.getString("shortcutId"),
                    revision = obj.getInt("revision"),
                    modelAllowed = obj.optBoolean("modelAllowed", false),
                    definition = ShortcutDefinition.fromJson(obj.getJSONObject("definition")),
                    createdAtMs = obj.getLong("createdAtMs"),
                    updatedAtMs = obj.getLong("updatedAtMs"),
                )
                shortcuts[rec.shortcutId] = rec
            }
        }
        if (draftsFile.isFile) {
            val arr = JSONArray(String(readBytes(draftsFile, 4 * 1024 * 1024), StandardCharsets.UTF_8))
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val rec = DraftRecord(
                    draftId = obj.getString("draftId"),
                    draftRevision = obj.getInt("draftRevision"),
                    sourceShortcutId = if (obj.isNull("sourceShortcutId")) null else obj.getString("sourceShortcutId"),
                    sourceRevision = if (obj.isNull("sourceRevision")) null else obj.getInt("sourceRevision"),
                    definition = ShortcutDefinition.fromJson(obj.getJSONObject("definition")),
                    tested = obj.optBoolean("tested", false),
                    activeRecordingId = if (obj.isNull("activeRecordingId")) null else obj.getString("activeRecordingId"),
                    updatedAtMs = obj.getLong("updatedAtMs"),
                )
                drafts[rec.draftId] = rec
            }
        }
        if (receiptsFile.isFile) {
            val arr = JSONArray(String(readBytes(receiptsFile, 8 * 1024 * 1024), StandardCharsets.UTF_8))
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val rec = RunReceipt(
                    runId = obj.getString("runId"),
                    requestId = obj.getString("requestId"),
                    callerScope = obj.getString("callerScope"),
                    requestDigest = obj.getString("requestDigest"),
                    kind = obj.getString("kind"),
                    shortcutId = if (obj.isNull("shortcutId")) null else obj.getString("shortcutId"),
                    revision = if (obj.isNull("revision")) null else obj.getInt("revision"),
                    draftId = if (obj.isNull("draftId")) null else obj.getString("draftId"),
                    draftRevision = if (obj.isNull("draftRevision")) null else obj.getInt("draftRevision"),
                    title = obj.getString("title"),
                    appId = obj.getString("appId"),
                    packageName = obj.getString("packageName"),
                    effect = obj.getString("effect"),
                    status = obj.getString("status"),
                    createdAtMs = obj.getLong("createdAtMs"),
                    startedAtMs = if (obj.isNull("startedAtMs")) null else obj.getLong("startedAtMs"),
                    finishedAtMs = if (obj.isNull("finishedAtMs")) null else obj.getLong("finishedAtMs"),
                    lastCompletedStepId = if (obj.isNull("lastCompletedStepId")) null else obj.getString("lastCompletedStepId"),
                    failedStepId = if (obj.isNull("failedStepId")) null else obj.getString("failedStepId"),
                    errorCode = if (obj.isNull("errorCode")) null else obj.getString("errorCode"),
                    interactionStatus = obj.optString("interactionStatus", INTERACTION_NONE),
                    pendingDispatchStepId = if (obj.isNull("pendingDispatchStepId")) null else obj.getString("pendingDispatchStepId"),
                    cleanupState = obj.optString("cleanupState", CLEANUP_PENDING),
                    leaseScreenKey = if (obj.isNull("leaseScreenKey")) null else obj.getString("leaseScreenKey"),
                    leaseGeneration = if (obj.isNull("leaseGeneration")) null else obj.getString("leaseGeneration"),
                    leaseAllocationId = if (obj.isNull("leaseAllocationId")) null else obj.getString("leaseAllocationId"),
                    hasOutputs = obj.optBoolean("hasOutputs", false),
                    pinnedDefinition = ShortcutDefinition.fromJson(obj.getJSONObject("pinnedDefinition")),
                )
                receipts[rec.runId] = rec
            }
        }
        if (recordingsFile.isFile) {
            val arr = JSONArray(String(readBytes(recordingsFile, 512 * 1024), StandardCharsets.UTF_8))
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val lease = ActiveRecordingLease(
                    recordingId = obj.getString("recordingId"),
                    draftId = obj.getString("draftId"),
                    screenKey = obj.getString("screenKey"),
                    generation = obj.getString("generation"),
                    allocationId = obj.getString("allocationId"),
                )
                activeRecordingLeases[lease.recordingId] = lease
            }
        }
    }

    private fun persistShortcutsLocked() {
        val arr = JSONArray()
        for (rec in shortcuts.values) arr.put(rec.toPersistedJson())
        writeAtomic(shortcutsFile, arr.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun persistDraftsLocked() {
        val arr = JSONArray()
        for (rec in drafts.values) arr.put(rec.toPersistedJson())
        writeAtomic(draftsFile, arr.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun persistReceiptsLocked() {
        val arr = JSONArray()
        for (rec in receipts.values) arr.put(rec.toPersistedJson())
        writeAtomic(receiptsFile, arr.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun persistActiveRecordingsLocked() {
        val arr = JSONArray()
        for (rec in activeRecordingLeases.values) {
            arr.put(
                JSONObject()
                    .put("recordingId", rec.recordingId)
                    .put("draftId", rec.draftId)
                    .put("screenKey", rec.screenKey)
                    .put("generation", rec.generation)
                    .put("allocationId", rec.allocationId),
            )
        }
        writeAtomic(recordingsFile, arr.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun readBytes(file: File, maxBytes: Int): ByteArray {
        FileInputStream(file).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var n: Int
            while (input.read(buf).also { n = it } > 0) {
                if (out.size() + n > maxBytes) throw IOException("STORE_RECORD_TOO_LARGE")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun writeAtomic(target: File, data: ByteArray) {
        val tmp = File(target.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(data)
            out.fd.sync()
        }
        tmp.setReadable(false, false)
        tmp.setWritable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(target)) {
            if (target.exists() && target.delete() && tmp.renameTo(target)) return
            throw IOException("ATOMIC_WRITE_FAILED")
        }
    }
}
