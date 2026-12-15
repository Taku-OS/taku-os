// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * Host test for [LiveCallRepository] (Spec B 2.8):
 * - Idempotent saveOnce by callId
 * - Title fallback ("语音通话" / "Voice call") and sanitization
 * - Context note keeps latest 8,000 chars of transcript
 * - readSession decoration adds liveCalls + synthetic liveCall turns without duplicating
 * - deleteThread cleans up stored call records
 */
fun main() {
    val root = Files.createTempDirectory("live-call-repo-test").toFile()
    try {
        val repo = LiveCallRepository(root)
        check(LiveCallRepository.defaultTitle(Locale.SIMPLIFIED_CHINESE) == "语音通话")
        check(LiveCallRepository.defaultTitle(Locale.US) == "Voice call")
        check(LiveCallRepository.sanitizeTitle("  “周末聚餐安排。”\n", "Voice call") == "周末聚餐安排")
        check(LiveCallRepository.sanitizeTitle("   ", "Voice call") == "Voice call")

        val input = JSONObject()
            .put("callId", "call-1")
            .put("threadId", "thread-abc")
            .put("startedAt", 1_700_000_000_000L)
            .put("endedAt", 1_700_000_178_000L)
            .put("durationSec", 178)
            .put("provider", "grok-live")
            .put("endReason", "user_hangup")
            .put("transcript", JSONArray()
                .put(JSONObject().put("role", "assistant").put("text", "你好，有什么可以帮你？").put("at", 1_700_000_001_000L))
                .put(JSONObject().put("role", "user").put("text", "帮我总结一下今天的日程").put("at", 1_700_000_005_000L)))

        val (saved1, inserted1) = repo.saveOnce(input, "语音通话")
        check(inserted1 && saved1.getString("title") == "语音通话" && saved1.getInt("durationSec") == 178)
        val (saved2, inserted2) = repo.saveOnce(input, "语音通话")
        check(!inserted2 && saved2.getString("callId") == "call-1")
        check(repo.list("thread-abc").length() == 1)

        val updated = repo.updateTitle("thread-abc", "call-1", "“日程总结与安排”")
        check(updated != null && updated.getString("title") == "日程总结与安排")

        val thread = JSONObject().put("id", "thread-abc").put("turns", JSONArray())
        repo.decorate(thread)
        repo.decorate(thread) // Idempotent decoration
        check(thread.getJSONArray("liveCalls").length() == 1)
        check(thread.getJSONArray("turns").length() == 1)
        val item = thread.getJSONArray("turns").getJSONObject(0).getJSONArray("items").getJSONObject(0)
        check(item.getString("type") == "liveCall" && item.getString("title") == "日程总结与安排")

        // Latest 8,000 chars bound in contextNote.
        val longTranscript = JSONArray()
        for (i in 1..40) {
            longTranscript.put(JSONObject().put("role", if (i % 2 == 0) "assistant" else "user")
                .put("text", "msg-$i-" + "x".repeat(400)))
        }
        val longCall = JSONObject().put("title", "Long call").put("durationSec", 300)
            .put("endReason", "idle_timeout").put("transcript", longTranscript)
        val note = LiveCallRepository.contextNote(longCall)
        check(note.contains("idle_timeout"))
        check(note.contains("msg-40-")) { "contextNote must keep the latest entries" }
        check(!note.contains("msg-1-")) { "contextNote must drop oldest entries past 8,000 chars" }
        check(note.length <= LiveCallRepository.MAX_CONTEXT_CHARS + 300) { "note too long: ${note.length}" }

        repo.deleteThread("thread-abc")
        check(repo.list("thread-abc").length() == 0)
        println("PASS LiveCallRepositoryTest: idempotency, title fallback/sanitize, 8000-char context, decorate, delete")
    } finally {
        root.deleteRecursively()
    }
}
