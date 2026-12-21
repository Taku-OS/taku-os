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

        // Every file is written only if it can be read back: writes beyond these sizes fail with
        // STORAGE_FULL, except receipts, which drop their oldest finished entries to fit.
        const val MAX_SHORTCUTS_FILE_BYTES = 4 * 1024 * 1024
        const val MAX_DRAFTS_FILE_BYTES = 4 * 1024 * 1024
        const val MAX_RECEIPTS_FILE_BYTES = 8 * 1024 * 1024
        const val RECEIPTS_WRITE_BUDGET_BYTES = 4 * 1024 * 1024
        const val MAX_TRIGGERS_FILE_BYTES = 2 * 1024 * 1024
        const val MAX_KV_FILE_BYTES = 2 * 1024 * 1024
        const val MAX_RECORDINGS_FILE_BYTES = 512 * 1024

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
            .put("schema", definition.schema)
            .put("title", definition.title)
            .put("appId", definition.appId)
            .put("inputs", JSONArray(definition.inputNames))
            .put("outputs", JSONArray(definition.outputNames))
            .put("effect", definition.effect.wire)
            .put("modelAllowed", modelAllowed)
            .apply {
                definition.sidekick?.let { put("sidekick", it.toJson()) }
            }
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
            .put("schema", definition.schema)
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

    data class StepTraceEntry(
        val stepId: String,
        val op: String,
        val status: String, // "ok" | "healed" | "caught" | "continued" | "returned" | "failed"
        val durationMs: Long,
        val detail: String? = null,
        val errorCode: String? = null,
    ) {
        fun toJson(): JSONObject {
            val obj = JSONObject()
                .put("stepId", stepId)
                .put("op", op)
                .put("status", status)
                .put("durationMs", durationMs)
            if (detail != null) obj.put("detail", detail)
            if (errorCode != null) obj.put("errorCode", errorCode)
            return obj
        }

        companion object {
            fun fromJson(obj: JSONObject): StepTraceEntry = StepTraceEntry(
                stepId = obj.getString("stepId"),
                op = obj.getString("op"),
                status = obj.getString("status"),
                durationMs = obj.optLong("durationMs", 0L),
                detail = if (obj.has("detail") && !obj.isNull("detail")) obj.getString("detail") else null,
                errorCode = if (obj.has("errorCode") && !obj.isNull("errorCode")) obj.getString("errorCode") else null,
            )
        }
    }

    data class HealedStepRecord(
        val stepId: String,
        val originalSelector: ShortcutDefinition.Selector,
        val healedSelector: ShortcutDefinition.Selector,
        val confidence: Double,
        val reason: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("stepId", stepId)
            .put("originalSelector", originalSelector.toJson())
            .put("healedSelector", healedSelector.toJson())
            .put("confidence", confidence)
            .put("reason", reason)

        companion object {
            fun fromJson(obj: JSONObject): HealedStepRecord = HealedStepRecord(
                stepId = obj.getString("stepId"),
                originalSelector = ShortcutDefinition.parseSelector(obj.getJSONObject("originalSelector")),
                healedSelector = ShortcutDefinition.parseSelector(obj.getJSONObject("healedSelector")),
                confidence = obj.optDouble("confidence", 0.0),
                reason = obj.optString("reason", "semantic"),
            )
        }
    }

    data class TriggerRecord(
        val triggerId: String,
        val shortcutId: String,
        val kind: String, // "interval" | "daily" | "environment"
        val enabled: Boolean,
        val everyMinutes: Int? = null,
        val hour: Int? = null,
        val minute: Int? = null,
        val daysOfWeek: List<Int> = emptyList(), // 1=Mon .. 7=Sun (ISO)
        val signal: String? = null, // "battery_below" | "battery_above" | "charging_started" | "charging_stopped" | "wifi_connected" | "wifi_disconnected"
        val threshold: Int? = null,
        val inputs: Map<String, String> = emptyMap(),
        val allowAutonomousAppInput: Boolean = false,
        val cooldownMs: Long = 300_000L,
        val lastFiredAtMs: Long? = null,
        val lastRunId: String? = null,
        val createdAtMs: Long,
        val updatedAtMs: Long,
    ) {
        fun toJson(): JSONObject {
            val obj = JSONObject()
                .put("triggerId", triggerId)
                .put("shortcutId", shortcutId)
                .put("kind", kind)
                .put("enabled", enabled)
                .put("allowAutonomousAppInput", allowAutonomousAppInput)
                .put("cooldownMs", cooldownMs)
                .put("lastFiredAtMs", lastFiredAtMs ?: JSONObject.NULL)
                .put("lastRunId", lastRunId ?: JSONObject.NULL)
                .put("createdAtMs", createdAtMs)
                .put("updatedAtMs", updatedAtMs)
            if (everyMinutes != null) obj.put("everyMinutes", everyMinutes)
            if (hour != null) obj.put("hour", hour)
            if (minute != null) obj.put("minute", minute)
            if (daysOfWeek.isNotEmpty()) obj.put("daysOfWeek", JSONArray(daysOfWeek))
            if (signal != null) obj.put("signal", signal)
            if (threshold != null) obj.put("threshold", threshold)
            if (inputs.isNotEmpty()) {
                val inp = JSONObject()
                for ((k, v) in inputs) inp.put(k, v)
                obj.put("inputs", inp)
            }
            return obj
        }

        companion object {
            fun fromJson(obj: JSONObject): TriggerRecord {
                val days = ArrayList<Int>()
                val daysArr = obj.optJSONArray("daysOfWeek")
                if (daysArr != null) {
                    for (i in 0 until daysArr.length()) days.add(daysArr.getInt(i))
                }
                val inputs = LinkedHashMap<String, String>()
                val inpObj = obj.optJSONObject("inputs")
                if (inpObj != null) {
                    val keys = inpObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        inputs[k] = inpObj.optString(k, "")
                    }
                }
                return TriggerRecord(
                    triggerId = obj.getString("triggerId"),
                    shortcutId = obj.getString("shortcutId"),
                    kind = obj.getString("kind"),
                    enabled = obj.optBoolean("enabled", true),
                    everyMinutes = if (obj.has("everyMinutes") && !obj.isNull("everyMinutes")) obj.getInt("everyMinutes") else null,
                    hour = if (obj.has("hour") && !obj.isNull("hour")) obj.getInt("hour") else null,
                    minute = if (obj.has("minute") && !obj.isNull("minute")) obj.getInt("minute") else null,
                    daysOfWeek = days,
                    signal = if (obj.has("signal") && !obj.isNull("signal")) obj.getString("signal") else null,
                    threshold = if (obj.has("threshold") && !obj.isNull("threshold")) obj.getInt("threshold") else null,
                    inputs = inputs,
                    allowAutonomousAppInput = obj.optBoolean("allowAutonomousAppInput", false),
                    cooldownMs = obj.optLong("cooldownMs", 300_000L),
                    lastFiredAtMs = if (obj.has("lastFiredAtMs") && !obj.isNull("lastFiredAtMs")) obj.getLong("lastFiredAtMs") else null,
                    lastRunId = if (obj.has("lastRunId") && !obj.isNull("lastRunId")) obj.getString("lastRunId") else null,
                    createdAtMs = obj.getLong("createdAtMs"),
                    updatedAtMs = obj.getLong("updatedAtMs"),
                )
            }
        }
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
        val triggerId: String? = null,
        val healedSteps: List<HealedStepRecord> = emptyList(),
        val trace: List<StepTraceEntry> = emptyList(),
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
            if (triggerId != null) obj.put("triggerId", triggerId)
            if (healedSteps.isNotEmpty()) {
                val arr = JSONArray()
                for (h in healedSteps) arr.put(h.toJson())
                obj.put("healedSteps", arr)
            }
            if (trace.isNotEmpty()) {
                val arr = JSONArray()
                for (t in trace) arr.put(t.toJson())
                obj.put("trace", arr)
            }
            if (outputs != null) {
                val outObj = JSONObject()
                for ((k, v) in outputs) outObj.put(k, v.toJson())
                obj.put("outputs", outObj)
            }
            return obj
        }

        fun toPersistedJson(): JSONObject {
            val obj = JSONObject()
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
            if (triggerId != null) obj.put("triggerId", triggerId)
            if (healedSteps.isNotEmpty()) {
                val arr = JSONArray()
                for (h in healedSteps) arr.put(h.toJson())
                obj.put("healedSteps", arr)
            }
            if (trace.isNotEmpty()) {
                val arr = JSONArray()
                for (t in trace) arr.put(t.toJson())
                obj.put("trace", arr)
            }
            return obj
        }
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
        /** The root app plus every app the run switched to; blocking any of them evicts. */
        val packageNames: Set<String>,
        val outputs: Map<String, CapturedOutput>,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val shortcuts = LinkedHashMap<String, ShortcutRecord>()
    private val drafts = LinkedHashMap<String, DraftRecord>()
    private val receipts = LinkedHashMap<String, RunReceipt>()
    private val triggers = LinkedHashMap<String, TriggerRecord>()
    private val kvBuckets = LinkedHashMap<String, LinkedHashMap<String, String>>()
    private val activeRecordingLeases = LinkedHashMap<String, ActiveRecordingLease>()
    private val outputCache = HashMap<String, CachedOutputs>()
    private val digestKey: ByteArray

    private val shortcutsFile = File(rootDir, "shortcuts.json")
    private val draftsFile = File(rootDir, "drafts.json")
    private val receiptsFile = File(rootDir, "receipts.json")
    private val triggersFile = File(rootDir, "triggers.json")
    private val kvFile = File(rootDir, "kv.json")
    private val recordingsFile = File(rootDir, "active-recordings.json")
    private val keyFile = File(rootDir, "digest.key")
    val sidekickStateFile: File = File(rootDir, "sidekick.json")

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

    fun listAllShortcuts(): List<ShortcutRecord> = synchronized(lock) {
        shortcuts.values.sortedWith(compareByDescending<ShortcutRecord> { it.updatedAtMs }.thenBy { it.shortcutId })
    }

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
            putPersistedLocked(shortcuts, id, record) { persistShortcutsLocked() }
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
        putPersistedLocked(shortcuts, shortcutId, updated) { persistShortcutsLocked() }
        if (modelRevoked) evictModelOutputsForShortcutLocked(shortcutId)
        updated to modelRevoked
    }

    @Throws(IOException::class)
    fun deleteShortcut(shortcutId: String, ifRevision: Int): ShortcutRecord = synchronized(lock) {
        val existing = shortcuts[shortcutId] ?: throw IOException("SHORTCUT_NOT_FOUND")
        if (existing.revision != ifRevision) throw IOException("REVISION_CHANGED")
        shortcuts.remove(shortcutId)
        persistShortcutsLocked()
        val removedTriggers = triggers.entries.removeIf { it.value.shortcutId == shortcutId }
        if (removedTriggers) persistTriggersLocked()
        if (kvBuckets.remove("shortcut:$shortcutId") != null) persistKvLocked()
        evictModelOutputsForShortcutLocked(shortcutId)
        existing
    }

    // ---- Persistent Stateful KV Store ----

    fun kvGet(bucket: String, key: String): String? = synchronized(lock) {
        kvBuckets[bucket]?.get(key)
    }

    @Throws(IOException::class)
    fun kvSet(bucket: String, key: String, value: String) = synchronized(lock) {
        if (value.toByteArray(StandardCharsets.UTF_8).size > 4096) throw IOException("INVALID_ARGUMENT")
        val existingMap = kvBuckets[bucket]
        if (existingMap != null && !existingMap.containsKey(key) && existingMap.size >= 256) {
            throw IOException("INVALID_ARGUMENT")
        }
        val map = existingMap ?: LinkedHashMap()
        val previous = map.put(key, value)
        if (existingMap == null) kvBuckets[bucket] = map
        try {
            persistKvLocked()
        } catch (e: IOException) {
            if (previous == null) map.remove(key) else map[key] = previous
            if (map.isEmpty()) kvBuckets.remove(bucket)
            throw e
        }
    }

    fun kvDelete(bucket: String, key: String): Boolean = synchronized(lock) {
        val map = kvBuckets[bucket] ?: return@synchronized false
        val removed = map.remove(key) != null
        if (map.isEmpty()) kvBuckets.remove(bucket)
        if (removed) persistKvLocked()
        removed
    }

    fun kvList(bucket: String): Map<String, String> = synchronized(lock) {
        LinkedHashMap(kvBuckets[bucket] ?: emptyMap())
    }

    // ---- Autonomous Triggers CRUD ----

    fun listTriggers(shortcutId: String? = null): List<TriggerRecord> = synchronized(lock) {
        triggers.values
            .filter { shortcutId == null || it.shortcutId == shortcutId }
            .sortedWith(compareByDescending<TriggerRecord> { it.updatedAtMs }.thenBy { it.triggerId })
    }

    fun getTrigger(triggerId: String): TriggerRecord? = synchronized(lock) { triggers[triggerId] }

    @Throws(IOException::class)
    fun saveTrigger(
        triggerId: String?,
        shortcutId: String,
        kind: String,
        enabled: Boolean,
        everyMinutes: Int?,
        hour: Int?,
        minute: Int?,
        daysOfWeek: List<Int>,
        signal: String?,
        threshold: Int?,
        inputs: Map<String, String>,
        allowAutonomousAppInput: Boolean,
        cooldownMs: Long,
    ): TriggerRecord = synchronized(lock) {
        if (!shortcuts.containsKey(shortcutId)) throw IOException("SHORTCUT_NOT_FOUND")
        val now = clockMs()
        val existing = if (triggerId != null) triggers[triggerId] ?: throw IOException("TRIGGER_NOT_FOUND") else null
        val id = existing?.triggerId ?: java.util.UUID.randomUUID().toString()
        val record = TriggerRecord(
            triggerId = id,
            shortcutId = shortcutId,
            kind = kind,
            enabled = enabled,
            everyMinutes = everyMinutes,
            hour = hour,
            minute = minute,
            daysOfWeek = daysOfWeek,
            signal = signal,
            threshold = threshold,
            inputs = LinkedHashMap(inputs),
            allowAutonomousAppInput = allowAutonomousAppInput,
            cooldownMs = cooldownMs,
            lastFiredAtMs = existing?.lastFiredAtMs,
            lastRunId = existing?.lastRunId,
            createdAtMs = existing?.createdAtMs ?: now,
            updatedAtMs = now,
        )
        putPersistedLocked(triggers, id, record) { persistTriggersLocked() }
        record
    }

    @Throws(IOException::class)
    fun toggleTrigger(triggerId: String, enabled: Boolean): TriggerRecord = synchronized(lock) {
        val existing = triggers[triggerId] ?: throw IOException("TRIGGER_NOT_FOUND")
        val updated = existing.copy(enabled = enabled, updatedAtMs = clockMs())
        triggers[triggerId] = updated
        persistTriggersLocked()
        updated
    }

    @Throws(IOException::class)
    fun deleteTrigger(triggerId: String): TriggerRecord = synchronized(lock) {
        val existing = triggers.remove(triggerId) ?: throw IOException("TRIGGER_NOT_FOUND")
        persistTriggersLocked()
        existing
    }

    fun markTriggerFired(triggerId: String, firedAtMs: Long, runId: String): TriggerRecord? = synchronized(lock) {
        val existing = triggers[triggerId] ?: return@synchronized null
        val updated = existing.copy(lastFiredAtMs = firedAtMs, lastRunId = runId, updatedAtMs = firedAtMs)
        triggers[triggerId] = updated
        persistTriggersLocked()
        updated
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
        putPersistedLocked(drafts, id, draft) { persistDraftsLocked() }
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
        putPersistedLocked(drafts, draftId, updated) { persistDraftsLocked() }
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
        healedSteps: List<HealedStepRecord>? = null,
        trace: List<StepTraceEntry>? = null,
        outputPackages: Set<String> = emptySet(),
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
            healedSteps = healedSteps ?: current.healedSteps,
            trace = trace ?: current.trace,
        )
        receipts[runId] = next
        persistReceiptsLocked()
        if (hasOutputs) {
            outputCache[runId] = CachedOutputs(
                runId = runId,
                callerScope = next.callerScope,
                shortcutId = next.shortcutId,
                packageNames = (outputPackages + next.packageName).filter { it.isNotEmpty() }.toSet(),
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
        outputCache.entries.removeIf { entry -> entry.value.packageNames.any { it in packages } }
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

    /**
     * Loads every file. A record that no longer parses, or a whole file that is unreadable or over
     * its size limit, is moved aside to `<file>.rejected-<ms>` / `<file>.corrupt-<ms>` in this
     * directory and the remaining records load, so one bad entry never blocks the Shortcut Engine
     * or deletes data.
     */
    private fun loadAll() {
        if (loadRecords(shortcutsFile, MAX_SHORTCUTS_FILE_BYTES) { obj ->
            val def = ShortcutDefinition.fromJson(obj.getJSONObject("definition"))
            val rec = ShortcutRecord(
                shortcutId = obj.getString("shortcutId"),
                revision = obj.getInt("revision"),
                modelAllowed = obj.optBoolean("modelAllowed", false),
                definition = def,
                createdAtMs = obj.getLong("createdAtMs"),
                updatedAtMs = obj.getLong("updatedAtMs"),
            )
            shortcuts[rec.shortcutId] = rec
        }) persistShortcutsLocked()
        if (loadRecords(draftsFile, MAX_DRAFTS_FILE_BYTES) { obj ->
            val def = ShortcutDefinition.fromJson(obj.getJSONObject("definition"))
            val rec = DraftRecord(
                draftId = obj.getString("draftId"),
                draftRevision = obj.getInt("draftRevision"),
                sourceShortcutId = if (obj.isNull("sourceShortcutId")) null else obj.getString("sourceShortcutId"),
                sourceRevision = if (obj.isNull("sourceRevision")) null else obj.getInt("sourceRevision"),
                definition = def,
                tested = obj.optBoolean("tested", false),
                activeRecordingId = if (obj.isNull("activeRecordingId")) null else obj.getString("activeRecordingId"),
                updatedAtMs = obj.getLong("updatedAtMs"),
            )
            drafts[rec.draftId] = rec
        }) persistDraftsLocked()
        if (loadRecords(receiptsFile, MAX_RECEIPTS_FILE_BYTES) { obj ->
            val def = ShortcutDefinition.fromJson(obj.getJSONObject("pinnedDefinition"))
            val healed = ArrayList<HealedStepRecord>()
            val healedArr = obj.optJSONArray("healedSteps")
            if (healedArr != null) {
                for (hIdx in 0 until healedArr.length()) {
                    healed.add(HealedStepRecord.fromJson(healedArr.getJSONObject(hIdx)))
                }
            }
            val traceList = ArrayList<StepTraceEntry>()
            val traceArr = obj.optJSONArray("trace")
            if (traceArr != null) {
                for (tIdx in 0 until traceArr.length()) {
                    traceList.add(StepTraceEntry.fromJson(traceArr.getJSONObject(tIdx)))
                }
            }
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
                pinnedDefinition = def,
                triggerId = if (obj.has("triggerId") && !obj.isNull("triggerId")) obj.getString("triggerId") else null,
                healedSteps = healed,
                trace = traceList,
            )
            receipts[rec.runId] = rec
        }) persistReceiptsLocked()
        if (loadRecords(triggersFile, MAX_TRIGGERS_FILE_BYTES) { obj ->
            val rec = TriggerRecord.fromJson(obj)
            if (shortcuts.containsKey(rec.shortcutId)) {
                triggers[rec.triggerId] = rec
            }
        }) persistTriggersLocked()
        if (kvFile.isFile) {
            val root = try {
                JSONObject(String(readBytes(kvFile, MAX_KV_FILE_BYTES), StandardCharsets.UTF_8))
            } catch (e: Exception) {
                if (e is IOException && e.message != "STORE_RECORD_TOO_LARGE") throw e
                moveAside(kvFile, "corrupt")
                null
            }
            if (root != null) {
                val bKeys = root.keys()
                while (bKeys.hasNext()) {
                    val bucket = bKeys.next()
                    val bObj = root.optJSONObject(bucket) ?: continue
                    val map = LinkedHashMap<String, String>()
                    val ks = bObj.keys()
                    while (ks.hasNext()) {
                        val k = ks.next()
                        map[k] = bObj.optString(k, "")
                    }
                    kvBuckets[bucket] = map
                }
            }
        }
        if (loadRecords(recordingsFile, MAX_RECORDINGS_FILE_BYTES) { obj ->
            val lease = ActiveRecordingLease(
                recordingId = obj.getString("recordingId"),
                draftId = obj.getString("draftId"),
                screenKey = obj.getString("screenKey"),
                generation = obj.getString("generation"),
                allocationId = obj.getString("allocationId"),
            )
            activeRecordingLeases[lease.recordingId] = lease
        }) persistActiveRecordingsLocked()
    }

    /**
     * Reads a JSON array file and hands each object to [accept]. Returns true when records were
     * rejected (and saved aside), so the caller rewrites the file with the records it kept.
     */
    private fun loadRecords(file: File, maxBytes: Int, accept: (JSONObject) -> Unit): Boolean {
        if (!file.isFile) return false
        val arr = try {
            JSONArray(String(readBytes(file, maxBytes), StandardCharsets.UTF_8))
        } catch (e: Exception) {
            // I/O failures propagate; only unparseable or oversized content is moved aside.
            if (e is IOException && e.message != "STORE_RECORD_TOO_LARGE") throw e
            moveAside(file, "corrupt")
            return false
        }
        val rejected = JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
            try {
                if (obj == null) throw IOException("INVALID_ARGUMENT")
                accept(obj)
            } catch (_: Exception) {
                rejected.put(arr.opt(i))
            }
        }
        if (rejected.length() == 0) return false
        writeAtomic(
            File(rootDir, "${file.name}.rejected-${clockMs()}"),
            rejected.toString().toByteArray(StandardCharsets.UTF_8),
        )
        return true
    }

    private fun moveAside(file: File, reason: String) {
        val target = File(rootDir, "${file.name}.$reason-${clockMs()}")
        if (!file.renameTo(target)) throw IOException("STORE_UNREADABLE")
    }

    /** Puts [value] and persists; on a failed write the map is restored so memory matches disk. */
    private fun <K, V> putPersistedLocked(map: MutableMap<K, V>, key: K, value: V, persist: () -> Unit) {
        val previous = map.put(key, value)
        try {
            persist()
        } catch (e: IOException) {
            if (previous == null) map.remove(key) else map[key] = previous
            throw e
        }
    }

    private fun persistShortcutsLocked() {
        val arr = JSONArray()
        for (rec in shortcuts.values) arr.put(rec.toPersistedJson())
        writeBounded(shortcutsFile, arr.toString(), MAX_SHORTCUTS_FILE_BYTES)
    }

    private fun persistDraftsLocked() {
        val arr = JSONArray()
        for (rec in drafts.values) arr.put(rec.toPersistedJson())
        writeBounded(draftsFile, arr.toString(), MAX_DRAFTS_FILE_BYTES)
    }

    /**
     * Receipts keep 7 days of history, but never more than [RECEIPTS_WRITE_BUDGET_BYTES]: when a
     * frequent trigger would exceed it, the oldest finished receipts are dropped first.
     */
    private fun persistReceiptsLocked() {
        val encoded = LinkedHashMap<String, String>(receipts.size)
        var total = 2L
        for ((runId, rec) in receipts) {
            val json = rec.toPersistedJson().toString()
            encoded[runId] = json
            total += json.toByteArray(StandardCharsets.UTF_8).size + 1L
        }
        if (total > RECEIPTS_WRITE_BUDGET_BYTES) {
            val oldestFinished = receipts.values.filter { it.isTerminal }.sortedBy { it.createdAtMs }
            for (rec in oldestFinished) {
                if (total <= RECEIPTS_WRITE_BUDGET_BYTES) break
                val json = encoded.remove(rec.runId) ?: continue
                total -= json.toByteArray(StandardCharsets.UTF_8).size + 1L
                receipts.remove(rec.runId)
                outputCache.remove(rec.runId)
            }
        }
        writeBounded(receiptsFile, encoded.values.joinToString(",", "[", "]"), MAX_RECEIPTS_FILE_BYTES)
    }

    private fun persistTriggersLocked() {
        val arr = JSONArray()
        for (rec in triggers.values) arr.put(rec.toJson())
        writeBounded(triggersFile, arr.toString(), MAX_TRIGGERS_FILE_BYTES)
    }

    private fun persistKvLocked() {
        val root = JSONObject()
        for ((bucket, map) in kvBuckets) {
            val bObj = JSONObject()
            for ((k, v) in map) bObj.put(k, v)
            root.put(bucket, bObj)
        }
        writeBounded(kvFile, root.toString(), MAX_KV_FILE_BYTES)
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
        writeBounded(recordingsFile, arr.toString(), MAX_RECORDINGS_FILE_BYTES)
    }

    /** Never writes a file larger than the loader accepts for it. */
    private fun writeBounded(target: File, json: String, maxBytes: Int) {
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxBytes) throw IOException("STORAGE_FULL")
        writeAtomic(target, bytes)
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
