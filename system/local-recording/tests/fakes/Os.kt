package android.os

interface IBinder
object Binder {
    @JvmField var uid = 2000
    @JvmStatic fun getCallingUid() = uid
    @JvmStatic fun clearCallingIdentity() = 1L
    @JvmStatic fun restoreCallingIdentity(token: Long) {}
}
object Process { @JvmStatic fun myUid() = 10234; @JvmStatic fun myUserHandle() = UserHandle(0); const val SYSTEM_UID = 1000; const val SHELL_UID = 2000 }
class Bundle {
    private val objects = mutableMapOf<String,Any>()
    fun putParcelable(key: String, item: Any) { objects[key] = item }
    fun <T> getParcelable(key: String, type: Class<T>) = type.cast(objects[key])
    fun putBoolean(key: String, item: Boolean) { objects[key] = item }
    fun getBoolean(key: String) = objects[key] == true
    private val entries = mutableMapOf<String, String>()
    fun getCharSequence(key: String, default: String) = entries[key] ?: default
    fun getString(key: String) = entries[key]
    fun putString(key: String, value: String) { entries[key] = value }
    fun keySet() = entries.keys
    fun isEmpty() = entries.isEmpty()
}
object SystemClock {
    @Volatile @JvmField var advance = 0L
    @JvmStatic fun elapsedRealtime() = System.nanoTime() / 1_000_000 + advance
    @JvmStatic fun sleep(ms: Long) = Thread.sleep(ms)
}
object Looper { @JvmStatic fun getMainLooper() = this }
class Message(@JvmField val what: Int) {
    @JvmField var sendingUid = 10234
    companion object { @JvmStatic fun obtain(h: Handler?, what: Int) = Message(what) }
}
class Messenger(private val handler: Handler) {
    companion object { @Volatile @JvmField var lastCode = 0 }
    fun send(message: Message) { lastCode = message.what; handler.callback!!.handle(message) }
}
class Handler @JvmOverloads constructor(looper: Looper, val callback: Callback? = null) {
    fun interface Callback { fun handle(message: Message): Boolean }
    companion object {
        val pending = java.util.concurrent.CopyOnWriteArraySet<Runnable>()
        @JvmStatic fun tick() { pending.toList().forEach { if (pending.remove(it)) it.run() } }
    }
    fun postDelayed(action: Runnable, delay: Long) = pending.add(action)
    fun removeCallbacks(action: Runnable) { pending.remove(action) }
    fun post(action: Runnable): Boolean { action.run(); return true }
}
class PowerManager { var isInteractive = true }
data class UserHandle(val user: Int) {
    companion object { @JvmStatic fun of(id: Int) = UserHandle(id); @JvmStatic fun getUserHandleForUid(uid: Int) = UserHandle(uid / 100000) }
}
object InputConfig {
    const val NOT_VISIBLE = 1
    const val SPY = 2
    const val NOT_TOUCHABLE = 4
    const val NO_INPUT_CHANNEL = 8
    const val SLIPPERY = 16
}
