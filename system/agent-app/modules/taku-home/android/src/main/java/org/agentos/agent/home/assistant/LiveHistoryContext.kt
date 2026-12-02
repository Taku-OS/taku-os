package org.agentos.agent.home.assistant

import org.json.JSONObject
import java.util.UUID

/** A fixed authoritative snapshot; subsequent pages cannot silently mix changing records. */
internal class LiveHistoryContext {
  private var snapshot: String? = null
  private var token: String? = null

  fun clear() { snapshot = null; token = null }

  fun start(text: String): JSONObject {
    require(text.length <= 8 * 1024 * 1024) { "History exceeds gateway budget" }
    snapshot = text
    token = UUID.randomUUID().toString()
    return page(token!!, 0)
  }

  fun page(cursor: String, offset: Int): JSONObject {
    val text = snapshot ?: throw IllegalArgumentException("History cursor expired")
    require(cursor == token && offset in 0..text.length) { "Invalid history cursor or offset" }
    require(offset == 0 || offset == text.length || !Character.isLowSurrogate(text[offset])) { "Invalid character offset" }
    var end = minOf(text.length, offset + 1600)
    if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
    return JSONObject().put("cursor", cursor).put("offset", offset)
      .put("content", text.substring(offset, end)).put("hasMore", end < text.length)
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
      val messages = mutableListOf<Pair<String, String>>()
      for (i in maxOf(0, turns.length() - 12) until turns.length()) {
        val turn = turns.optJSONObject(i) ?: continue
        val items = turn.optJSONArray("items") ?: continue
        val replies = turn.optJSONObject("mainReplies")
        val shown = HashSet<String>()
        for (j in 0 until items.length()) {
          val item = items.optJSONObject(j) ?: continue
          when (item.optString("type")) {
            "userMessage" -> {
              val content = item.optJSONArray("content") ?: continue
              val text = (0 until content.length()).mapNotNull { content.optJSONObject(it) }
                .filter { it.optString("type") == "text" }.joinToString("\n") { it.optString("text") }
              if (text.isNotBlank()) messages.add("user" to text.take(1200))
            }
            "agentMessage" -> if (item.optString("phase") != "commentary") {
              val replyId = item.optString("replyId").takeIf(String::isNotBlank) ?: replies?.keys()?.asSequence()?.firstOrNull { key ->
                val ids = replies.optJSONObject(key)?.optJSONObject("provenance")?.optJSONArray("sourceItemIds")
                (0 until (ids?.length() ?: 0)).any { ids?.optString(it) == item.optString("id") }
              }
              if (replyId != null && !shown.add(replyId)) continue
              val text = replyId?.let { replies?.optJSONObject(it)?.optString("readableText") } ?: item.optString("text")
              if (text.isNotBlank() && !text.startsWith("@taku.reply/")) messages.add("model" to text.take(1200))
            }
          }
        }
      }
      return messages.takeLast(12)
    }
  }
}
