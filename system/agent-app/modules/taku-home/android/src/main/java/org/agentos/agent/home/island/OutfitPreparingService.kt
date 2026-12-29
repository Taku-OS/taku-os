package org.agentos.agent.home.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.ScreenState
import org.json.JSONObject
import org.taku.cosplay.api.CosplayContract
import org.taku.tryon.contract.OutfitContract

/**
 * Try-On binds from admission to the first decoded frame. Home owns the notification
 * and both PendingIntents. Its only command back to that exact attempt is Stop.
 */
class OutfitPreparingService : Service() {
  private val main = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val manager by lazy { getSystemService(NotificationManager::class.java) }
  private var endpoint: Messenger? = null
  private var current: Wait? = null

  override fun onBind(intent: Intent): IBinder {
    // The signature/knownSigner permission gates binding. Check each message's real UID
    // as well: another platform app, shared UID or forwarded binder must not post an island.
    val tryOnUid = runCatching { packageManager.getPackageUid(CosplayContract.TRYON_PACKAGE, 0) }.getOrNull()
    val inbox = object : Handler(Looper.getMainLooper()) {
      override fun handleMessage(message: Message) {
        if (endpoint?.binder != messenger.binder) return
        val peer = message.replyTo ?: return
        val uid = message.sendingUid
        if (uid != tryOnUid || packageManager.getPackagesForUid(uid)?.singleOrNull() != CosplayContract.TRYON_PACKAGE) return
        when (message.what) {
          OutfitContract.PREPARING_SHOW -> show(peer)
          OutfitContract.PREPARING_HIDE -> current?.takeIf { it.client == peer }?.close()
        }
      }
      val messenger = Messenger(this)
    }
    endpoint = inbox.messenger
    return inbox.messenger.binder
  }

  private fun show(peer: Messenger) {
    if (current?.client == peer) return
    current?.close()
    val wait = Wait(peer)
    current = wait
    runCatching { wait.start() }.onFailure { wait.unavailable() }
  }

  private inner class Wait(val client: Messenger) : IBinder.DeathRecipient, BroadcastReceiver() {
    private val token = "outfit:" + UUID.randomUUID()
    private val stop = "$packageName.outfit.$token.stop"
    private val fold = "$packageName.outfit.$token.fold"
    private val expiry = Runnable { unavailable() }
    private var verification: Job? = null

    fun start() {
      check(ScreenState.usable(this@OutfitPreparingService) && manager.areNotificationsEnabled())
      val channel = IslandPublisherService.CHANNEL
      manager.createNotificationChannel(NotificationChannel(channel, "Taku activities", NotificationManager.IMPORTANCE_LOW))
      check(manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE)
      client.binder.linkToDeath(this, 0)
      ContextCompat.registerReceiver(this@OutfitPreparingService, this, IntentFilter(stop).apply { addAction(fold) },
        ContextCompat.RECEIVER_NOT_EXPORTED)

      val actions = Bundle()
      fun button(id: String, text: String, action: String): Notification.Action {
        val intent = Intent(action).setPackage(packageName)
        val tap = PendingIntent.getBroadcast(this@OutfitPreparingService, ID, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null as Icon?, text, tap).build().also { actions.putParcelable(id, it) }
      }
      val stopButton = button(OutfitPreparingCard.STOP, "Stop try-on", stop)
      button(OutfitPreparingCard.FOLD, "Minimize", fold)
      val notification = Notification.Builder(this@OutfitPreparingService, channel)
        .setSmallIcon(applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info)
        .setContentTitle(OutfitPreparingCard.TITLE).setContentText(OutfitPreparingCard.BODY)
        .setOngoing(true).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
        .setTimeoutAfter(OutfitPreparingCard.TIMEOUT_S * 1000L).addAction(stopButton)
        .addExtras(Bundle().apply {
          putString("taku.island.v2", OutfitPreparingCard.payload(token).toString())
          putBundle("taku.island.actions", actions)
        }).build()
      // The sampled assistant state may still show the brief crop-transfer capsule.
      manager.cancel(OutfitPreparingCard.HANDOFF_TAG, IslandPublisherService.ID)
      manager.notify(TAG, ID, notification)
      // Notification timeout alone would leave an acknowledged client hiding its local controls.
      main.postDelayed(expiry, OutfitPreparingCard.TIMEOUT_S * 1000L)
      verification = scope.launch {
        // Wait for SystemUI's actual acceptance. A notification in the shade alone is insufficient.
        repeat(8) {
          delay(150)
          val accepted = withContext(Dispatchers.IO) { runCatching { acceptedBySystem() }.getOrDefault(false) }
          if (current !== this@Wait) return@launch
          if (accepted) {
            if (!send(OutfitContract.PREPARING_READY)) close()
            return@launch
          }
        }
        unavailable()
      }
    }

    private fun acceptedBySystem(): Boolean {
      val key = manager.activeNotifications.firstOrNull { it.id == ID && it.tag == TAG }?.key ?: return false
      val response = contentResolver.call(SystemIslandBridge.URI, "get", key, null)?.getString("json") ?: return false
      val payload = JSONObject(response).optJSONObject("activity")?.optJSONObject("payload") ?: return false
      return payload.optJSONObject("expanded")?.optJSONObject("assistant")?.optString("token") == token
    }

    override fun onReceive(context: Context, intent: Intent) {
      if (current !== this) return
      when (intent.action) {
        stop -> if (!send(OutfitContract.PREPARING_STOP)) close()
        fold -> SystemIslandBridge.request(context, "collapse", token)
      }
    }

    private fun send(what: Int) = runCatching { client.send(Message.obtain(null, what)) }.isSuccess

    fun unavailable() {
      if (current !== this) return
      send(OutfitContract.PREPARING_UNAVAILABLE)
      close()
    }

    override fun binderDied() { main.post { close() } }

    fun close() {
      if (current !== this) return
      current = null
      main.removeCallbacks(expiry)
      verification?.cancel()
      runCatching { client.binder.unlinkToDeath(this, 0) }
      runCatching { unregisterReceiver(this) }
      runCatching { manager.cancel(TAG, ID) }
    }
  }

  override fun onUnbind(intent: Intent): Boolean {
    endpoint = null
    current?.close()
    return false
  }

  override fun onDestroy() {
    endpoint = null
    current?.close()
    scope.cancel()
    super.onDestroy()
  }

  private companion object {
    const val TAG = "taku-outfit-preparing"
    const val ID = 2802
  }
}
