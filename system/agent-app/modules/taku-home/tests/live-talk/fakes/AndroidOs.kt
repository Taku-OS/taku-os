// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package android.os
object SystemClock { @JvmStatic var now = 100_000L; fun elapsedRealtime(): Long = now }
class PowerManager { val isInteractive = true; val isPowerSaveMode = false }
class Bundle(private val values: Map<String, String>) { fun getString(key: String): String? = values[key] }
class ParcelFileDescriptor { fun close() {} }
class BatteryManager { val isCharging = true; fun getIntProperty(id: Int) = 100; companion object { const val BATTERY_PROPERTY_CAPACITY = 4 } }
