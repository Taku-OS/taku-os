// SPDX-License-Identifier: Apache-2.0
package android.os
object Process { const val THREAD_PRIORITY_BACKGROUND=10; fun setThreadPriority(value:Int) {}; fun myUid() = 10_290 }
object SystemClock { var now=2000L; fun currentThreadTimeMillis()=now; fun elapsedRealtime()=now }
class Handler(looper: Looper)
class Looper { companion object { fun getMainLooper()=Looper() } }
class PowerManager {
    var currentThermalStatus=0
    var isDeviceIdleMode=false
    var isPowerSaveMode=false
}
