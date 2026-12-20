package org.agentos.assistant

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

/** Android delivery and reconciliation for brokers that do not broadcast proposal settlement. */
internal object TaskNotifications {
    const val RECONCILE = "org.agentos.assistant.RECONCILE_TASK_NOTIFICATIONS"
    const val RETRY_ATTEMPT = "taku_notification_retry"
    private const val PROPOSAL = "taku_event_proposal"
    private const val THREAD_ID = "threadId"
    private var alarmAt = 0L

    @JvmStatic
    fun events(context: Context, action: String, input: JSONObject): JSONObject {
        val result = NativeClient.exchange(JSONObject(input.toString()).put("op", "proactiveEvents").put("action", action))
        // Both GUI and open-access use this path. Failure to display must not undo a committed action.
        if (action in setOf("confirm", "decline", "snooze", "delete", "purge")) {
            try {
                reconcile(context, input.optString("taskId").takeIf(TaskDetails::validTaskId))
                if (action == "purge") cancelForThread(context, input.optString("threadId"))
            }
            catch (failure: Exception) { Log.w("AgentOSNotify", "Task notification reconciliation will retry", failure) }
        }
        return result
    }

    /** Shared by the GUI management surface and open-access CLI. */
    @JvmStatic
    fun removals(context: Context, input: JSONObject): JSONObject {
        val result = NativeClient.exchange(JSONObject(input.toString()).put("op", "sessionRemovals"))
        if (input.optString("action") == "submit" && result.optBoolean("accepted")) {
            try { cancelForThread(context, result.getString("threadId")) }
            catch (failure: Exception) { Log.w("AgentOSNotify", "Thread notification cleanup will retry", failure) }
        }
        return result
    }

    @JvmStatic
    fun cancelForThread(context: Context, threadId: String) = synchronized(this) {
        if (!AgentGatewayProtocol.isUuid(threadId)) return@synchronized
        val manager = TaskNotificationReceiver.taskNotifications(context)
        manager.cancel(42) // An upgrade can be followed immediately by a conversation removal.
        for (notice in manager.activeNotifications) {
            val taskId = TaskNotificationPolicy.taskId(notice.tag, notice.id) ?: continue
            // Pre-upgrade notices have no thread extra; resolve the original request on disk.
            val thread = notice.notification.extras.getString(THREAD_ID)
                ?: TaskDetails.notificationThread(context.filesDir, taskId)
            if (TaskNotificationPolicy.matchesThread(notice.tag, notice.id, thread, threadId))
                manager.cancel(notice.tag, notice.id)
        }
        schedule(context, manager)
    }

    fun onAlarm(context: Context, attempt: Int) {
        synchronized(this) { alarmAt = 0L }
        try {
            reconcile(context)
        } catch (failure: Exception) {
            // Channel setup and even the first snapshot may fail before reconcile can schedule.
            // Do not query the failed service again. Carry the retry budget across process death.
            synchronized(this) {
                val next = TaskNotificationPolicy.retryCheck(alarmAt, SystemClock.elapsedRealtime(), attempt)
                if (next != alarmAt) arm(context, next, attempt + 1)
            }
            Log.w("AgentOSNotify", "Task notification check failed at attempt $attempt", failure)
        }
    }

