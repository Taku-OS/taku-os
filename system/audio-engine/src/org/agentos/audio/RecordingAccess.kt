// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** A single archive and command path for the local UI and trusted provider. */
internal object RecordingAccess {
    private var archive: RecordingIndex? = null
    @Synchronized fun index(context: Context): RecordingIndex =
        archive ?: RecordingIndex(context.filesDir.resolve("recordings")).also { it.recover(); archive = it }

    private var history: RecordingEvents? = null
    @Synchronized fun events(context: Context): RecordingEvents =
        history ?: RecordingEvents(context.filesDir.resolve("recordings")).also { history = it }

    fun decode(raw: String?): JSONObject {
        try {
            require(raw == null || raw.length <= 16_000)
            val tokener = JSONTokener(raw ?: "{}")
            val args = tokener.nextValue() as JSONObject
            require(tokener.nextClean() == '\u0000')
            return args
        } catch (_: Exception) { throw AudioFailure("INVALID_ARGUMENT", "Invalid recording arguments") }
    }

    fun execute(context: Context, method: String, args: JSONObject, trusted: Boolean): JSONObject {
        RecordingPolicy.accessError(trusted, RecordingArchive.unlocked(context), method)?.let {
            throw AudioFailure(it, if (it == "UNLOCK_REQUIRED") "Unlock the device first" else "Recording access denied")
        }
        val allowed = when (method) {
            "recording/audioState" -> setOf("ids")
            "recording/status" -> setOf("metrics")
            "recording/transcript" -> setOf("sinceMinutes","from","to","maxChars")
            "recording/events" -> setOf("since", "limit")
            "recording/list" -> setOf("from", "until", "offset", "limit")
            "recording/read", "recording/delete" -> setOf("segmentId")
            "recording/transcribe" -> setOf("segmentId", "language", "asrModel")
            "recording/configure" -> setOf("segmentSeconds", "maxBytes", "vad", "autoTranscribe", "diagnostics", "discardOnStop", "asrModel", "speechOnly")
            else -> emptySet()
        }
        if (args.keys().asSequence().any { it !in allowed }) throw AudioFailure("INVALID_ARGUMENT", "Unknown recording parameter")
        for (key in allowed) {
            if (!args.has(key)) continue
            val value = args.opt(key)
            val valid = when (key) {
                "ids" -> value is JSONArray
                "segmentId", "language", "asrModel" -> value is String
                "vad", "autoTranscribe", "metrics", "diagnostics", "discardOnStop", "speechOnly" -> value is Boolean
                "offset", "limit", "segmentSeconds" -> value is Int
                else -> value is Int || value is Long
            }
            if (!valid) throw AudioFailure("INVALID_ARGUMENT", "Invalid recording parameter")
        }
        if (method in setOf("recording/read", "recording/delete", "recording/transcribe") && !args.has("segmentId"))
            throw AudioFailure("INVALID_ARGUMENT", "A segment ID is required")
        return try { when (method) {
            "recording/status" -> RecordingCapture.status().apply {
                if (!RecordingArchive.unlocked(context)) remove("clients")
                if (args.optBoolean("metrics")) put("metrics", RecordingCapture.diagnostics() ?: JSONObject.NULL)
            }
            "recording/audioState" -> {
                val ids = requireNotNull(args.optJSONArray("ids"))
                require(ids.length() in 1..200)
                val result = JSONObject()
                for (i in 0 until ids.length()) {
                    val id = ids.opt(i)
                    require(id is String)
                    result.put(id,index(context).audioState(id))
                }
                checkUnlocked(context)
                result
            }
            "recording/transcript" -> {
                val result = index(context).transcript(args)
                checkUnlocked(context)
                result
            }
            "recording/events" -> {
                val page = events(context).page(args.optLong("since",0),args.optInt("limit",50))
                checkUnlocked(context)
                page
            }
            "recording/visualiser" -> {
                context.startActivity(Intent(context, RecordingVisualiserActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                JSONObject().put("state","OPEN_REQUESTED")
            }
            "recording/start" -> {
                // The public interface opens the same visible user confirmation as the GUI.
                context.startActivity(Intent(context, RecordingActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                JSONObject().put("state", "CONFIRM_ON_DEVICE")
            }
            "recording/stop", "recording/pause", "recording/resume" -> {
                RecordingCapture.command(method.substringAfter('/'))
                RecordingCapture.status()
            }
            "recording/list" -> {
                val entries = index(context).list(args.optLong("from", 0), args.optLong("until", Long.MAX_VALUE),
                    args.optInt("offset", 0), args.optInt("limit", 50))
                val result = JSONObject().put("segments", JSONArray(entries.map { it.copy(transcript = null,revisions=emptyList()).json() }))
                checkUnlocked(context)
                result
            }
            "recording/read" -> {
                val entry = index(context).read(args.getString("segmentId"))
                    ?: throw AudioFailure("NOT_FOUND", "Recording not found")
                val result = entry.json()
                checkUnlocked(context)
                result
            }
            "recording/transcribe" -> {
                val model=args.opt("asrModel") as? String
                require(model==null || model==RecordingConfig.DEFAULT_ASR && !args.has("language"))
                RecordingArchive.transcribe(context,index(context),args.getString("segmentId"),args.optString("language","zh-CN"),model)
                JSONObject().put("state", "transcribing")
            }
            "recording/delete" -> JSONObject().put("deleted", index(context).delete(args.getString("segmentId")))
            "recording/configure" -> {
                val current = RecordingCapture.settings()
                val config = RecordingConfig(args.optInt("segmentSeconds", current.segmentSeconds), args.optLong("maxBytes", current.maxBytes), args.optBoolean("vad", current.vad),
                    args.optBoolean("autoTranscribe",current.autoTranscribe),
                    args.optBoolean("diagnostics",current.diagnostics),
                    args.optBoolean("discardOnStop",current.discardOnStop),
                    args.optString("asrModel",current.asrModel),args.optBoolean("speechOnly",current.speechOnly))
                if ((config.speechOnly != current.speechOnly || config.asrModel != current.asrModel || config.autoTranscribe != current.autoTranscribe || config.diagnostics != current.diagnostics ||
                    config.discardOnStop != current.discardOnStop) && RecordingCapture.status().optBoolean("enabled"))
                    throw AudioFailure("RESOURCE_BUSY","Change recording or diagnostic mode before starting")
                if ((config.speechOnly || config.vad || config.autoTranscribe) && !ModelResources.vadReady(ModelResources.root(context))) throw AudioFailure("MODEL_UNAVAILABLE", "Local VAD is unavailable")
                checkUnlocked(context)
                if (!index(context).rotate(config.mediaBudget)) throw AudioFailure("STORAGE_UNAVAILABLE", "Could not enforce recording limit")
                RecordingCapture.configure(config)
                RecordingCapture.status()
            }
            else -> throw AudioFailure("UNSUPPORTED_OPERATION", "Unknown recording operation")
        } } catch (_: IllegalArgumentException) {
            throw AudioFailure("INVALID_ARGUMENT", "Invalid recording parameter")
        }
    }
    private fun checkUnlocked(context: Context) {
        if (!RecordingArchive.unlocked(context)) throw AudioFailure("UNLOCK_REQUIRED", "Unlock the device first")
    }
}
