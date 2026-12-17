// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Android singleton wiring [LiveCallRepository] to assistant storage, title generation,
 * Codex thread context injection (`thread/inject_items`), and live session stream pushes.
 */
internal object LiveCallStore {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "taku-live-calls").apply { isDaemon = true } }
    @Volatile var listener: ((threadId: String, call: JSONObject) -> Unit)? = null

    private fun repo(context: Context): LiveCallRepository =
        LiveCallRepository.open(File(context.filesDir, "live-calls"))

    fun list(context: Context, threadId: String): JSONObject =
        JSONObject().put("threadId", threadId).put("liveCalls", repo(context).list(threadId))

    fun decorate(context: Context, thread: JSONObject) {
        repo(context).decorate(thread)
    }

    fun deleteThread(context: Context, threadId: String) {
        repo(context).deleteThread(threadId)
    }

    fun saveCall(context: Context, input: JSONObject): JSONObject {
        val app = context.applicationContext
        val fallback = LiveCallRepository.defaultTitle()
        val (saved, inserted) = repo(app).saveOnce(input, fallback)
        if (inserted) {
            val threadId = saved.getString("threadId")
            val callId = saved.getString("callId")
            listener?.invoke(threadId, saved)
            val transcript = saved.optJSONArray("transcript")
            val needsTitle = input.optString("title").isBlank() && transcript != null && transcript.length() > 0
            worker.execute {
                var current = saved
                if (needsTitle) {
                    val generated = generateTitle(current)
                    if (!generated.isNullOrBlank()) {
                        val updated = repo(app).updateTitle(threadId, callId, generated) ?: return@execute
                        current = updated
                        listener?.invoke(threadId, updated)
                    }
                }
                injectContext(threadId, current)
            }
        }
        // The transcript may exceed the gateway response limit. Acknowledge the durable key only.
        return JSONObject().put("threadId", saved.getString("threadId"))
            .put("callId", saved.getString("callId")).put("inserted", inserted)
    }

    private fun generateTitle(call: JSONObject): String? {
        val transcript = call.optJSONArray("transcript") ?: return null
        val snippet = StringBuilder()
        for (i in 0 until transcript.length()) {
            val entry = transcript.optJSONObject(i) ?: continue
            val text = entry.optString("text").trim()
            if (text.isEmpty()) continue
            val who = if (entry.optString("role") == "assistant") "Assistant" else "User"
            if (snippet.length + text.length > 2000) break
            snippet.append(who).append(": ").append(text).append('\n')
        }
        if (snippet.isEmpty()) return null
        return runCatching {
            val res = NativeClient.exchange(JSONObject()
                .put("op", "liveCallTitle")
                .put("transcript", snippet.toString()))
            res.optString("title").trim().ifEmpty { null }
        }.getOrNull()
    }

    private fun injectContext(threadId: String, call: JSONObject) {
        val note = LiveCallRepository.contextNote(call)
        runCatching {
            NativeClient.rpcSync("thread/inject_items", JSONObject()
                .put("threadId", threadId)
                .put("items", JSONArray().put(JSONObject()
                    .put("type", "message")
                    .put("role", "developer")
                    .put("content", JSONArray().put(JSONObject()
                        .put("type", "input_text")
                        .put("text", note))))))
        }
    }
}
