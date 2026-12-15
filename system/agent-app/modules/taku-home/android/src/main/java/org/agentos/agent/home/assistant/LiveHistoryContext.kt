package org.agentos.agent.home.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Durable conversation and task history for Live Talk, read from the same Agent gateway as the chat:
 * the recent turns preloaded when Live Talk opens, and `taku_agent(action="history")` pages.
 *
 * A query is projected once into readable text and kept as a snapshot; its pages are cut from that
 * snapshot through an opaque cursor (`<snapshot>:<offset>`), so later pages never mix changing
 * records. A few snapshots are kept per Live Talk session; an evicted one asks for a new query.
 * A projection longer than [MAX_SNAPSHOT_CHARS] keeps only its beginning: every page of it then says
 * `truncated` with the projection's full length, so the cut JSON is never presented as complete.
 */
internal class LiveHistoryContext {
  private class Snapshot(val text: String, val fullLength: Int) {
    val truncated get() = text.length < fullLength
  }
  private val snapshots = LinkedHashMap<String, Snapshot>()

  fun start(text: String): JSONObject {
    val token = UUID.randomUUID().toString()
    var end = minOf(text.length, MAX_SNAPSHOT_CHARS)
    // Never keep half of a surrogate pair at the cut.
    if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
    val kept = text.substring(0, end)
    while (snapshots.size >= MAX_SNAPSHOTS || snapshots.isNotEmpty() && snapshots.values.sumOf { it.text.length } + kept.length > MAX_SNAPSHOT_CHARS)
      snapshots.remove(snapshots.keys.first())
    snapshots[token] = Snapshot(kept, text.length)
    return page(token, 0)
  }

  fun page(cursor: String): JSONObject {
    val token = cursor.substringBeforeLast(':', "")
    val offset = cursor.substringAfterLast(':', "").toIntOrNull() ?: throw IllegalArgumentException("Invalid history cursor")
    return page(token, offset)
  }

  private fun page(token: String, offset: Int): JSONObject {
    val snapshot = snapshots[token] ?: throw IllegalArgumentException("History cursor expired")
    val text = snapshot.text
    require(offset in 0..text.length) { "Invalid history cursor" }
    var end = minOf(text.length, offset + PAGE_CHARS)
    // Never split a surrogate pair across pages.
    if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
    val more = end < text.length
    return JSONObject().put("content", text.substring(offset, end)).put("hasMore", more)
      .put("nextCursor", if (more) "$token:$end" else JSONObject.NULL)
      .put("offset", offset).put("totalLength", text.length)
      .put("truncated", snapshot.truncated)
      .apply { if (snapshot.truncated) put("fullLength", snapshot.fullLength) }
  }

