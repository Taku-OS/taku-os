package org.agentos.agent.home.steward

import org.json.JSONArray
import org.json.JSONObject

/** The request waiting on the Activity island, as data for StewardIsland and SystemUI. */
object StewardIslandPlan {
  const val VERSION = 2
  const val MAX_LIFETIME_S = 43200
  const val MAX_LIFETIME_MS = MAX_LIFETIME_S * 1000L
  const val COMPACT_LIMIT = 8
  const val TITLE_LIMIT = 80
  const val BODY_LIMIT = 2000
  const val MAX_PAYLOAD_BYTES = 8192
  const val PIC = "steward"
  const val PIC_CODEX = "codex"
  const val PIC_CLAUDE = "claude"
  /** SystemUI uses this background for contrast when the app defers to the default material. */
  const val DEFAULT_BACKGROUND = "#121212"
  const val ACCENT = "#FF7A45"
  /** An event can reach the phone ahead of the bridge's session list. */
  const val PENDING_GRACE_MS = 15_000L

  enum class Attention { APPROVAL, QUESTION }

  data class Session(
    val computerId: String, val sessionId: String, val title: String, val attention: Attention,
    val summary: String, val updatedAt: Long, val requestId: String = "", val approvalId: String = "",
    val provider: String = "",
  ) {
    val key: String get() = "$computerId/$sessionId"
  }

  data class Pending(val session: Session, val failed: Boolean = false) {
    val at: Long get() = session.updatedAt
  }

  data class Item(val session: Session, val pending: Pending?) {
    val key: String get() = session.key
    val question: Boolean get() = session.attention == Attention.QUESTION
    val approvalId: String get() = pending?.session?.approvalId ?: session.approvalId
    val provider: String get() = normalizeProvider(session.provider).ifBlank { normalizeProvider(pending?.session?.provider.orEmpty()) }
    val canApprove: Boolean get() = !question && approvalId.isNotBlank() && pending?.failed != true
  }

  enum class Target { OPEN_SESSION, APPROVE_ONCE }

  data class Button(val key: String, val label: String, val target: Target)

  data class Island(
    val payload: JSONObject, val title: String, val text: String,
    val buttons: List<Button>, val tap: Button, val lead: Item, val pic: String = PIC,
  )

  fun normalizeProvider(raw: String): String {
    val value = raw.trim().lowercase()
    return when {
      value.startsWith("claude") -> PIC_CLAUDE
      value.startsWith("codex") -> PIC_CODEX
      else -> ""
    }
  }

  fun parseSessions(json: String): List<Session> {
    val list = JSONObject(json).optJSONArray("sessions") ?: return emptyList()
    return (0 until list.length()).mapNotNull { index ->
      val value = list.optJSONObject(index) ?: return@mapNotNull null
      if (value.optString("status") != "needs_you") return@mapNotNull null
      val attention = when (value.optString("attention")) {
        "approval" -> Attention.APPROVAL
        "question" -> Attention.QUESTION
        else -> return@mapNotNull null
      }
      Session(value.optString("computerId"), value.optString("sessionId"), value.optString("title"),
        attention, value.optString("summary"), value.optLong("updatedAt"), value.optString("requestId"),
        value.optString("approvalId"), normalizeProvider(value.optString("provider")))
        .takeIf { it.computerId.isNotBlank() && it.sessionId.isNotBlank() }
    }
  }

  fun parseSynced(json: String): Map<String, Long> {
    val value = JSONObject(json).optJSONObject("synced") ?: return emptyMap()
    return value.keys().asSequence().associateWith { value.optLong(it) }
  }

  /** Keeps an acknowledged request off the island while an older snapshot still lists it. */
  class Sessions {
    private var rows = emptyMap<String, Session>()
    private val resolved = HashMap<String, Session>()

    val waiting: Collection<Session> get() = rows.values

