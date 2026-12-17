// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package android.app
class KeyguardManager {
  val isKeyguardLocked get() = locked
  fun interface KeyguardLockedStateListener { fun onKeyguardLockedStateChanged(locked: Boolean) }
  fun addKeyguardLockedStateListener(executor: java.util.concurrent.Executor, listener: KeyguardLockedStateListener) { listeners.add(listener) }
  fun removeKeyguardLockedStateListener(listener: KeyguardLockedStateListener) { listeners.remove(listener) }
  companion object {
    var locked = false
    /** Every listener a driver registered; [lock] notifies them as the platform does. */
    val listeners = mutableListOf<KeyguardLockedStateListener>()
    fun lock(value: Boolean) { locked = value; listeners.toList().forEach { it.onKeyguardLockedStateChanged(value) } }
  }
}
class NotificationManager { val currentInterruptionFilter = 1; companion object { const val INTERRUPTION_FILTER_ALL = 1 } }
