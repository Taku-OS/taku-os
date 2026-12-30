package android.service.notification
import android.app.Notification

class StatusBarNotification(val notification: Notification) {
    var packageName = "org.agentos.recording"
    var opPkg = packageName
    var userId = 0
    var uid = 12345
    var id = 1
    var tag: String? = null
}
