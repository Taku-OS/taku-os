package org.agentos.live.handoff

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.live.TakuLivePanelActivity

/** Keep only the user-selected LAN session alive when its panel loses focus.
 * Live's media and input approvals are independent. No restart on process death. */
class HandoffConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == DISCONNECT) {
            // Leaving is the switch going off, wherever the user does it.
            HandoffPairing.setContinuity(this, enabled = false, byUser = true)
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(
                    CHANNEL, "Taku Live · " + getString(R.string.live_handoff_handoff), NotificationManager.IMPORTANCE_LOW,
                ))
            }
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            ServiceCompat.startForeground(this, ID, notification(Handoff.state.value), type)
        } catch (_: RuntimeException) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!observing) {
            observing = true
            scope.launch {
                Handoff.state.collectLatest { state ->
                    val idle = !state.connectionOngoing
                    // Permit brief Wi-Fi loss. Do not keep an idle invitation service indefinitely.
                    if (idle && state.enabled && state.error == "disconnected") delay(30_000)
                    if (!state.enabled || idle) {
                        ServiceCompat.stopForeground(this@HandoffConnectionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        runCatching { manager.notify(ID, notification(state)) }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(state: HandoffState): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val panel = PendingIntent.getActivity(this, ID,
            Intent(this, TakuLivePanelActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(TakuLivePanelActivity.EXTRA_DEVICES, !state.showsCard || state.inviting || state.connecting), flags)
        val disconnect = PendingIntent.getService(this, ID,
            Intent(this, HandoffConnectionService::class.java).setAction(DISCONNECT), flags)
        val detail = when {
            state.inviting -> getString(R.string.live_handoff_waiting)
            state.connecting -> getString(R.string.live_handoff_connecting)
            state.showsCard -> state.compactStatus(this)
            state.reconnecting -> getString(R.string.live_handoff_reconnecting)
            else -> getString(R.string.live_handoff_waiting)
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_taku_live)
            .setContentTitle("Taku Live · " + if (state.selfSlot in 0..3) state.device(this, state.selfId)
                else getString(R.string.live_handoff_handoff))
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(panel)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.live_handoff_leave), disconnect)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ID = 0x534B60
        private const val CHANNEL = "taku.live.handoff"
        private const val DISCONNECT = "org.agentos.live.handoff.DISCONNECT"

        internal fun start(app: Context) {
            if (!Handoff.state.value.enabled) return
            // Android can deny a background launch. Existing in-app controls still work.
            runCatching { ContextCompat.startForegroundService(app, Intent(app, HandoffConnectionService::class.java)) }
        }
    }
}
