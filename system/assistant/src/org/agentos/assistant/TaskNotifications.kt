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
    private const val PROPOSAL = "taku_event_proposal"
    private const val THREAD_ID = "threadId"
    private const val INTERVAL_MS = 60_000L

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
    @Synchronized
    fun cancelForThread(context: Context, threadId: String) {
        if (!AgentGatewayProtocol.isUuid(threadId)) return
        val manager = TaskNotificationReceiver.taskNotifications(context)
        for (notice in manager.activeNotifications) {
            val taskId = TaskNotificationPolicy.taskId(notice.tag, notice.id) ?: continue
            // Pre-upgrade notices have no thread extra; resolve the original request on disk.
            val thread = notice.notification.extras.getString(THREAD_ID)
                ?: TaskDetails.notificationThread(context.filesDir, taskId)
            if (TaskNotificationPolicy.matchesThread(notice.tag, notice.id, thread, threadId))
                manager.cancel(notice.tag, notice.id)
        }
    }

    @Synchronized
    fun reconcile(context: Context, changedTask: String? = null, refreshBus: Boolean = true) {
        val manager = TaskNotificationReceiver.taskNotifications(context)
        manager.cancel(42) // Migration from the former single untagged slot.
        val active = manager.activeNotifications
        val proposalsToRefresh = active.filter { it.notification.extras.getBoolean(PROPOSAL) }
            .mapNotNull { TaskNotificationPolicy.taskId(it.tag, it.id) }.toSet()
        val tasks = mutableSetOf<String>()
        for (notice in active) {
            val id = TaskNotificationPolicy.taskId(notice.tag, notice.id) ?: continue
            if (TaskNotificationPolicy.missingTask(notice.tag, notice.id, TaskDetails.taskExists(context.filesDir, id))) {
                manager.cancel(notice.tag, notice.id)
            } else tasks.add(id)
        }
        if (changedTask != null) tasks.add(changedTask)
        try {
            // Fetch once for the whole batch, and only if a proposal actually needs the bus record.
            val states = tasks.mapNotNull { id ->
                try { id to TaskDetails.notificationState(context.filesDir, id) }
                catch (failure: Exception) {
                    Log.w("AgentOSNotify", "Cannot read task $id", failure)
                    null
                }
            }.toMap()
            val needsBus = refreshBus && states.values.any { it.optBoolean("eventProposal") && it.optString("state") == "needs_user" }
            val proposals = if (needsBus) try {
                NativeClient.exchange(JSONObject().put("op", "proactiveEvents")
                    .put("action", "proposals"), 5_000).getJSONArray("proposals")
            } catch (failure: Exception) {
                Log.w("AgentOSNotify", "Cannot reconcile proposals; retaining notices", failure)
                null
            } else null
            for ((id, state) in states) {
                // Inspect all slots for cleanup, but do not repost another task's unchanged notice.
                if (id != changedTask && id !in proposalsToRefresh && !state.optBoolean("threadRemoved")) continue
                val proposal = proposals?.let { rows -> (0 until rows.length()).map { rows.getJSONObject(it) }
                    .firstOrNull { it.optString("taskId") == id } }
                if (needsBus && proposals == null && state.optBoolean("eventProposal") && state.optString("state") == "needs_user") continue
                val resolved = if (proposals != null) TaskNotificationPolicy.reconcileProposal(state, proposal) else state
                apply(context, manager, id, resolved)
            }
        } finally {
            // Non-wakeup alarm: also clean orphaned terminal notices and removals made directly
            // through the broker. No task files are rewritten and dismissed notices are not restored.
            val alarm = requireNotNull(context.getSystemService(AlarmManager::class.java))
            val pending = PendingIntent.getBroadcast(context, 0,
                Intent(context, TaskNotificationReceiver::class.java).setAction(RECONCILE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            if (manager.activeNotifications.any { TaskNotificationPolicy.taskId(it.tag, it.id) != null }) {
                alarm.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + INTERVAL_MS, pending)
            } else alarm.cancel(pending)
        }
    }

    private fun apply(context: Context, manager: NotificationManager, id: String, state: JSONObject) {
        when (val decision = TaskNotificationPolicy.decide(id, state, System.currentTimeMillis())) {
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
