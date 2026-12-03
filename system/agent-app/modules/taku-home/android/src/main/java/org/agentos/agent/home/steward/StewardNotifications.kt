package org.agentos.agent.home.steward

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import org.agentos.agent.home.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * My projects' lock-screen cards: one standard Android notification per bridge event that needs a
 * person (approval asked, question asked, review ready, run failed), never a running summary.
 * SystemUI's TakuNotificationCardView draws it: the project as title, time, the computer on the
 * right, one short line with the core action ([summary]: "Run npx prisma migrate dev") and at most
 * two buttons, the last one primary — so [Event.secondary] (Open session) is added first and
 * [Event.primary] (Approve once / Reply / Review diff) second. No expanded text style: the
 * unlocked banner stays one line tall. Requests also appear on the Activity island ([StewardIsland]).
 */
object StewardNotifications {
  const val ACTION_APPROVE = "org.agentos.agent.steward.APPROVE_ONCE"
  const val EXTRA_COMPUTER = "computerId"
  const val EXTRA_SESSION = "sessionId"
  const val EXTRA_APPROVAL = "approvalId"
  const val EXTRA_EVENT = "eventId"
  private const val CHANNEL_NEEDS_YOU = "steward-needs-you"
  private const val CHANNEL_UPDATES = "steward-updates"
  private const val ID = 0x5354
  private const val PREFS = "taku-steward-notifications"
  private const val SEEN = "seen"
  private const val SEEN_LIMIT = 256
  private const val BODY_LIMIT = 140
  /** About one line of the banner at the default font size. */
  internal const val SUMMARY_LIMIT = 72
  private val AGENT_LEAD = Regex(
    "^(?:Claude Code|Claude|Codex)\\s+(?:wants to|would like to|is asking to|asks to|needs to|is waiting to)\\s+",
    RegexOption.IGNORE_CASE,
  )

  val KINDS = setOf("approval_requested", "question_asked", "review_ready", "run_failed")

  data class Action(val id: String, val label: String)

  data class Event(
    val eventId: String, val kind: String, val computerId: String, val computerName: String, val sessionId: String,
    val provider: String, val title: String, val body: String, val primary: Action, val secondary: Action, val approvalId: String,
    val sessionTitle: String,
  ) {
    val canApprove: Boolean get() = kind == "approval_requested" && primary.id == "approve_once" && approvalId.isNotBlank()
    val needsYou: Boolean get() = kind == "approval_requested" || kind == "question_asked"

    companion object {
      /** The JS payload (see src/steward/native.ts `notificationPayload`), or null when it is not one of the four kinds. */
      fun parse(json: JSONObject): Event? {
        val kind = json.optString("kind")
        val eventId = json.optString("eventId")
        val sessionId = json.optString("sessionId")
        val computerId = json.optString("computerId")
        if (kind !in KINDS || eventId.isBlank() || sessionId.isBlank() || computerId.isBlank()) return null
        fun action(key: String, fallback: Action): Action {
          val value = json.optJSONObject(key) ?: return fallback
          return Action(value.optString("id").ifBlank { fallback.id }, value.optString("label").ifBlank { fallback.label })
        }
        return Event(
          eventId, kind, computerId, json.optString("computerName"), sessionId,
          if (json.optString("provider").startsWith("claude")) "claude" else "codex",
          json.optString("title").ifBlank { "My projects" }, json.optString("body"),
          action("primary", defaultPrimary(kind)), action("secondary", Action("open_session", "Open session")),
          json.opt(EXTRA_APPROVAL) as? String ?: "", json.optString("sessionTitle").ifBlank { "Session" },
        )
      }

      fun defaultPrimary(kind: String): Action = when (kind) {
        "approval_requested" -> Action("approve_once", "Approve once")
        "question_asked" -> Action("reply", "Reply")
        "review_ready" -> Action("review_diff", "Review diff")
        else -> Action("open_session", "View details")
      }
    }
  }

  fun tag(computerId: String, sessionId: String) = "steward:$computerId:$sessionId"

  /** Posts [event] once; a replayed event id is ignored. Returns whether a card was posted. */
  fun post(context: Context, event: Event): Boolean {
    if (!remember(context, event.eventId)) return false
    return show(context, event, failed = false)
  }

  /** Replaces the card after Approve once could not reach the computer, keeping Open session. */
  fun approvalFailed(context: Context, event: Event) {
    show(context, event.copy(body = "Couldn’t reach ${event.computerName.ifBlank { "your environment" }}. Open the session to approve.",
      primary = Action("open_session", "Open session")), failed = true)
  }

