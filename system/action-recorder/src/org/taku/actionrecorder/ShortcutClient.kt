package org.taku.actionrecorder

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/**
 * Authoritative Broker RPC client for Action Recorder over `content://org.agentos.assistant.open-access`.
 *
 * Action Recorder has zero direct `UiAutomation` or `AccessibilityService` access; every library,
 * draft, recording, inspection, and run operation flows through these Broker commands.
 */
internal class ShortcutClient(private val context: Context) {
    companion object {
        private val OPEN_ACCESS_URI: Uri = Uri.parse("content://org.agentos.assistant.open-access")
    }

    sealed class Result {
        data class Ok(val data: JSONObject) : Result()
        data class Error(
            val code: String,
            val message: String,
            val candidates: JSONArray? = null,
            /** Set when the service explains the failure; [message] is then user-facing. */
            val reason: String? = null,
        ) : Result()
    }

    fun call(method: String, args: JSONObject = JSONObject()): Result {
        return try {
            val bundle = context.contentResolver.call(OPEN_ACCESS_URI, method, args.toString(), null)
                ?: return Result.Error("SOURCE_UNAVAILABLE", "Broker provider unavailable")
            val raw = bundle.getString("result")
                ?: return Result.Error("SOURCE_UNAVAILABLE", "Empty broker response")
            val envelope = JSONObject(raw)
            if (envelope.optBoolean("ok", false)) {
                val uriStr = envelope.optString("resultUri")
                if (uriStr.isNotEmpty()) {
                    val streamed = readResultUri(Uri.parse(uriStr))
                    return Result.Ok(streamed.getJSONObject("result"))
                }
                Result.Ok(envelope.getJSONObject("result"))
            } else {
                val code = envelope.optString("code", "SOURCE_UNAVAILABLE")
                val msg = envelope.optString("message", code)
                Result.Error(code, msg, envelope.optJSONArray("candidates"), envelope.optString("reason").ifEmpty { null })
            }
        } catch (_: SecurityException) {
            Result.Error("PERMISSION_DENIED", "Permission denied")
        } catch (failure: Exception) {
            Result.Error("SOURCE_UNAVAILABLE", failure.message ?: "Request failed")
        }
    }

