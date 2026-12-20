// SPDX-License-Identifier: Apache-2.0
package android.util
object Log {
    val warnings = mutableListOf<String>()
    fun w(tag: String, message: String) {
        check(tag == "EngineConfig")
        warnings.add(message)
    }
}
