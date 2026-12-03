package org.agentos.agent.home.steward

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject

class StewardActionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != StewardNotifications.ACTION_APPROVE || !canApprove(context)) return
    val computerId = intent.getStringExtra(StewardNotifications.EXTRA_COMPUTER) ?: return
    val sessionId = intent.getStringExtra(StewardNotifications.EXTRA_SESSION) ?: return
    val approvalId = intent.getStringExtra(StewardNotifications.EXTRA_APPROVAL)?.takeIf { it.isNotBlank() } ?: return
    val event = intent.getStringExtra("event")?.let { runCatching { StewardNotifications.Event.parse(JSONObject(it)) }.getOrNull() } ?: return
    val app = context.applicationContext
    val pending = goAsync()
    Thread({
      val failed = try {
        val computer = StewardComputers.find(app, computerId) ?: throw StewardBridge.BridgeException("NOT_PAIRED", "computer is not paired")
        StewardBridge.approveOnce(computer, sessionId, approvalId)
        false
      } catch (e: StewardBridge.BridgeException) {
        Log.w(TAG, "approve once failed: ${e.code}")
        e.code !in setOf("HTTP_409", "NOT_PAIRED")
      } catch (e: Exception) {
        Log.w(TAG, "approve once failed: ${e.javaClass.simpleName}")
        true
      }
      StewardIsland.dispatch {
        try { StewardNotifications.finishApproval(app, event, failed) } finally { pending.finish() }
      }
    }, "steward-approve").start()
  }

  internal companion object {
    fun canApprove(context: Context): Boolean = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
    const val TAG = "TakuSteward"
  }
}