    private fun readResultUri(uri: Uri): JSONObject {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var n: Int
            while (input.read(buf).also { n = it } > 0) out.write(buf, 0, n)
            return JSONObject(String(out.toByteArray(), StandardCharsets.UTF_8))
        } ?: throw IOException("RESULT_EXPIRED")
    }

    fun listApps(): Result = call("workspaces/apps")
    fun listShortcuts(cursor: String? = null): Result =
        call("shortcuts/list", JSONObject().apply { if (cursor != null) put("cursor", cursor) })

    fun getShortcut(shortcutId: String): Result =
        call("shortcuts/get", JSONObject().put("shortcutId", shortcutId))

    fun saveShortcut(
        definition: JSONObject? = null,
        draftId: String? = null,
        draftRevision: Int? = null,
        shortcutId: String? = null,
        ifRevision: Int? = null,
        modelAllowed: Boolean? = null,
    ): Result {
        val args = JSONObject()
        if (definition != null) args.put("definition", definition)
        if (draftId != null && draftRevision != null) {
            args.put("draftId", draftId).put("draftRevision", draftRevision)
        }
        if (shortcutId != null && ifRevision != null) {
            args.put("shortcutId", shortcutId).put("ifRevision", ifRevision)
        }
        if (modelAllowed != null) args.put("modelAllowed", modelAllowed)
        return call("shortcuts/save", args)
    }

    fun deleteShortcut(shortcutId: String, ifRevision: Int): Result =
        call("shortcuts/delete", JSONObject().put("shortcutId", shortcutId).put("ifRevision", ifRevision))

    fun runShortcut(
        shortcutId: String,
        revision: Int,
        requestId: String,
        inputs: JSONObject,
        confirmAppInput: Boolean,
    ): Result = call(
        "shortcuts/run",
        JSONObject()
            .put("shortcutId", shortcutId)
            .put("revision", revision)
            .put("requestId", requestId)
            .put("inputs", inputs)
            .put("confirmAppInput", confirmAppInput),
    )

    fun testDraft(
        draftId: String,
        draftRevision: Int,
        requestId: String,
        inputs: JSONObject,
        confirmAppInput: Boolean,
    ): Result = call(
        "shortcuts/test",
        JSONObject()
            .put("draftId", draftId)
            .put("draftRevision", draftRevision)
            .put("requestId", requestId)
            .put("inputs", inputs)
            .put("confirmAppInput", confirmAppInput),
    )

    fun listRuns(shortcutId: String? = null): Result =
        call("shortcuts/runs", JSONObject().apply { if (shortcutId != null) put("shortcutId", shortcutId) })

    fun runStatus(runId: String, includeOutputs: Boolean): Result =
        call("shortcuts/runStatus", JSONObject().put("runId", runId).put("includeOutputs", includeOutputs))

    fun cancelRun(runId: String): Result =
        call("shortcuts/cancel", JSONObject().put("runId", runId))

    fun delegateShortcut(goal: String, openChat: Boolean = false): Result =
        call("shortcuts/delegate", JSONObject().put("goal", goal).put("openChat", openChat))

    fun openAgentThread(threadId: String?): Result =
        call("shortcuts/openThread", JSONObject().apply { if (!threadId.isNullOrBlank()) put("threadId", threadId) })

    fun startRecordingApp(appId: String): Result =
        call("recordings/start", JSONObject().put("appId", appId))

    fun startRecordingDraft(draftId: String, draftRevision: Int): Result =
        call("recordings/start", JSONObject().put("draftId", draftId).put("draftRevision", draftRevision))

    fun startLiveRecording(draftId: String? = null, draftRevision: Int? = null): Result {
        val args = JSONObject().put("mode", "live")
        if (draftId != null && draftRevision != null) {
            args.put("draftId", draftId).put("draftRevision", draftRevision)
        }
        return call("recordings/start", args)
    }

    fun getRecordingStatus(recordingId: String): Result =
        call("recordings/status", JSONObject().put("recordingId", recordingId))

    fun setRecordingPaused(recordingId: String, paused: Boolean): Result =
        call("recordings/pause", JSONObject().put("recordingId", recordingId).put("paused", paused))

    fun inspectRecording(recordingId: String): Result =
        call("recordings/inspect", JSONObject().put("recordingId", recordingId))

    fun recordStep(recordingId: String, draftRevision: Int, requestId: String, step: JSONObject): Result =
        call(
            "recordings/step",
            JSONObject()
                .put("recordingId", recordingId)
                .put("draftRevision", draftRevision)
                .put("requestId", requestId)
                .put("step", step),
        )

    fun explore(recordingId: String, gesture: JSONObject): Result =
        call("recordings/explore", JSONObject().put("recordingId", recordingId).put("input", gesture))

    fun listDrafts(): Result = call("recordings/drafts")

    fun createDraft(shortcutId: String, revision: Int): Result =
        call("recordings/createDraft", JSONObject().put("shortcutId", shortcutId).put("revision", revision))

    fun getDraft(draftId: String): Result =
        call("recordings/get", JSONObject().put("draftId", draftId))

    fun updateDraft(draftId: String, ifRevision: Int, definition: JSONObject): Result =
        call(
            "recordings/update",
            JSONObject()
                .put("draftId", draftId)
                .put("ifRevision", ifRevision)
                .put("definition", definition),
        )

    fun endRecording(recordingId: String): Result =
        call("recordings/end", JSONObject().put("recordingId", recordingId))

    fun discardDraft(draftId: String, ifRevision: Int): Result =
        call("recordings/discard", JSONObject().put("draftId", draftId).put("ifRevision", ifRevision))

    // ---- taku.shortcut/1 Studio, Self-Healing, Templates, Triggers & Sharing ----

    fun exportShortcut(shortcutId: String): Result =
        call("shortcuts/export", JSONObject().put("shortcutId", shortcutId))

    fun importShortcut(
        definition: JSONObject? = null,
        bundle: JSONObject? = null,
        save: Boolean = false,
        modelAllowed: Boolean = false,
    ): Result {
        val args = JSONObject().put("save", save).put("modelAllowed", modelAllowed)
        if (definition != null) args.put("definition", definition)
        if (bundle != null) args.put("bundle", bundle)
        return call("shortcuts/import", args)
    }

    fun listTemplates(): Result = call("shortcuts/templates")

    fun compileGoal(goal: String, createDraft: Boolean = true): Result =
        call("shortcuts/compileGoal", JSONObject().put("goal", goal).put("createDraft", createDraft))

    fun applyHeal(shortcutId: String, ifRevision: Int, runId: String): Result =
        call(
            "shortcuts/applyHeal",
            JSONObject()
                .put("shortcutId", shortcutId)
                .put("ifRevision", ifRevision)
                .put("runId", runId),
        )

    fun listTriggers(shortcutId: String? = null): Result =
        call("shortcuts/triggers/list", JSONObject().apply { if (shortcutId != null) put("shortcutId", shortcutId) })

    fun saveTrigger(args: JSONObject): Result = call("shortcuts/triggers/save", args)

    fun toggleTrigger(triggerId: String, enabled: Boolean): Result =
        call("shortcuts/triggers/toggle", JSONObject().put("triggerId", triggerId).put("enabled", enabled))

    fun deleteTrigger(triggerId: String): Result =
        call("shortcuts/triggers/delete", JSONObject().put("triggerId", triggerId))

    fun evaluateTriggers(triggerId: String? = null): Result =
        call("shortcuts/triggers/evaluate", JSONObject().apply { if (triggerId != null) put("triggerId", triggerId) })

    fun listKv(scope: String = "global", shortcutId: String? = null): Result =
        call("shortcuts/kv/list", JSONObject().put("scope", scope).apply { if (shortcutId != null) put("shortcutId", shortcutId) })

    fun setKv(scope: String, shortcutId: String?, key: String, value: String): Result =
        call(
            "shortcuts/kv/set",
            JSONObject().put("scope", scope).put("key", key).put("value", value)
                .apply { if (shortcutId != null) put("shortcutId", shortcutId) },
        )

    fun deleteKv(scope: String, shortcutId: String?, key: String): Result =
        call(
            "shortcuts/kv/delete",
            JSONObject().put("scope", scope).put("key", key)
                .apply { if (shortcutId != null) put("shortcutId", shortcutId) },
        )

    fun sidekickStatus(): Result = call("shortcuts/sidekick/status")

    fun dismissSidekick(selectionId: String): Result =
        call("shortcuts/sidekick/dismiss", JSONObject().put("selectionId", selectionId))

    fun setSidekickEnabled(enabled: Boolean): Result =
        call("shortcuts/sidekick/setEnabled", JSONObject().put("enabled", enabled))

    fun sidekickRespond(suggestionId: String, action: String): Result =
        call(
            "shortcuts/sidekick/respond",
            JSONObject().put("suggestionId", suggestionId).put("action", action),
        )

    /** Always pin the context shown at tap time, including screenshots. */
    fun sidekickQuickAction(action: String, selectionId: String, targetLanguage: String?, active: () -> Boolean): Result {
        val started = call("shortcuts/sidekick/quickAction", JSONObject().put("action", action)
            .put("selectionId", selectionId).apply { if (targetLanguage != null) put("targetLanguage", targetLanguage) })
        if (started !is Result.Ok || !started.data.has("operationId")) return started
        val args = JSONObject().put("selectionId", selectionId).put("operationId", started.data.getString("operationId"))
        // Only the overlay's action worker waits. The UI, status polling and both providers stay available.
        val deadline = android.os.SystemClock.elapsedRealtime() + 27_000
        var done = false
        try {
            while (active() && android.os.SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(250)
                if (!active()) break
                val response = call("shortcuts/sidekick/operation", args)
                if (response !is Result.Ok) return response
                if (response.data.optString("state") == "succeeded") {
                    done = true
                    return response
                }
            }
            return Result.Error("AI_TIMEOUT", "Image analysis timed out")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Result.Error("SIDEKICK_SELECTION_EXPIRED", "Selection expired")
        } finally {
            if (!done) call("shortcuts/sidekick/cancel", args)
        }
    }

    fun sidekickRun(shortcutId: String, inputs: JSONObject? = null): Result =
        call(
            "shortcuts/sidekick/run",
            JSONObject().put("shortcutId", shortcutId).apply { if (inputs != null) put("inputs", inputs) },
        )
}