  fun cancelRemoved(context: Context, removed: Set<String>, known: Set<String>) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    for (card in manager.activeNotifications) {
      if (card.id != ID) continue
      val owner = card.notification.extras.getString(EXTRA_COMPUTER)
        ?: known.filter { card.tag?.startsWith("steward:$it:") == true }.maxByOrNull { it.length }
      if (owner in removed) manager.cancel(card.tag, ID)
    }
  }

  fun cancel(context: Context, computerId: String, sessionId: String) {
    context.getSystemService(NotificationManager::class.java)?.cancel(tag(computerId, sessionId), ID)
  }

  fun finishApproval(context: Context, event: Event, failed: Boolean) {
    // Approve once may come from the island too; it learns the result even without this card.
    StewardIsland.approvalFinished(context, event, failed)
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val current = manager.activeNotifications.firstOrNull { it.tag == event.tag() && it.id == ID }
    if (current?.notification?.extras?.getString(EXTRA_EVENT) != event.eventId) return
    if (failed) approvalFailed(context, event) else cancel(context, event.computerId, event.sessionId)
  }

  private fun show(context: Context, event: Event, failed: Boolean): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    val body = summary(event)
    // A new approval or question also reaches the Activity island; when its card already opened
    // for it (phone in use), this card arrives without a second, black heads-up.
    val islandAlerted = event.needsYou && !failed && StewardIsland.claim(context, event, requestLine(event.body))
    ensureChannels(context, manager)
    val channel = if (event.needsYou) CHANNEL_NEEDS_YOU else CHANNEL_UPDATES
    if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
    val code = event.tag().hashCode()
    val open = sessionIntent(context, event, openDiff = false, code)
    val builder = Notification.Builder(context, channel)
      .setSmallIcon(R.drawable.steward_mark)
      .setLargeIcon(Icon.createWithBitmap(avatar(context, event.provider)))
      .setContentTitle(event.title)
      .setContentText(body)
      .setSubText(event.computerName.takeIf { it.isNotBlank() })
      .setShowWhen(true)
      .addExtras(android.os.Bundle().apply { putString(EXTRA_EVENT, event.eventId); putString(EXTRA_COMPUTER, event.computerId) })
      .setWhen(System.currentTimeMillis())
      .setContentIntent(if (event.kind == "review_ready") sessionIntent(context, event, openDiff = true, code + 1) else open)
      .setAutoCancel(true)
      .setOnlyAlertOnce(true)
      .setCategory(if (event.needsYou) Notification.CATEGORY_REMINDER else Notification.CATEGORY_STATUS)
      .setVisibility(Notification.VISIBILITY_PRIVATE)
      .setPublicVersion(publicVersion(context, event, channel))
    // The island card already took this interruption: no heads-up, sound or vibration of its own
    // (Notification.Builder has no setSilent; a lone child of a summary-alerting group never alerts).
    // The card itself stays in the shade and on the lock screen unchanged.
    if (islandAlerted) builder.setGroup("steward-quiet:${event.tag()}").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
    builder.addAction(action(event.secondary.label, open))
    val primary = when (event.primary.id) {
      "approve_once" -> if (event.canApprove && !failed) approveIntent(context, event, code + 2) else null
      "review_diff" -> sessionIntent(context, event, openDiff = true, code + 1)
      else -> open
    }
    if (primary != null && event.primary.label != event.secondary.label) builder.addAction(action(event.primary.label, primary))
    return try {
      manager.notify(event.tag(), ID, builder.build())
      true
    } catch (_: SecurityException) {
      false
    }
  }

  private fun Event.tag() = tag(computerId, sessionId)

  private fun fallbackBody(event: Event): String {
    val agent = if (event.provider == "claude") "Claude Code" else "Codex"
    return when (event.kind) {
      "approval_requested" -> "$agent wants to run a command."
      "question_asked" -> "$agent has a question."
      "review_ready" -> "Changes are ready to review."
      else -> "$agent stopped before finishing."
    }
  }

  private fun publicVersion(context: Context, event: Event, channel: String): Notification =
    Notification.Builder(context, channel)
      .setSmallIcon(R.drawable.steward_mark)
      .setContentTitle("My projects")
      .setContentText(when (event.kind) {
        "approval_requested", "question_asked" -> "A session needs you"
        "review_ready" -> "A session is ready to review"
        else -> "A run didn’t finish"
      })
      .build()

  /** Every button asks for unlock first: none of them may act from a locked phone. */
  private fun action(label: String, intent: PendingIntent): Notification.Action =
    Notification.Action.Builder(null as Icon?, label, intent)
      .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAuthenticationRequired(true) }
      .build()

  /** Opens the session in its own light window ([StewardSessionActivity]), never the chat host. */
  fun sessionLaunch(context: Context, computerId: String, sessionId: String, openDiff: Boolean): Intent =
    StewardSessionActivity.intent(context, computerId, sessionId, openDiff, fromActivity = false)
      .setData(android.net.Uri.Builder().scheme("taku-session").appendPath(computerId).appendPath(sessionId).appendPath(openDiff.toString()).build())

  private fun sessionIntent(context: Context, event: Event, openDiff: Boolean, code: Int): PendingIntent =
    PendingIntent.getActivity(context, code, sessionLaunch(context, event.computerId, event.sessionId, openDiff),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

  /** The card's Approve once; the island's button reuses the very same PendingIntent. */
  internal fun approvePendingIntent(context: Context, event: Event): PendingIntent = approveIntent(context, event, event.tag().hashCode() + 2)

  private fun approveIntent(context: Context, event: Event, code: Int): PendingIntent {
    val intent = Intent(context, StewardActionReceiver::class.java).setAction(ACTION_APPROVE)
      .putExtra(EXTRA_COMPUTER, event.computerId).putExtra(EXTRA_SESSION, event.sessionId).putExtra(EXTRA_EVENT, event.eventId)
      .setData(android.net.Uri.Builder().scheme("taku-approval").appendPath(event.computerId).appendPath(event.sessionId).appendPath(event.approvalId).build())
      .putExtra(EXTRA_APPROVAL, event.approvalId)
      .putExtra("event", toJson(event).toString())
    return PendingIntent.getBroadcast(context, code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  }

  fun toJson(event: Event): JSONObject = JSONObject()
    .put(EXTRA_APPROVAL, event.approvalId).put("eventId", event.eventId).put("kind", event.kind).put("computerId", event.computerId).put("computerName", event.computerName)
    .put("sessionId", event.sessionId).put("provider", event.provider).put("title", event.title).put("body", event.body)
    .put("sessionTitle", event.sessionTitle)
    .put("primary", JSONObject().put("id", event.primary.id).put("label", event.primary.label))
    .put("secondary", JSONObject().put("id", event.secondary.id).put("label", event.secondary.label))

  private fun ensureChannels(context: Context, manager: NotificationManager) {
    if (manager.getNotificationChannel(CHANNEL_NEEDS_YOU) == null) {
      manager.createNotificationChannel(NotificationChannel(CHANNEL_NEEDS_YOU, "My projects: needs you", NotificationManager.IMPORTANCE_HIGH).apply {
        description = "When Codex or Claude Code asks for an approval or an answer"
        lockscreenVisibility = Notification.VISIBILITY_PRIVATE
      })
    }
    if (manager.getNotificationChannel(CHANNEL_UPDATES) == null) {
      manager.createNotificationChannel(NotificationChannel(CHANNEL_UPDATES, "My projects: updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
        description = "When changes are ready to review or a run didn’t finish"
        lockscreenVisibility = Notification.VISIBILITY_PRIVATE
      })
    }
  }

  /** One line, at most [limit] characters (two lines on the lock-screen card by default). */
  internal fun clamp(text: String, limit: Int = BODY_LIMIT): String {
    val single = text.replace(Regex("\\s+"), " ").trim()
    return if (single.length <= limit) single else single.take(limit - 1).trimEnd() + "…"
  }

  /**
   * The card's single line: the core action without the agent's name (the large icon already
   * shows it) — "Claude Code wants to run npx prisma migrate dev." becomes "Run npx prisma migrate
   * dev" — cut to [SUMMARY_LIMIT] so the command's start always shows.
   */
  internal fun summary(event: Event): String {
    val action = requestLine(event.body.ifBlank { fallbackBody(event) })
      .replaceFirstChar { it.uppercaseChar() }
      .let { if (it.endsWith(".") && !it.endsWith("…") && !it.endsWith("..")) it.dropLast(1) else it }
    return clamp(action, SUMMARY_LIMIT)
  }

  internal fun requestLine(body: String): String {
    val single = body.replace(Regex("\\s+"), " ").trim()
    val lead = AGENT_LEAD.find(single)
    return if (lead != null && lead.range.last + 1 < single.length) single.substring(lead.range.last + 1) else single
  }

  /** Records [eventId] and answers whether it was new; the list is bounded and survives restarts. */
  private fun remember(context: Context, eventId: String): Boolean {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val seen = try { JSONArray(prefs.getString(SEEN, "[]")) } catch (_: Exception) { JSONArray() }
    for (i in 0 until seen.length()) if (seen.optString(i) == eventId) return false
    val next = JSONArray()
    val start = (seen.length() - SEEN_LIMIT + 1).coerceAtLeast(0)
    for (i in start until seen.length()) next.put(seen.optString(i))
    next.put(eventId)
    prefs.edit().putString(SEEN, next.toString()).apply()
    return true
  }

  /** The official mark on a white rounded tile, as the card's 32 dp picture. */
  private fun avatar(context: Context, provider: String): Bitmap {
    val size = 128
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 30f, 30f, fill)
    val mark = context.getDrawable(if (provider == "claude") R.drawable.steward_claude else R.drawable.steward_codex)
    if (mark != null) {
      val inset = if (provider == "claude") 26 else 22
      mark.setBounds(inset, inset, size - inset, size - inset)
      mark.draw(canvas)
    }
    return bitmap
  }
}