    /** Returns the requests that disappeared or changed kind in the latest list. */
    fun sync(incoming: List<Session>): Set<String> {
      val previous = rows
      val next = incoming.associateBy { it.key }
      resolved.entries.removeAll { (key, old) ->
        val row = next[key]
        row == null || row.attention != old.attention || row.updatedAt > old.updatedAt || differentRequest(old, row)
      }
      rows = next.filterKeys { it !in resolved }
      return previous.keys - rows.keys
    }

    fun resolve(key: String, requestId: String = ""): Boolean {
      val row = rows[key] ?: return false
      resolved[key] = row.copy(requestId = requestId.ifBlank { row.requestId })
      rows = rows - key
      return true
    }
  }

  /**
   * A request event can supply the action before lists catch up. A recent read from a followed
   * computer, or unpairing it, retires an event the list has never confirmed.
   */
  fun merge(sessions: Collection<Session>, synced: Map<String, Long>?, pending: Map<String, Pending>, now: Long): List<Item> {
    val byKey = sessions.associateBy { it.key }
    val listed = byKey.values.map { row ->
      val detail = pending[row.key]?.takeIf { it.session.attention == row.attention && !differentRequest(row, it.session)
        && now - it.at < MAX_LIFETIME_MS }
      Item(row, detail)
    }
    val unseen = pending.values.filter { detail ->
      val row = detail.session
      val read = synced?.get(row.computerId)
      row.key !in byKey && now - detail.at < MAX_LIFETIME_MS &&
        (synced == null || (read != null && read < detail.at + PENDING_GRACE_MS))
    }.map { Item(it.session, it) }
    return (listed + unseen).sortedByDescending { it.session.updatedAt }
  }

  private fun differentRequest(first: Session, second: Session): Boolean =
    first.requestId.isNotEmpty() && second.requestId.isNotEmpty() && first.requestId != second.requestId

  private fun compactText(items: List<Item>): String = when (items.size) {
    1 -> if (items[0].question) "Reply" else "Approve"
    in 2..9 -> "${items.size} needs"
    else -> "9+ needs"
  }

  fun plan(items: List<Item>, alert: Boolean, timeoutS: Int): Island? {
    if (items.isEmpty() || timeoutS < 1) return null
    val lead = items.first()
    val open = if (lead.question) Button("reply", "Reply", Target.OPEN_SESSION)
      else Button("open_session", "Open session", Target.OPEN_SESSION)
    val buttons = if (lead.canApprove) listOf(open, Button("approve_once", "Approve once", Target.APPROVE_ONCE)) else listOf(open)
    val title = clamp(lead.session.title.ifBlank { "Session" }, TITLE_LIMIT)
    val line = lead.session.summary.takeIf { lead.session.requestId.isNotBlank() && it.isNotBlank() }
      ?: lead.pending?.session?.summary?.takeIf { it.isNotBlank() }
      ?: lead.session.summary.ifBlank { if (lead.question) "A question needs your reply" else "Approval needed" }
    val pic = when (lead.provider) {
      PIC_CODEX -> PIC_CODEX
      PIC_CLAUDE -> PIC_CLAUDE
      else -> PIC
    }
    val tint = pic != PIC_CLAUDE
    val expanded = JSONObject().put("template", "basic").put("title", title).put("body", clamp(line, BODY_LIMIT))
      // Full-colour marks (Claude) pass expanded.pic so SystemUI skips white tinting; monochrome
      // marks (Codex, fallback) omit it so SystemUI tints Notification.smallIcon to palette.primary.
      .apply { if (!tint) put("pic", pic) }
      .put("actions", JSONArray(buttons.map { it.key })).put("primaryAction", buttons.last().key).put("tapAction", open.key)
      .put("accentColor", ACCENT)
    val payload = JSONObject().put("version", VERSION)
      .put("compact", JSONObject()
        .put("a", JSONObject().put("type", "icon").put("pic", pic).put("tint", tint).put("contentDescription", "My projects"))
        .put("b", JSONObject().put("type", "text").put("text", compactText(items)).put("emphasis", "accent")))
      .put("expanded", expanded)
      .put("tap", "expand")
      .put("cardPosition", "below")
      .put("alert", alert)
      .put("timeoutS", timeoutS.coerceIn(1, MAX_LIFETIME_S))
    // Escaped text can exceed the byte cap even when it fits the field's character limit.
    while (payload.toString().toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
      val current = expanded.getString("body")
      expanded.put("body", clamp(current, current.codePointCount(0, current.length) / 2))
    }
    return Island(payload, title, clamp(line, 140), buttons, open, lead, pic)
  }

