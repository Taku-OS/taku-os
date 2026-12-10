// SPDX-License-Identifier: Apache-2.0
// Host-test fake: the one member RobotFastPath touches, on the real clock.
package android.os
object SystemClock { @JvmStatic fun elapsedRealtime(): Long = System.nanoTime() / 1_000_000 }
