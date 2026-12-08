package org.agentos.agent.home.steward

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.agentos.agent.home.R
import org.agentos.agent.home.ScreenState
import org.json.JSONObject

/**
 * My projects on the Activity island (`taku.island.v2`): one ongoing notification while at least
 * one Agent session needs the user, cancelled as soon as no requests remain. Content comes from
 * [StewardIslandPlan]; this object only keeps state and talks to Android.
 *
 * - The JavaScript runtime mirrors the sessions that need attention ([sync]).
 * - An approval or question event ([StewardNotifications.post]) also supplies its request to the
 *   island ([showRequest]), so the island can offer Approve once before the list catches up.
 * - The island notification itself is secret on the lock screen and silent: the lock screen keeps
 *   only the actionable cards (SystemUI's TakuNotificationCardView).
 */
object StewardIsland {
  const val TAG = "steward:island"
  private const val ID = 0x5355
  private const val CHANNEL = "steward-activity"
  private const val PREFS = "taku-steward-island"
  private const val STARTED = "startedAt"
  private const val LOG = "TakuStewardIsland"
  private val AVAILABILITY: Uri = Uri.parse("content://com.android.systemui.island/canShowIsland")

  private val sessions = StewardIslandPlan.Sessions()
  private var synced: Map<String, Long>? = null
  private val pending = LinkedHashMap<String, Pending>()
  private val gate = StewardIslandPlan.AlertGate()
  private var posted: String? = null
  /** The posted activity's `timeoutS`, fixed at its first post: SystemUI counts from there and updates cannot extend it. */
  private var postedTimeoutS: Int? = null
  /** False until this process cancelled once: a previous process may have left the island up. */
  private var cleared = false
  internal val handler by lazy { Handler(HandlerThread("steward-notifications").apply { start() }.looper) }
  private var nextAvailabilityCheck = 0L
  private var canPublish = false

  internal fun dispatch(work: () -> Unit) = handler.post {
    try { work() } catch (error: Exception) { Log.w(LOG, "notification update failed", error) }
  }
  private var holdRender: Runnable? = null

  private class Pending(val detail: StewardIslandPlan.Pending, val event: StewardNotifications.Event)

  /** The JS snapshot (src/steward/island.ts `islandSnapshot`). */
  fun sync(context: Context, json: String, pairedIds: Set<String>) {
    val incoming = StewardIslandPlan.parseSessions(json).filter { it.computerId in pairedIds }
    pending.keys.removeAll(sessions.sync(incoming))
    synced = StewardIslandPlan.parseSynced(json).filterKeys { it in pairedIds }
    render(context.applicationContext)
  }

  /** Retire only the computers that lost their pairing. */
  fun removeComputers(context: Context, computerIds: Set<String>) {
    if (computerIds.isEmpty()) return
    sessions.removeComputers(computerIds)
    pending.values.removeAll { it.detail.session.computerId in computerIds }
    synced = synced?.minus(computerIds)
    render(context.applicationContext)
  }

  /** Add the request behind an approval or question event. */
  fun showRequest(context: Context, event: StewardNotifications.Event, summary: String) {
    val now = System.currentTimeMillis()
    val key = "${event.computerId}/${event.sessionId}"
    val attention = if (event.kind == "question_asked") StewardIslandPlan.Attention.QUESTION else StewardIslandPlan.Attention.APPROVAL
    val session = StewardIslandPlan.Session(event.computerId, event.sessionId, event.sessionTitle, attention, summary, now,
      event.requestId.ifBlank { event.approvalId }, event.approvalId.takeIf { event.canApprove } ?: "",
      StewardIslandPlan.normalizeProvider(event.provider), eventId = event.eventId)
    pending[key] = Pending(StewardIslandPlan.Pending(session), event)
    render(context.applicationContext)
  }