  companion object {
    const val PAGE_CHARS = 2_400
    private const val MAX_SNAPSHOTS = 4
    /** Characters of one history query kept for paging (and of all kept queries together). */
    const val MAX_SNAPSHOT_CHARS = 1_000_000
    /** What one Live Talk open restores: the Audio Engine accepts at most 24 turns and 12,000 characters. */
    const val MAX_TURNS = 24
    const val MAX_CHARS = 12_000
    const val DEFAULT_LIMIT = 10
    const val MAX_LIMIT = 50
    val SCOPES = setOf("session", "task")

    /** Reads [scope] through [request] (a gateway call) and projects it into the text a page shows. */
    fun query(scope: String, threadId: String?, taskId: String?, limit: Int, request: (String, JSONObject) -> JSONObject): String =
      when (scope) {
        "session" -> session(request("readSession", JSONObject().put("threadId", threadId).put("refresh", true)), limit)
        "task" -> request("readTaskDetail", JSONObject().put("taskId", taskId)).let { detail ->
          val out = JSONObject()
          for (key in listOf("taskId", "state", "prompt", "message", "threadId", "turnId", "resultAvailable", "resultCode", "reply"))
            if (detail.has(key)) out.put(key, detail.get(key))
          // The steps the task took live in its own turn of its own conversation, never the newest one.
          val owner = detail.optString("threadId")
          val turnId = detail.optString("turnId")
          val turn = if (owner.isBlank() || turnId.isBlank()) null else runCatching {
            val turns = request("readSession", JSONObject().put("threadId", owner).put("refresh", true))
              .optJSONObject("thread")?.optJSONArray("turns")
            (0 until (turns?.length() ?: 0)).mapNotNull { turns?.optJSONObject(it) }.firstOrNull { it.optString("id") == turnId }
          }.getOrNull()
          out.put("steps", turn?.let(::steps) ?: JSONObject.NULL)
          out.toString()
        }
        else -> throw IllegalArgumentException("Unknown history scope")
      }

    /** The [limit] most recent turns of one conversation, newest first, with readable messages only. */
    private fun session(value: JSONObject, limit: Int): String {
      val thread = value.optJSONObject("thread") ?: return JSONObject().put("turns", JSONArray()).toString()
      val turns = thread.optJSONArray("turns") ?: JSONArray()
      val out = JSONArray()
      for (i in turns.length() - 1 downTo maxOf(0, turns.length() - limit)) {
        val turn = turns.optJSONObject(i) ?: continue
        out.put(JSONObject().put("id", turn.opt("id")).put("state", turn.opt("state") ?: turn.opt("status"))
          .put("messages", JSONArray(messages(turn).map { (role, text) -> JSONObject().put("role", role).put("text", text) })))
      }
      return JSONObject().put("threadId", thread.opt("id")).put("totalTurns", value.opt("totalTurns") ?: turns.length())
        .put("historyComplete", value.opt("historyComplete") ?: JSONObject.NULL).put("turns", out).toString()
    }

    /** Recent user and assistant messages of a `readSession` result, oldest first, within one open's bounds. */
    fun recent(session: JSONObject): List<Pair<String, String>> {
      val turns = session.optJSONObject("thread")?.optJSONArray("turns") ?: return emptyList()
      val collected = ArrayList<Pair<String, String>>()
      for (i in maxOf(0, turns.length() - 12) until turns.length())
        turns.optJSONObject(i)?.let { turn -> collected.addAll(messages(turn).map { (role, text) -> role to text.take(1_200) }) }
      return bounded(collected.takeLast(12))
    }

    /** The newest turns that fit one Live Talk open (24 turns, 12,000 characters), oldest first. */
    fun bounded(turns: List<Pair<String, String>>): List<Pair<String, String>> {
      var remaining = MAX_CHARS
      return turns.takeLast(MAX_TURNS).asReversed().takeWhile { remaining -= it.second.length; remaining >= 0 }.asReversed()
    }

    /** User messages and final assistant replies of one turn; tool arguments and raw logs are left out. */
    private fun messages(turn: JSONObject): List<Pair<String, String>> {
      val out = ArrayList<Pair<String, String>>()
      val items = turn.optJSONArray("items") ?: return out
      val replies = turn.optJSONObject("mainReplies")
      val shown = HashSet<String>()
      for (j in 0 until items.length()) {
        val item = items.optJSONObject(j) ?: continue
        when (item.optString("type")) {
          "userMessage" -> {
            val content = item.optJSONArray("content") ?: continue
            val text = (0 until content.length()).mapNotNull { content.optJSONObject(it) }
              .filter { it.optString("type") == "text" }.joinToString("\n") { it.optString("text") }.trim()
            if (text.isNotBlank()) out.add("user" to text)
          }
          "agentMessage" -> if (item.optString("phase") != "commentary") {
            val replyId = item.optString("replyId").takeIf(String::isNotBlank) ?: replies?.keys()?.asSequence()?.firstOrNull { key ->
              val ids = replies.optJSONObject(key)?.optJSONObject("provenance")?.optJSONArray("sourceItemIds")
              (0 until (ids?.length() ?: 0)).any { ids?.optString(it) == item.optString("id") }
            }
            if (replyId != null && !shown.add(replyId)) continue
            val text = (replyId?.let { replies?.optJSONObject(it)?.optString("readableText") } ?: item.optString("text")).trim()
            if (text.isNotBlank() && !text.startsWith("@taku.reply/")) out.add("model" to text)
          }
          "liveCall" -> {
            val title = item.optString("title").trim()
            val transcript = item.optJSONArray("transcript")
            val entries = ArrayList<Pair<String, String>>()
            var remaining = 8_000
            if (transcript != null) {
              for (k in transcript.length() - 1 downTo 0) {
                val entry = transcript.optJSONObject(k) ?: continue
                val text = entry.optString("text").trim()
                if (text.isEmpty()) continue
                val role = if (entry.optString("role") == "assistant") "model" else "user"
                val bounded = if (text.length > remaining) text.takeLast(remaining) else text
                entries.add(role to bounded)
                remaining -= bounded.length
                if (remaining <= 0) break
              }
              entries.reverse()
            }
            if (title.isNotEmpty()) out.add("model" to "[Voice call: $title]")
            out.addAll(entries)
          }
        }
      }
      return out
    }

    /** What a task's turn did, in order: its messages and the titles of the tools it used. */
    private fun steps(turn: JSONObject): JSONArray {
      val out = JSONArray()
      val items = turn.optJSONArray("items") ?: return out
      for (j in 0 until items.length()) {
        val item = items.optJSONObject(j) ?: continue
        val type = item.optString("type")
        val text = when (type) {
          "userMessage" -> item.optJSONArray("content")?.let { c ->
            (0 until c.length()).mapNotNull { c.optJSONObject(it) }.filter { it.optString("type") == "text" }.joinToString("\n") { it.optString("text") }
          }
          "agentMessage" -> item.optString("text").takeUnless { it.startsWith("@taku.reply/") }
          "reasoning" -> item.optJSONArray("summary")?.let { s -> (0 until s.length()).joinToString(" ") { s.optString(it) } }?.take(300)
          else -> listOf("title", "tool", "command", "server").mapNotNull { k -> item.optString(k).takeIf(String::isNotBlank) }.joinToString(" ").take(300)
        }?.trim()
        if (!text.isNullOrBlank()) out.put(JSONObject().put("type", type).put("text", text))
      }
      return out
    }
  }
}
