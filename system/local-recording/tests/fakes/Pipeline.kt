package com.android.systemui.statusbar.notification.collection

import android.service.notification.StatusBarNotification
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener

class NotificationEntry(val sbn: StatusBarNotification)
class NotifPipeline {
    var current: NotificationEntry? = null
    var listener: NotifCollectionListener? = null
    fun getAllNotifs() = listOfNotNull(current)
    fun addCollectionListener(value: NotifCollectionListener) { listener = value }
    fun publish(row: StatusBarNotification) {
        val entry = NotificationEntry(row)
        val update = current != null
        current = entry
        if (update) listener?.onEntryUpdated(entry) else listener?.onEntryAdded(entry)
    }
    fun remove() {
        val removed = current!!
        current = null
        listener?.onEntryRemoved(removed, 0)
    }
}
