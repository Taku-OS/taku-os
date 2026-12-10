// SPDX-License-Identifier: Apache-2.0
// Engine log lines go to the harness event log (the engine never logs the provider key).
package android.util
object Log {
  @Volatile var sink: (String, String, String) -> Unit = { _, _, _ -> }
  fun i(tag: String, msg: String): Int { sink("I", tag, msg); return 0 }
  fun w(tag: String, msg: String): Int { sink("W", tag, msg); return 0 }
  fun w(tag: String, msg: String, t: Throwable?): Int { sink("W", tag, "$msg ${t?.javaClass?.simpleName}"); return 0 }
  fun e(tag: String, msg: String): Int { sink("E", tag, msg); return 0 }
  fun e(tag: String, msg: String, t: Throwable?): Int { sink("E", tag, "$msg ${t?.javaClass?.simpleName}"); return 0 }
  fun d(tag: String, msg: String): Int { sink("D", tag, msg); return 0 }
}
