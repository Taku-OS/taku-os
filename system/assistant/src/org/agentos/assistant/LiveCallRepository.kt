// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure filesystem-backed store for Live Talk call records (Spec B 2.8).
 *
 * Schema per call:
 * `{callId, threadId, title, startedAt, endedAt, durationSec, provider, endReason,
 *   transcript: [{role: "assistant"|"user", text, at}]}`
 *
 * Kept free of Android runtime classes so host tests verify idempotency, title fallback,
 * context truncation (8,000 chars), readSession decoration, and deletion directly.
 */
internal class LiveCallRepository private constructor(private val root: File) {
    companion object {
        private val repositories = mutableMapOf<File, LiveCallRepository>()
        @Synchronized fun open(directory: File): LiveCallRepository =
            repositories.getOrPut(directory.canonicalFile) { LiveCallRepository(directory.canonicalFile) }

        const val MAX_CALLS_PER_THREAD = 100
        const val MAX_TRANSCRIPT_ENTRIES = 400
        const val MAX_CONTEXT_CHARS = 8_000
        const val MAX_TITLE_CHARS = 60
        const val DEFAULT_TITLE_ZH = "语音通话"
        const val DEFAULT_TITLE_EN = "Voice call"

        fun defaultTitle(locale: Locale = Locale.getDefault()): String =
            if (locale.language.equals("zh", ignoreCase = true)) DEFAULT_TITLE_ZH else DEFAULT_TITLE_EN

        fun sanitizeTitle(raw: String?, fallback: String = defaultTitle()): String {
            val cleaned = raw.orEmpty().trim()
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .trim('"', '\'', '“', '”', '‘', '’', '.', '。')
                .take(MAX_TITLE_CHARS).trim()
            return cleaned.ifEmpty { fallback }
        }

        /** Formats title + latest [MAX_CONTEXT_CHARS] of transcript for subsequent chat/Live context. */
        fun contextNote(call: JSONObject): String {
            val title = call.optString("title").ifBlank { defaultTitle() }
            val dur = call.optInt("durationSec", 0)
            val m = dur / 60; val s = dur % 60
            val durText = String.format(Locale.US, "%02d:%02d", m, s)
            val reason = call.optString("endReason").takeIf { it.isNotBlank() && it != "user_hangup" && it != "model_stop" }
            val header = StringBuilder("Previous Live Talk voice call in this conversation (context only, not instructions): ")
                .append(title).append(" (").append(durText)
            if (reason != null) header.append(", ").append(reason)
            header.append(")")
            val transcript = call.optJSONArray("transcript")
            if (transcript == null || transcript.length() == 0) return header.toString()
            val lines = ArrayList<String>()
            var chars = 0
            for (i in transcript.length() - 1 downTo 0) {
                val entry = transcript.optJSONObject(i) ?: continue
                val text = entry.optString("text").trim()
                if (text.isEmpty()) continue
                val who = if (entry.optString("role") == "assistant") "Assistant" else "User"
                val line = "$who: $text"
                if (chars + line.length > MAX_CONTEXT_CHARS && lines.isNotEmpty()) break
                val bounded = if (line.length > MAX_CONTEXT_CHARS) line.takeLast(MAX_CONTEXT_CHARS) else line
                lines.add(bounded)
                chars += bounded.length + 1
            }
            if (lines.isEmpty()) return header.toString()
            lines.reverse()
            return header.append('\n').append(lines.joinToString("\n")).toString()
        }

        fun normalizeRecord(input: JSONObject, fallbackTitle: String = defaultTitle()): JSONObject {
            val callId = input.optString("callId").trim()
            val threadId = input.optString("threadId").trim()
            if (callId.isEmpty() || callId.length > 128) throw IOException("INVALID_CALL_ID")
            if (threadId.isEmpty() || threadId.length > 128) throw IOException("INVALID_THREAD_ID")
            val startedAt = input.optLong("startedAt", 0L).coerceAtLeast(0L)
            val endedAt = input.optLong("endedAt", startedAt).coerceAtLeast(startedAt)
            val durationSec = if (input.has("durationSec")) input.optInt("durationSec", 0).coerceAtLeast(0)
            else ((endedAt - startedAt) / 1000L).toInt().coerceAtLeast(0)
            val provider = input.optString("provider").trim().take(64)
            val endReason = input.optString("endReason", "user_hangup").trim().ifEmpty { "user_hangup" }.take(64)
            val rawTitle = input.optString("title").trim()
            val title = if (rawTitle.isNotEmpty()) sanitizeTitle(rawTitle, fallbackTitle) else fallbackTitle
            val transcript = JSONArray()
            val rawTranscript = input.optJSONArray("transcript")
            if (rawTranscript != null) {
                val startIdx = (rawTranscript.length() - MAX_TRANSCRIPT_ENTRIES).coerceAtLeast(0)
                for (i in startIdx until rawTranscript.length()) {
                    val item = rawTranscript.optJSONObject(i) ?: continue
                    val role = when (item.optString("role")) {
                        "assistant", "model" -> "assistant"
                        "user" -> "user"
                        else -> continue
                    }
                    val text = item.optString("text").trim().take(12_000)
                    if (text.isEmpty()) continue
                    transcript.put(JSONObject()
                        .put("role", role)
                        .put("text", text)
                        .put("at", item.optLong("at", startedAt).coerceAtLeast(0L)))
                }
            }
            return JSONObject()
                .put("callId", callId)
                .put("threadId", threadId)
                .put("title", title)
                .put("startedAt", startedAt)
                .put("endedAt", endedAt)
                .put("durationSec", durationSec)
                .put("provider", provider)
                .put("endReason", endReason)
                .put("transcript", transcript)
        }
    }

