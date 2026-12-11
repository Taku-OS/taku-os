// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches. Lines are kept so tests can check what is logged.
package android.util
object Log {
  val lines = mutableListOf<String>()
  fun i(tag: String, msg: String): Int { lines.add(msg); return 0 }
  fun w(tag: String, msg: String): Int { lines.add(msg); return 0 }
}
