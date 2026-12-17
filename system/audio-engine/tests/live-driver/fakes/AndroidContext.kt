// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package android.content
open class Context {
  fun <T> getSystemService(type: Class<T>): T = type.getDeclaredConstructor().newInstance()
  fun checkSelfPermission(name: String): Int = 0
  /** Receivers registered on this context, so tests can deliver screen-off and unlock broadcasts. */
  val receivers = mutableListOf<Pair<BroadcastReceiver, IntentFilter>>()
  fun registerReceiver(receiver: BroadcastReceiver, filter: IntentFilter, flags: Int): Intent? { receivers.add(receiver to filter); return null }
  fun unregisterReceiver(receiver: BroadcastReceiver) { receivers.removeAll { it.first === receiver } }
  fun broadcast(action: String) { for((receiver, filter) in receivers.toList()) if(action in filter.actions) receiver.onReceive(this, Intent(action)) }
  companion object { const val RECEIVER_NOT_EXPORTED = 4 }
}
abstract class BroadcastReceiver { abstract fun onReceive(context: Context, intent: Intent) }
class Intent(val action: String? = null) {
  companion object {
    const val ACTION_SCREEN_OFF = "android.intent.action.SCREEN_OFF"
    const val ACTION_SCREEN_ON = "android.intent.action.SCREEN_ON"
    const val ACTION_USER_PRESENT = "android.intent.action.USER_PRESENT"
  }
}
class IntentFilter(action: String) { val actions = mutableListOf(action); fun addAction(action: String) { actions.add(action) } }
