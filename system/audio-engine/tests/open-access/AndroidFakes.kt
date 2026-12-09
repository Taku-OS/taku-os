// SPDX-License-Identifier: Apache-2.0
// Minimal host stand-ins for the Android types AudioOpenAccessProvider touches; behaviour is scripted by the test.
package android.os

class Bundle {
    private val strings = HashMap<String, String?>()
    private val values = HashMap<String, Any?>()
    val isEmpty get() = strings.isEmpty() && values.isEmpty()
    /** How often a value was taken out, as unparcelling a real bundle would. */
    var reads = 0
    fun putString(key: String, value: String?) { strings[key] = value }
    fun getString(key: String): String? = strings[key]
    fun putInt(key: String, value: Int) { values[key] = value }
    fun getInt(key: String): Int { reads++; return values[key] as? Int ?: 0 }
    fun putParcelable(key: String, value: Any?) { values[key] = value }
    fun <T> getParcelable(key: String, type: Class<T>): T? { reads++; return values[key]?.takeIf(type::isInstance)?.let(type::cast) }
}
class Binder {
    companion object {
        var caller = 0
        fun getCallingUid() = caller
        fun clearCallingIdentity() = 7L
        fun restoreCallingIdentity(token: Long) { check(token == 7L) }
    }
}
class Process {
    companion object {
        const val SYSTEM_UID = 1000
        const val SHELL_UID = 2000
        fun myUid() = 10_050
    }
}
/** Only named by AudioOpenAccessProvider.openFile (CLI attach), which this test does not exercise. */
class ParcelFileDescriptor
