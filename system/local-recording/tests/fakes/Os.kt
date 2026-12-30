package android.os

interface IBinder
object Binder {
    @JvmField var uid = 2000
    @JvmStatic fun getCallingUid() = uid
    @JvmStatic fun clearCallingIdentity() = 1L
    @JvmStatic fun restoreCallingIdentity(token: Long) {}
}
object Process { @JvmStatic fun myUserHandle() = UserHandle(0); const val SYSTEM_UID = 1000; const val SHELL_UID = 2000 }
class Bundle {
    private val entries = mutableMapOf<String, String>()
    fun getCharSequence(key: String, default: String) = entries[key] ?: default
    fun getString(key: String) = entries[key]
    fun putString(key: String, value: String) { entries[key] = value }
    fun keySet() = entries.keys
    fun isEmpty() = entries.isEmpty()
}
object SystemClock {
    @JvmStatic fun elapsedRealtime() = System.nanoTime() / 1_000_000
    @JvmStatic fun sleep(ms: Long) = Thread.sleep(ms)
}
object Looper { @JvmStatic fun getMainLooper() = this }
class Handler(looper: Looper) {
    fun post(action: Runnable): Boolean { action.run(); return true }
}
class PowerManager { var isInteractive = true }
data class UserHandle(val user: Int) {
    companion object { @JvmStatic fun getUserHandleForUid(uid: Int) = UserHandle(uid / 100000) }
}
