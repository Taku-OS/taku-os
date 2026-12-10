// SPDX-License-Identifier: Apache-2.0
// Host-test fake: the members RobotFastPath touches. Called from many threads, so nothing is kept.
package android.util
object Log {
  fun i(tag: String, msg: String): Int = 0
  fun w(tag: String, msg: String): Int = 0
}
