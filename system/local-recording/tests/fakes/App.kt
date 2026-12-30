package android.app

import android.content.*
import android.os.Bundle
import android.view.Window
import android.widget.Button

open class Activity : Context() {
    val window = Window()
    var intent = Intent()
    protected open fun onNewIntent(intent: Intent) {}
    protected open fun onCreate(saved: Bundle?) {}
    protected open fun onResume() {}
    protected open fun onPause() {}
    protected open fun onDestroy() {}
    fun runOnUiThread(r: Runnable) = r.run()
    fun setContentView(v: Any) {}
    fun requestPermissions(p: Array<String>, code: Int) {}
}
class AlertDialog {
    companion object { const val BUTTON_POSITIVE = 1; @JvmField var current: AlertDialog? = null }
    val window = Window()
    val yes = Button(Context())
    fun show() { current = this }
    fun dismiss() { current = null }
    fun getButton(id: Int) = yes
    class Builder(c: Context) {
        fun setMessage(s: String) = this
        fun setPositiveButton(id: Int, listener: Any?) = this
        fun setNegativeButton(id: Int, listener: Any?) = this
        fun create() = AlertDialog()
    }
}
open class Service : Context() {
    companion object { const val START_STICKY = 1; const val START_NOT_STICKY = 2; const val STOP_FOREGROUND_REMOVE = 1 }
    open fun onBind(i: Intent?): android.os.IBinder? = null
    open fun onStartCommand(i: Intent?, flags: Int, id: Int) = START_STICKY
    protected open fun onDestroy() {}
    @Volatile var promoted = false
    fun startForeground(id: Int, n: Notification, flags: Int) {
        promoted = true
        getSystemService(NotificationManager::class.java).notify(id, n)
    }
    fun stopForeground(flags: Int) {}
    @JvmOverloads fun stopSelf(id: Int = 0) {}
}
class KeyguardManager { var isKeyguardLocked = false; var isDeviceLocked = false }
class PendingIntent(val intent: Intent) {
    companion object {
        const val FLAG_IMMUTABLE = 1
        @JvmStatic fun getActivity(c: Context, id: Int, i: Intent, flags: Int) = PendingIntent(i)
        @JvmStatic fun getBroadcast(c: Context, id: Int, i: Intent, flags: Int) = PendingIntent(i)
    }
}
class Notification {
    var flags = FLAG_FOREGROUND_SERVICE
    var channelId = "local_mic"
    var visibility = VISIBILITY_PUBLIC
    companion object {
        const val FLAG_FOREGROUND_SERVICE = 64
        const val VISIBILITY_PUBLIC = 1
        const val FOREGROUND_SERVICE_IMMEDIATE = 1
        const val EXTRA_TITLE = "title"
    }
    @JvmField val extras = Bundle()
    val buttons = mutableListOf<PendingIntent>()
    var delete: PendingIntent? = null
    class Action {
        class Builder(icon: Any?, title: String, val intent: PendingIntent) { fun build() = intent }
    }
    class Builder(c: Context, channel: String) {
        private val item = Notification()
        fun setSmallIcon(id: Int) = this
        fun setContentTitle(s: String) = apply { item.extras.putString(EXTRA_TITLE, s) }
        fun setVisibility(flag: Int) = this
        fun setOngoing(flag: Boolean) = this
        fun setOnlyAlertOnce(flag: Boolean) = this
        fun setForegroundServiceBehavior(flag: Int) = this
        fun setContentIntent(p: PendingIntent) = this
        fun setDeleteIntent(p: PendingIntent) = apply { item.delete = p }
        fun addAction(p: PendingIntent) = apply { item.buttons.add(p) }
        fun setAutoCancel(flag: Boolean) = this
        fun setTimeoutAfter(ms: Long) = this
        fun build() = item
    }
}
class NotificationChannel(id: String, label: String, val importance: Int) { fun setSound(sound: Any?, attrs: Any?) {} }
class NotificationManager {
    companion object { const val IMPORTANCE_LOW = 2 }
    class Row(val id: Int, val notification: Notification)
    lateinit var channel: NotificationChannel
    @Volatile var hidden = false
    val posted = java.util.concurrent.ConcurrentHashMap<Int,Notification>()
    fun createNotificationChannel(c: NotificationChannel) { channel = c }
    fun areNotificationsEnabled() = true
    fun getNotificationChannel(name: String) = channel
    fun getActiveNotifications() = if (hidden) emptyList() else posted.map { Row(it.key, it.value) }
    fun cancel(id: Int) { posted.remove(id) }
    var observer: java.util.function.Consumer<Notification>? = null
    fun notify(id: Int, n: Notification) {
        posted[id] = n
        if (id == 1) observer?.accept(n)
    }
}