  /**
   * Remaining island time for a business activity that began at [startedAt] (wall clock). A cancel
   * and repost never restarts the 12 hours: the start is kept until no request remains.
   */
  fun timeoutS(startedAt: Long, now: Long): Int {
    val left = startedAt + MAX_LIFETIME_MS - now
    return if (left <= 0) 0 else ((left + 999) / 1000).toInt().coerceIn(1, MAX_LIFETIME_S)
  }

  /** At most [limit] code points on one or more lines, ellipsized. */
  fun clamp(text: String, limit: Int): String {
    val trimmed = text.trim()
    if (trimmed.codePointCount(0, trimmed.length) <= limit) return trimmed
    val end = trimmed.offsetByCodePoints(0, limit - 1)
    return trimmed.substring(0, end).trimEnd() + "…"
  }

  /** WCAG 2 contrast ratio of two `#RRGGBB` colours (the same formula SystemUI checks). */
  fun contrast(first: String, second: String): Double {
    fun luminance(hex: String): Double {
      val rgb = hex.removePrefix("#").toInt(16)
      val channels = listOf((rgb shr 16) and 255, (rgb shr 8) and 255, rgb and 255).map {
        val c = it / 255.0
        if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
      }
      return 0.2126 * channels[0] + 0.7152 * channels[1] + 0.0722 * channels[2]
    }
    val a = luminance(first)
    val b = luminance(second)
    return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
  }

  /**
   * When the island asks SystemUI to open its card (`alert: true`): only when a request that was
   * not waiting before appears, the phone is in use, and the last alert is at least [COOLDOWN_MS]
   * old (SystemUI keeps the same cooldown). The flag then stays true for [HOLD_MS], so a quick
   * content update cannot replace the rising edge before SystemUI reads it, and drops back to
   * false afterwards so a later request can rise again.
   */
  class AlertGate {
    private var seen: Set<String> = emptySet()
    private val alerted = HashMap<String, Long>()
    private var lastAlertAt: Long? = null

    /** Records the requests now waiting; answers whether this update starts an alert. */
    fun update(pendingKeys: Set<String>, usable: Boolean, now: Long): Boolean {
      val fresh = pendingKeys - seen
      seen = pendingKeys
      alerted.keys.retainAll(pendingKeys)
      val last = lastAlertAt
      if (fresh.isEmpty() || !usable || (last != null && now - last < COOLDOWN_MS)) return false
      lastAlertAt = now
      for (key in fresh) alerted[key] = now
      return true
    }

    /** The `alert` value to send now. */
    fun alerting(now: Long): Boolean = lastAlertAt?.let { now - it < HOLD_MS } ?: false

    /** Milliseconds until [alerting] turns false, or null when it already is. */
    fun holdLeft(now: Long): Long? = lastAlertAt?.let { HOLD_MS - (now - it) }?.takeIf { it > 0 }

    /** Whether the island card already interrupted for [key] (its own heads-up is then redundant). */
    fun claimed(key: String, now: Long): Boolean = alerted[key]?.let { now - it < COOLDOWN_MS } == true

    /** No requests remain: a later request is new again; the cooldown itself survives (as in SystemUI). */
    fun reset() {
      seen = emptySet()
      alerted.clear()
    }

    companion object {
      const val COOLDOWN_MS = 30_000L
      /** Longer than SystemUI's 5-second alert window. */
      const val HOLD_MS = 6_000L
    }
  }
}