    fun reconcile(context: Context, changedTask: String? = null, refreshBus: Boolean = true) {
        val manager = TaskNotificationReceiver.taskNotifications(context)
        // Never hold the slot lock across an IPC. The broker can be waiting for a task
        // broadcast to finish while it holds the very same event bus we need to query.
        val snapshot = if (!refreshBus) emptyMap() else manager.activeNotifications.mapNotNull { notice ->
            val id = TaskNotificationPolicy.taskId(notice.tag, notice.id) ?: return@mapNotNull null
            if (notice.notification.extras.getBoolean(PROPOSAL)) id to notice.postTime else null
        }.toMap()
        val proposals = if (snapshot.isNotEmpty()) try {
            val rows = NativeClient.exchange(JSONObject().put("op", "proactiveEvents")
                .put("action", "proposals"), 5_000).getJSONArray("proposals")
            (0 until rows.length()).map { rows.getJSONObject(it) }.associateBy { it.getString("taskId") }
        } catch (failure: Exception) {
            Log.w("AgentOSNotify", "Cannot reconcile proposals; retaining notices", failure)
            null
        } else null

        synchronized(this) {
            var posted = false
            try {
                manager.cancel(42) // Migration from the former single untagged slot.
                // Re-read the active slots and task files after the query. A late answer must
                // not resurrect a dismissed notice or retire a newer post for the same task.
                val active = manager.activeNotifications.mapNotNull { notice ->
                    TaskNotificationPolicy.taskId(notice.tag, notice.id)?.let { it to notice }
                }.toMap()
                val tasks = active.keys.toMutableSet()
                if (changedTask != null) tasks.add(changedTask)
                for (id in tasks) {
                    if (!refreshBus && id != changedTask) continue
                    val notice = active[id]
                    if (notice != null && !TaskDetails.taskExists(context.filesDir, id)) {
                        manager.cancel(notice.tag, notice.id)
                        continue
                    }
                    val state = try { TaskDetails.notificationState(context.filesDir, id) }
                    catch (failure: Exception) {
                        Log.w("AgentOSNotify", "Cannot read task $id", failure)
                        continue
                    }
                    val sameProposal = notice != null && snapshot[id] == notice.postTime &&
                        notice.notification.extras.getBoolean(PROPOSAL)
                    val removed = state.optBoolean("threadRemoved")
                    if (id != changedTask && (notice == null ||
                            !TaskNotificationPolicy.needsRefresh(notice.isOngoing, sameProposal, state))) continue
                    val current = if (!removed && sameProposal && state.optBoolean("eventProposal") &&
                            state.optString("state") == "needs_user") {
                        if (proposals == null) continue
                        TaskNotificationPolicy.reconcileProposal(state, proposals[id])
                    } else state
                    val decision = TaskNotificationPolicy.decide(id, current, System.currentTimeMillis())
                    // A periodic check must not repost an unchanged proposal the user may have dismissed.
                    if (id != changedTask && decision is TaskNotificationPolicy.Post &&
                        current.optBoolean("eventProposal") && current.optString("state") == "needs_user") continue
                    apply(context, manager, id, current, decision)
                    if (decision is TaskNotificationPolicy.Post) posted = true
                }
            } finally { schedule(context, manager, posted) }
        }
    }

    /** Called under the slot lock. Unrelated task updates must not postpone the next check. */
    private fun schedule(context: Context, manager: NotificationManager, posted: Boolean = false) {
        // Android may not include a just-enqueued post in activeNotifications until later.
        val visible = posted || manager.activeNotifications.any { TaskNotificationPolicy.taskId(it.tag, it.id) != null }
        val next = TaskNotificationPolicy.nextCheck(alarmAt, SystemClock.elapsedRealtime(), visible)
        if (next != 0L && next == alarmAt) return
        arm(context, next, 0)
    }

    private fun arm(context: Context, next: Long, attempt: Int) {
        val alarm = requireNotNull(context.getSystemService(AlarmManager::class.java))
        val pending = PendingIntent.getBroadcast(context, 0,
            Intent(context, TaskNotificationReceiver::class.java).setAction(RECONCILE)
                .putExtra(RETRY_ATTEMPT, attempt),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if (next == 0L) alarm.cancel(pending)
        else alarm.set(AlarmManager.ELAPSED_REALTIME, next, pending)
        alarmAt = next
    }

    private fun apply(context: Context, manager: NotificationManager, id: String, state: JSONObject,
                      decision: TaskNotificationPolicy.Decision) {
        when (decision) {
            is TaskNotificationPolicy.Cancel -> manager.cancel(decision.tag(), decision.id())
            is TaskNotificationPolicy.Post -> {
                val open = Intent(context, PanelActivity::class.java)
                    .setData(Uri.fromParts("taku-task", id, null))
                    .putExtra(TaskNotificationReceiver.EXTRA_TASK_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val link = PendingIntent.getActivity(context, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val extras = Bundle().apply {
                    putString(TaskNotificationReceiver.EXTRA_TASK_ID, id)
                    putString(THREAD_ID, state.optString("threadId"))
                    putBoolean(PROPOSAL, state.optBoolean("eventProposal") && state.optString("state") == "needs_user")
                }
                manager.notify(decision.tag(), decision.id(), Notification.Builder(context, "codex_tasks")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(decision.title()).setContentText(decision.body())
                    .setStyle(Notification.BigTextStyle().bigText(decision.body()))
                    .setContentIntent(link).setOnlyAlertOnce(true).setGroup(decision.groupKey())
                    .setOngoing(decision.ongoing()).setAutoCancel(decision.autoCancel()).addExtras(extras).build())
            }
        }
    }
}
