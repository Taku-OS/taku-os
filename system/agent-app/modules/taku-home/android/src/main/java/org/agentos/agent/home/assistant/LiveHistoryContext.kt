package org.agentos.agent.home.assistant

import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID

/** A fixed authoritative snapshot; subsequent pages cannot silently mix changing records. */
internal class LiveHistoryContext {
  private val snapshots = linkedMapOf<String, String>()

  fun clear() { snapshots.clear() }

  fun start(text: String): JSONObject {
    require(text.length <= 8 * 1024 * 1024) { "History exceeds gateway budget" }
    val token = UUID.randomUUID().toString()
    while (snapshots.size >= 3 || snapshots.values.sumOf { it.length } + text.length > 8 * 1024 * 1024)
      snapshots.remove(snapshots.keys.first())
    snapshots[token] = text
    return page(token, 0)
  }

  fun page(cursor: String, offset: Int): JSONObject {
    val text = snapshots[cursor] ?: throw IllegalArgumentException("History cursor expired")
    require(offset in 0..text.length) { "Invalid history cursor or offset" }
    require(offset == 0 || offset == text.length || !Character.isLowSurrogate(text[offset])) { "Invalid character offset" }
    var end = minOf(text.length, offset + 1600)
    if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
    return JSONObject().put("cursor", cursor).put("offset", offset)
      .put("totalLength", text.length).put("content", text.substring(offset, end)).put("hasMore", end < text.length)
      .put("nextOffset", if (end < text.length) end else JSONObject.NULL)
  }

  companion object {
    /** Exact authority projection: never infer the task's turn from the newest thread turn. */
    fun read(scope: String, threadId: String?, taskId: String?, request: (String, JSONObject) -> JSONObject): JSONObject =
      when (scope) {
        "threads" -> request("listThreads", JSONObject())
        "session" -> request("readSession", JSONObject().put("threadId", threadId).put("refresh", true))
        "task" -> {
          val detail = request("readTaskDetail", JSONObject().put("taskId", taskId))
          val owner = detail.optString("threadId")
          val turnId = detail.optString("turnId")
          if (owner.isNotBlank() && turnId.isNotBlank()) {
            try {
              val session = request("readSession", JSONObject().put("threadId", owner).put("refresh", true))
              val thread = session.optJSONObject("thread")
              val turns = thread?.optJSONArray("turns")
              val turn = if (thread?.optString("id") == owner)
                (0 until (turns?.length() ?: 0)).asSequence().mapNotNull { turns?.optJSONObject(it) }
                  .firstOrNull { it.optString("id") == turnId } else null
              if (turn != null) detail.put("turn", turn)
              detail.put("stepsAvailable", turn != null)
            } catch (failure: GatewayException) {
              if (failure.code == "INPUT_REVOKED") throw failure
              detail.put("stepsAvailable", false)
            }
          } else detail.put("stepsAvailable", false)
          detail
        }
        else -> throw GatewayException("INVALID_ARGUMENT", "Unknown history scope")
      }

    /** Serialize recent conversation first, with readable messages instead of raw tool logs.
     * Keep the full projected turn list available through the cursor, newest to oldest. */
    fun queryText(scope: String, value: JSONObject): String {
      fun field(key: String, v: Any?): String =
        JSONObject.quote(key) + ":" + (if (v == null) "null" else if (v is String) JSONObject.quote(v) else v.toString())
      if (scope == "task") {
        val keys = listOf("state", "resultAvailable", "reply", "taskId", "resultCode", "threadId", "turnId", "prompt", "message", "stepsAvailable", "turn")
        return keys.filter { value.has(it) }.joinToString(",", "{", "}") { field(it, value.opt(it)) }
      }
      if (scope != "session") return value.toString()
      val thread = value.optJSONObject("thread") ?: return value.toString()
      val turns = thread.optJSONArray("turns") ?: JSONArray()
      val projected = JSONArray()
      for (i in turns.length() - 1 downTo 0) {
        val turn = turns.optJSONObject(i) ?: continue
        val readable = messages(turn)
        projected.put(JSONObject().put("id", turn.opt("id")).put("state", turn.opt("state") ?: turn.opt("status"))
          .put("messages", JSONArray(readable.map { (role, text) -> JSONObject().put("role", role).put("text", text) })))
      }
      val metadata = JSONObject()
      for (key in listOf("historyStatus", "historyComplete", "historyError", "totalTurns", "knownEmpty", "native", "task", "runtime")) {
        if (value.has(key)) metadata.put(key, value.opt(key))
        else if (thread.has(key)) metadata.put(key, thread.opt(key))
      }
      return "{" + field("threadId", thread.opt("id")) + "," + field("historyComplete", value.opt("historyComplete")) + "," +
        field("historyStatus", value.opt("historyStatus")) + "," + field("turns", projected) + "," + field("metadata", metadata) + "}"
    }

    fun bounded(turns: List<Pair<String, String>>): List<Pair<String, String>> {
      var remaining = 12_000
      return turns.takeLast(24).asReversed().takeWhile {
        remaining -= it.second.length
        remaining >= 0
      }.asReversed()
    }

    /** Recent user and readable assistant messages only, not tool arguments or raw execution logs. */
    fun recent(session: JSONObject): List<Pair<String, String>> {
      val turns = session.optJSONObject("thread")?.optJSONArray("turns") ?: return emptyList()
      val collected = mutableListOf<Pair<String, String>>()
      for (i in maxOf(0, turns.length() - 12) until turns.length()) {
        val turn = turns.optJSONObject(i) ?: continue
        collected.addAll(messages(turn).map { (role, text) -> role to text.take(1200) })
      }
      return collected.takeLast(12)
    }

    private fun messages(turn: JSONObject): List<Pair<String, String>> {
        val messages = mutableListOf<Pair<String, String>>()
        val items = turn.optJSONArray("items") ?: return messages
        val replies = turn.optJSONObject("mainReplies")
        val shown = HashSet<String>()
        for (j in 0 until items.length()) {
          val item = items.optJSONObject(j) ?: continue
          when (item.optString("type")) {
            "userMessage" -> {
              val content = item.optJSONArray("content") ?: continue
              val text = (0 until content.length()).mapNotNull { content.optJSONObject(it) }
                .filter { it.optString("type") == "text" }.joinToString("\n") { it.optString("text") }
              if (text.isNotBlank()) messages.add("user" to text)
            }
            "agentMessage" -> if (item.optString("phase") != "commentary") {
              val replyId = item.optString("replyId").takeIf(String::isNotBlank) ?: replies?.keys()?.asSequence()?.firstOrNull { key ->
                val ids = replies.optJSONObject(key)?.optJSONObject("provenance")?.optJSONArray("sourceItemIds")
                (0 until (ids?.length() ?: 0)).any { ids?.optString(it) == item.optString("id") }
              }
              if (replyId != null && !shown.add(replyId)) continue
              val text = replyId?.let { replies?.optJSONObject(it)?.optString("readableText") } ?: item.optString("text")
              if (text.isNotBlank() && !text.startsWith("@taku.reply/")) messages.add("model" to text)
            }
          }
        }
      return messages
    }
  }
}
