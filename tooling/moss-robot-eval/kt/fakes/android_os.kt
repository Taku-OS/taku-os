// SPDX-License-Identifier: Apache-2.0
// Eval-harness fakes: real wall-clock time instead of the host tests' scripted clock.
package android.os
object SystemClock { private val t0 = System.nanoTime(); @JvmStatic fun elapsedRealtime(): Long = 100_000L + (System.nanoTime() - t0) / 1_000_000L }
class PowerManager { val isInteractive = true; val isPowerSaveMode = false }
class ParcelFileDescriptor { fun close() {} }
class BatteryManager { val isCharging = true; fun getIntProperty(id: Int) = 100; companion object { const val BATTERY_PROPERTY_CAPACITY = 4 } }
class Looper { companion object { fun getMainLooper() = Looper() } }
class Handler(looper: Looper) {
  fun post(task: Runnable): Boolean { exec.execute(task); return true }
  fun postDelayed(task: Runnable, delay: Long): Boolean { exec.schedule(task, delay, java.util.concurrent.TimeUnit.MILLISECONDS); return true }
  fun removeCallbacks(task: Runnable) {}
  companion object { val exec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { Thread(it, "fake-main").apply { isDaemon = true } } }
}
class HandlerThread(name: String) { val looper = Looper(); fun start() {}; fun quitSafely() = true }
