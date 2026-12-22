package org.agentos.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import java.util.concurrent.Executors
import org.json.JSONObject

class TaskNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (DiningPollIsland.receive(this, context, intent)) return
        if (DiningBookingCalendarIsland.receive(this, context, intent)) return
        if (DiningBookingRideIsland.receive(this, context, intent)) return
        try {
            if (FigurineAppHost.receive(context, intent)) return
            if (intent.action == "org.agentos.assistant.WORKSPACE_REVOKED") {
                showRevocation(context, JSONObject(intent.getStringExtra("revocation")))
                return
            }
            if (intent.action == "org.agentos.assistant.SHORTCUT_NOTIFY") {
                showShortcutNotice(
                    context = context,
                    title = intent.getStringExtra("title").orEmpty().ifBlank { "Taku Shortcut" },
                    body = intent.getStringExtra("body").orEmpty(),
                    channel = intent.getStringExtra("channel").orEmpty().ifBlank { "island" },
                )
                return
            }
            if (intent.action == TaskNotifications.SNOOZE_PROPOSAL) {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID)?.takeIf(TaskDetails::validTaskId) ?: return
                val pending = goAsync()
                PANEL_COMPLETIONS.execute {
                    try {
                        TaskNotifications.events(
                            context,
                            "snooze",
                            JSONObject()
                                .put("taskId", taskId)
                                .put("delayMinutes", TaskNotifications.DEFAULT_SNOOZE_MINUTES),
                        )
                    } catch (failure: Exception) {
                        Log.w("AgentOSNotify", "Cannot snooze proposal $taskId", failure)
                    } finally {
                        pending.finish()
                    }
                }
                return
            }
            val id = if (intent.action == TaskNotifications.RECONCILE) null
                else intent.getStringExtra(EXTRA_TASK_ID)?.takeIf(TaskDetails::validTaskId) ?: return
            // The surface owner and SurfaceClient.connect() must stay on the receiver's main thread.
            val screenOwned = id != null && BackgroundScreenTasks.ownsTask(context, id)
            if (screenOwned) {
                try { BackgroundScreenTasks.restore(context) }
                catch (failure: Exception) { Log.e("AgentOSNotify", "Cannot restore task surface", failure) }
            }
            val pending = goAsync()
            // A bus query must never queue ahead of the broadcast that releases the bus lock.
            val worker = if (id == null) NOTICE_CHECKS else PANEL_COMPLETIONS
            worker.execute {
                try {
                    if (!screenOwned) {
                        // Older brokers may wait for this broadcast while holding the bus lock.
                        // Never call back into that bus during a task-update broadcast.
                        try {
                            if (id == null) TaskNotifications.onAlarm(context,
                                intent.getIntExtra(TaskNotifications.RETRY_ATTEMPT, 0))
                            else TaskNotifications.reconcile(context, id, refreshBus = false)
                        }
                        catch (failure: Exception) { Log.e("AgentOSNotify", "Cannot update task notification", failure) }
                    }
                    if (id != null) {
                        try { MatterRuntime.get(context).taskChanged(id) }
                        catch (failure: Exception) {
                            Log.w("PanelCompletion", "Durable completion will retry during recovery", failure)
                        }
                    }
                } finally { pending.finish() }
            }
        } catch (failure: Exception) {
            Log.e("AgentOSNotify", "Cannot update task notification", failure)
        }
    }

    companion object {
        const val EXTRA_TASK_ID = "task_id"
        private val NOTICE_CHECKS = Executors.newSingleThreadExecutor()
        private val PANEL_COMPLETIONS = Executors.newSingleThreadExecutor()

        @JvmStatic
        fun showMediaCompletion(context: Context, uri: Uri, galleryPath: String): Boolean {
            val manager = taskNotifications(context)
            if (!manager.areNotificationsEnabled() || manager.getNotificationChannel("codex_tasks")?.importance == NotificationManager.IMPORTANCE_NONE) return false
            val open = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val link = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE)
            manager.notify("media-delivery-${uri.lastPathSegment}", 1, Notification.Builder(context, "codex_tasks")
                .setSmallIcon(R.drawable.ic_stat_taku)
                .setColor(context.getColor(R.color.taku_brand))
                .setContentTitle("Video saved to gallery")
                .setContentText(galleryPath)
                .setContentIntent(link).setOnlyAlertOnce(true).setAutoCancel(true).build())
            return true
        }

        internal fun taskNotifications(context: Context): NotificationManager {
            val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
            manager.createNotificationChannel(NotificationChannel(
                "codex_tasks", "Taku phone task", NotificationManager.IMPORTANCE_DEFAULT))
            manager.createNotificationChannel(NotificationChannel(
                "shortcut_results", "Taku Shortcuts", NotificationManager.IMPORTANCE_HIGH))
            return manager
        }

        private fun showShortcutNotice(context: Context, title: String, body: String, channel: String) {
            val manager = taskNotifications(context)
            val open = context.packageManager.getLaunchIntentForPackage("org.taku.actionrecorder")
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val link = if (open != null) {
                PendingIntent.getActivity(context, 44, open, PendingIntent.FLAG_IMMUTABLE)
            } else null
            val builder = Notification.Builder(context, "shortcut_results")
                .setSmallIcon(R.drawable.ic_stat_taku)
                .setColor(context.getColor(R.color.taku_brand))
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
            if (link != null) builder.setContentIntent(link)
            val notifId = 4400 + ((title.hashCode() and 0xFF))
            manager.notify(notifId, builder.build())
        }

        private fun showRevocation(context: Context, receipt: JSONObject) {
            val copy = when (receipt.getString("status")) {
                "released" -> R.string.workspace_revocation_released
                "retained" -> R.string.workspace_revocation_retained
                "failed" -> R.string.workspace_revocation_failed
                else -> throw IllegalArgumentException("Unexpected workspace revocation status")
            }
            val labels = ArrayList<String>()
            val packages = if (receipt.getString("status") == "released" && receipt.has("released")) {
                receipt.getJSONArray("released")
            } else {
                receipt.getJSONArray("packageNames")
            }
            val manager = context.packageManager
            for (i in 0 until packages.length()) {
                val pkg = packages.getString(i)
                try {
                    labels.add(manager.getApplicationLabel(manager.getApplicationInfo(pkg, 0)).toString())
                } catch (_: PackageManager.NameNotFoundException) {
                    labels.add(pkg)
                }
            }
            val task = receipt.optString("taskTitle").ifBlank { context.getString(R.string.workspace_task_fallback) }
            val message = context.getString(copy, labels.joinToString(", "), task) + " " +
                context.getString(if (receipt.optBoolean("screenRetained")) {
                    R.string.workspace_revocation_screen_retained
                } else {
                    R.string.workspace_revocation_screen_released
                })
            val open = Intent(context, BackgroundWorkspacesActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val link = PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_IMMUTABLE)
            val notice = Notification.Builder(context, "codex_tasks")
                .setSmallIcon(R.drawable.ic_stat_taku)
                .setColor(context.getColor(R.color.taku_brand))
                .setContentTitle(context.getString(R.string.workspace_revocation_title))
                .setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setContentIntent(link)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build()
            val tag = "workspace-revocation-${receipt.getString("screenKey")}-${receipt.getString("threadId")}"
            taskNotifications(context).notify(tag, 1, notice)
        }
    }
}