  /** The request was answered (from the card, the island or the session page): forget it. */
  fun resolve(context: Context, computerId: String, sessionId: String, requestId: String = "") {
    val key = "$computerId/$sessionId"
    val current = pending[key]?.detail?.session?.takeIf { it.identifiedRequest.isNotBlank() }
      ?: sessions.waiting.firstOrNull { it.key == key }
    if (requestId.isNotBlank() && current != null && current.identifiedRequest.isNotBlank() &&
      requestId != current.identifiedRequest && requestId != current.approvalId) return
    val removed = pending.remove(key) != null
    if (sessions.resolve(key, requestId) || removed) render(context.applicationContext)
  }

  /** Approve once finished; a failure keeps the request but swaps Approve once for Open session. */
  fun approvalFinished(context: Context, event: StewardNotifications.Event, failed: Boolean) {
    val key = "${event.computerId}/${event.sessionId}"
    val current = pending[key]
    val row = current?.detail?.session ?: sessions.waiting.firstOrNull { it.key == key } ?: return
    if (row.approvalId != event.approvalId) return
    if (!failed) {
      resolve(context, event.computerId, event.sessionId, event.approvalId)
      return
    }
    pending[key] = Pending(StewardIslandPlan.Pending(row, failed = true), event)
    render(context.applicationContext)
  }

  /** Posts, updates or cancels the island. */
  private fun render(context: Context) {
    val now = System.currentTimeMillis()
    val items = StewardIslandPlan.merge(sessions.waiting, synced, pending.mapValues { it.value.detail }, now)
    pending.keys.retainAll(items.filter { it.pending != null }.map { it.key }.toSet())
    gate.update(items.map { it.requestKey }, ScreenState.usable(context), now)
    if (items.isEmpty()) {
      // The 12-hour cap ends with the last request.
      prefs(context).edit().remove(STARTED).apply()
      cancel(context)
      return
    }
    val started = prefs(context).getLong(STARTED, 0L).takeIf { it in 1..now } ?: now.also {
      prefs(context).edit().putLong(STARTED, it).apply()
    }
    val left = StewardIslandPlan.timeoutS(started, now)
    val island = if (left == 0) null else StewardIslandPlan.plan(items, gate.alerting(now), postedTimeoutS ?: left)
    if (island == null) {
      // Past the 12-hour cap: stay off the island until the requests are resolved.
      cancel(context)
      return
    }
    scheduleHoldEnd(context, now)
    val fingerprint = "${island.lead.requestKey}:${island.lead.approvalId}:${island.payload}"
    if (!available(context)) {
      cancel(context)
      return
    }
    if (fingerprint != posted) post(context, island, fingerprint, left)
  }

  /** Re-renders when the `alert` hold ends, so the flag drops to false without another update. */
  private fun scheduleHoldEnd(context: Context, now: Long) {
    holdRender?.let(handler::removeCallbacks)
    val left = gate.holdLeft(now) ?: return
    val app = context.applicationContext
    holdRender = Runnable { holdRender = null; render(app) }.also { handler.postDelayed(it, left + 50) }
  }

