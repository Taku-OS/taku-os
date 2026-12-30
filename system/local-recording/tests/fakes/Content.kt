package android.content

import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import java.io.File
import java.util.concurrent.Executor
import org.json.JSONObject
import org.agentos.audio.WakeConditions
import org.agentos.audio.WakePolicy
import org.agentos.audio.WakeYield

open class Context {
    companion object { const val RECEIVER_NOT_EXPORTED = 4 }
    val services = mutableMapOf<Class<*>, Any>()
    fun <T: Any> getSystemService(type: Class<T>): T = type.cast(services.getOrPut(type) { type.getConstructor().newInstance() })
    val display get() = getSystemService(android.hardware.display.DisplayManager::class.java).panel
    fun createWindowContext(d: Any, type: Int, options: Any?) = this
    fun createContextAsUser(user: android.os.UserHandle, flags: Int) = this
    val contentResolver = ContentResolver()
    val packageManager = android.content.pm.PackageManager()
    val packageName = "org.agentos.recording"
    val noBackupFilesDir = File(System.getProperty("java.io.tmpdir"))
    val mainExecutor = Executor { it.run() }
    val resources = Resources()
    class Resources { val displayMetrics = Metrics() }
    class Metrics { @JvmField val density = 1f }
    var receiver: BroadcastReceiver? = null
    var filter: IntentFilter? = null
    var request: Intent? = null
    var permission = 0
    var concurrent = true
    fun checkSelfPermission(p: String) = if (!concurrent && p.endsWith("BYPASS_CONCURRENT_RECORD_AUDIO_RESTRICTION")) -1 else permission
    fun startForegroundService(intent: Intent) { request = intent }
    fun registerReceiver(r: BroadcastReceiver, f: IntentFilter, flags: Int) { receiver = r; filter = f }
    fun unregisterReceiver(r: BroadcastReceiver) { receiver = null }
    fun emit(action: String) { if (filter!!.actions.contains(action)) receiver!!.onReceive(this, Intent().setAction(action)) }
    fun getString(id: Int, vararg args: Any) = id.toString()
}
class Intent @JvmOverloads constructor(c: Context? = null, val target: Class<*>? = null) {
    companion object { const val ACTION_SCREEN_OFF = "screen"; const val ACTION_USER_BACKGROUND = "background" }
    private var action: String? = null
    private var identifier: String? = null
    fun setAction(name: String): Intent { action = name; return this }
    fun getAction() = action
    fun setIdentifier(id: String): Intent { identifier = id; return this }
    fun getIdentifier() = identifier
}
class IntentFilter(first: String) {
    val actions = mutableSetOf(first)
    fun addAction(name: String) { actions.add(name) }
}
abstract class BroadcastReceiver { abstract fun onReceive(context: Context, intent: Intent) }
class ContentResolver {
    val observers = mutableMapOf<String,ContentObserver>()
    fun registerContentObserver(uri: Uri, nested: Boolean, observer: ContentObserver) { observers[uri.authority] = observer }
    fun unregisterContentObserver(observer: ContentObserver) { observers.clear() }
    @Volatile var fail = false
    @Volatile var enabled = true
    var onPause = Runnable {}
    @Volatile var readsAfterFailure = -1
    var yield = true
    @Volatile var wake = "off"
    // Compile the actual keyword policy. The fake supplies only the platform events.
    private fun status(): org.agentos.audio.WakeStatus {
        val clients = if (android.media.AudioRecord.started) listOf(WakeYield.Recording(42, false)) else emptyList()
        return WakePolicy.status(WakeConditions(enabled = wake != "off", armed = true, setupReady = true,
            stopped = wake == "stopped", paused = wake == "paused", recording = WakeYield.recording(clients, 0)))
    }
    fun wakeState() = status().state
    val modes = java.util.concurrent.CopyOnWriteArrayList<String>()
    fun call(uri: Uri, method: String, arg: String, extras: Bundle?): Bundle {
        if (fail) { readsAfterFailure = 0; fail = false; throw IllegalStateException() }
        if (readsAfterFailure >= 0) readsAfterFailure++
        val cmd = JSONObject(arg)
        if (cmd.optString("action") == "wakeControl") {
            val mode = cmd.getString("mode")
            if (mode == "pause") onPause.run()
            modes.add(mode)
            if (yield) {
                wake = if (mode == "pause") "paused" else "listening"
                android.media.AudioRecord.wake = mode != "pause" && !android.media.AudioRecord.started
            }
        }
        val info = JSONObject().put("state", wakeState()).put("enabled", wake != "off")
            .put("blockedReason", status().blockedReason)
        val result = JSONObject().put("enabled", enabled).put("audioEnabled", enabled).put("wake", info)
        return Bundle().apply { putString("result", JSONObject().put("ok", true).put("result", result).toString()) }
    }
}
class ContentValues
abstract class ContentProvider {
    val context = Context()
    abstract fun onCreate(): Boolean
    abstract fun call(method: String, arg: String?, extras: Bundle?): Bundle
    abstract fun getType(uri: Uri): String?
    abstract fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, sort: String?): android.database.Cursor?
    abstract fun insert(uri: Uri, v: ContentValues?): Uri?
    abstract fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int
    abstract fun delete(uri: Uri, s: String?, a: Array<String>?): Int
}