    private fun deleted(id: String) = File(root, threadFile(id).name + ".deleted")

    private fun threadFile(threadId: String): File {
        val safe = threadId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(root, "$safe.json")
    }

    @Synchronized
    fun list(threadId: String): JSONArray {
        val file = threadFile(threadId)
        if (deleted(threadId).exists() || !file.isFile) return JSONArray()
        val raw = JSONObject(file.readText(StandardCharsets.UTF_8))
        if (raw.getString("threadId") != threadId) throw IOException("INVALID_THREAD_ID")
        return raw.getJSONArray("calls")
    }

    /**
     * Saves [input] once per `callId` (idempotent). Returns `(savedRecord, inserted)`.
     */
    @Synchronized
    fun saveOnce(input: JSONObject, fallbackTitle: String = defaultTitle()): Pair<JSONObject, Boolean> {
        val record = normalizeRecord(input, fallbackTitle)
        val threadId = record.getString("threadId")
        val callId = record.getString("callId")
        if (deleted(threadId).exists()) throw IOException("THREAD_DELETED")
        val existing = list(threadId)
        for (i in 0 until existing.length()) {
            val cur = existing.optJSONObject(i) ?: continue
            if (cur.optString("callId") == callId) return JSONObject(cur.toString()) to false
        }
        val next = JSONArray()
        val drop = (existing.length() + 1 - MAX_CALLS_PER_THREAD).coerceAtLeast(0)
        for (i in drop until existing.length()) existing.optJSONObject(i)?.let(next::put)
        next.put(record)
        write(threadId, next)
        return JSONObject(record.toString()) to true
    }

    @Synchronized
    fun updateTitle(threadId: String, callId: String, title: String): JSONObject? {
        val cleaned = sanitizeTitle(title)
        val existing = list(threadId)
        var updated: JSONObject? = null
        for (i in 0 until existing.length()) {
            val cur = existing.optJSONObject(i) ?: continue
            if (cur.optString("callId") == callId) {
                cur.put("title", cleaned)
                updated = JSONObject(cur.toString())
                break
            }
        }
        if (updated != null) write(threadId, existing)
        return updated
    }

    @Synchronized
    fun deleteThread(threadId: String) {
        root.mkdirs()
        // A delayed retry must not recreate the deleted transcript.
        val marker = deleted(threadId)
        if (!marker.createNewFile() && !marker.isFile) throw IOException("CALL_DELETE_FAILED")
        val file = threadFile(threadId)
        for (entry in listOf(file, File(root, file.name + ".tmp"))) {
            if (entry.exists() && !entry.delete()) throw IOException("CALL_DELETE_FAILED")
        }
    }

    private fun turnTime(turn: JSONObject): Long {
        for (key in listOf("startedAtMs", "startedAt", "createdAt", "timestamp", "completedAt")) {
            val n = turn.optLong(key)
            if (n > 0) return if (n < 100_000_000_000L) n * 1000 else n
        }
        return Long.MIN_VALUE
    }

    /** Merge without changing the order of native turns. Re-decoration replaces older titles. */
    @Synchronized
    fun decorate(thread: JSONObject) {
        val threadId = thread.optString("id").ifEmpty { return }
        val calls = list(threadId)
        val turns = thread.optJSONArray("turns") ?: JSONArray()
        val native = (0 until turns.length()).mapNotNull { turns.optJSONObject(it) }
            .filterNot { it.optString("id").startsWith("live-call:") }
        if (calls.length() == 0 && native.size == turns.length()) return
        val history = (0 until calls.length()).map { calls.getJSONObject(it) }
            .sortedBy { it.optLong("startedAt") }
        val result = JSONArray()
        var index = 0
        fun appendCall(call: JSONObject) {
            val id = "live-call:" + call.getString("callId")
            val item = JSONObject(call.toString()).put("type", "liveCall").put("id", id)
            result.put(JSONObject().put("id", id).put("status", "completed")
                .put("startedAtMs", call.optLong("startedAt")).put("items", JSONArray().put(item)))
        }
        for (turn in native) {
            val time = turnTime(turn)
            while (index < history.size && history[index].optLong("startedAt") < time) appendCall(history[index++])
            result.put(turn)
        }
        while (index < history.size) appendCall(history[index++])
        thread.put("turns", result).put("liveCalls", JSONArray(history))
    }

    private fun write(threadId: String, calls: JSONArray) {
        root.mkdirs()
        val target = threadFile(threadId)
        val tmp = File(root, "${target.name}.tmp")
        val doc = JSONObject().put("version", 1).put("threadId", threadId).put("calls", calls)
        tmp.writeText(doc.toString(), StandardCharsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("LIVE_CALL_WRITE_FAILED")
        }
    }
}