  private fun post(context: Context, island: StewardIslandPlan.Island, fingerprint: String, leftS: Int) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    if (!manager.areNotificationsEnabled()) return
    ensureChannel(manager)
    val intents = island.buttons.associate { it.key to intent(context, island.lead, it.target) }
    val actions = Bundle()
    val androidActions = island.buttons.map { button ->
      val target = intents[button.key] ?: return
      action(button.label, target).also { actions.putParcelable(button.key, it) }
    }
    // The plan's tap target is always one of its buttons.
    val tap = intents[island.tap.key] ?: return
    val iconRes = when (island.pic) {
      StewardIslandPlan.PIC_CODEX -> R.drawable.steward_codex
      StewardIslandPlan.PIC_CLAUDE -> R.drawable.steward_claude
      else -> R.drawable.steward_mark
    }
    val icon = Icon.createWithResource(context, iconRes)
    val extras = Bundle().apply {
      putString("taku.island.v2", island.payload.toString())
      putBundle("taku.island.pics", Bundle().apply { putParcelable(island.pic, icon) })
      putBundle("taku.island.actions", actions)
    }
    val builder = Notification.Builder(context, CHANNEL)
      .setSmallIcon(icon)
      .setContentTitle(island.title)
      .setContentText(island.text)
      .setContentIntent(tap)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setShowWhen(false)
      .setLocalOnly(true)
      .setCategory(Notification.CATEGORY_PROGRESS)
      .setVisibility(Notification.VISIBILITY_SECRET)
      // Android's own end for the shade entry; the island's end is the payload's `timeoutS`.
      .setTimeoutAfter(leftS * 1000L)
      .addExtras(extras)
    androidActions.forEach(builder::addAction)
    try {
      manager.notify(TAG, ID, builder.build())
      posted = fingerprint
      postedTimeoutS = island.payload.getInt("timeoutS")
      cleared = true
    } catch (e: RuntimeException) {
      Log.w(LOG, "island notification unavailable", e)
    }
  }

  private fun cancel(context: Context) {
    holdRender?.let(handler::removeCallbacks)
    holdRender = null
    if (posted == null && cleared) return
    posted = null
    postedTimeoutS = null
    cleared = true
    runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(TAG, ID) }
  }

  private fun intent(context: Context, lead: StewardIslandPlan.Item, target: StewardIslandPlan.Target): PendingIntent? {
    val code = "$TAG:${lead.key}".hashCode()
    return when (target) {
      StewardIslandPlan.Target.OPEN_SESSION -> PendingIntent.getActivity(context, code,
        StewardNotifications.sessionLaunch(context, lead.session.computerId, lead.session.sessionId, openDiff = false),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
      // Both surfaces submit the same request ID through the existing receiver.
      StewardIslandPlan.Target.APPROVE_ONCE -> StewardNotifications.approvePendingIntent(context,
        lead.pending?.let { pending[lead.key]?.event } ?: snapshotApproval(lead.session))
    }
  }

  private fun snapshotApproval(session: StewardIslandPlan.Session) = StewardNotifications.Event(
    eventId = "$TAG:${session.key}:${session.approvalId}", kind = "approval_requested",
    computerId = session.computerId, computerName = "", sessionId = session.sessionId, provider = session.provider,
    title = session.title, body = session.summary, primary = StewardNotifications.Event.defaultPrimary("approval_requested"),
    secondary = StewardNotifications.Action("open_session", "Open session"), approvalId = session.approvalId,
    sessionTitle = session.title, pairingVersion = session.pairingVersion,
  )

  /** Every button asks for unlock first, as on the lock-screen card. */
  private fun action(label: String, intent: PendingIntent): Notification.Action =
    Notification.Action.Builder(null as Icon?, label, intent)
      .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAuthenticationRequired(true) }
      .build()

  /** Platform-signed Taku Agent is always allowed; pass package explicitly because trusted callers bypass UID lookup. */
  private fun available(context: Context): Boolean {
    val now = SystemClock.elapsedRealtime()
    if (now >= nextAvailabilityCheck) {
      canPublish = queryAvailability(context)
      nextAvailabilityCheck = now + 5000
    }
    return canPublish
  }

  private fun queryAvailability(context: Context): Boolean = try {
    val uri = AVAILABILITY.buildUpon().appendQueryParameter("package", context.packageName).build()
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
      if (!cursor.moveToFirst()) return@use false
      val result = JSONObject(cursor.getString(0))
      result.optBoolean("enabled") && result.optBoolean("customAllowed")
    } ?: false
  } catch (e: Exception) {
    false
  }

  private fun ensureChannel(manager: NotificationManager) {
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "My projects: Needs you", NotificationManager.IMPORTANCE_LOW).apply {
      description = "While Codex or Claude Code needs your approval or reply"
      lockscreenVisibility = Notification.VISIBILITY_SECRET
      setShowBadge(false)
    })
  }

  private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
