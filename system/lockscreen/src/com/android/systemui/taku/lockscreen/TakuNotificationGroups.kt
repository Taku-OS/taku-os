package com.android.systemui.taku.lockscreen

import org.json.JSONArray
import org.json.JSONObject

/**
 * The lock screen's notifications grouped by app, the iPhone way. One rule set, used by the cards
 * ([TakuNotificationListView]) and by `cmd statusbar lockscreen notifications`:
 *
 * - every notification of one app (package and user) is one group, newest first;
 * - a group holds at most [MAX_PER_GROUP] notifications: when a new one arrives in a full group, its
 *   oldest leaves the group (it stays in the shade and in the app; only the lock screen drops it);
 * - groups are ordered by their newest notification;
 * - collapsed, a group shows [STACK_VISIBLE] notifications as a stack (the newest in front, the next
 *   ones peeking below it), the topmost group [TOP_STACK_VISIBLE]; the rest are counted as `+N`.
 *   Opening or dismissing the front one brings the next one forward.
 */
data class TakuNotificationGroup(
    /** Stable across updates: package and user. */
    val key: String,
    val packageName: String,
    val appLabel: CharSequence,
    /** Newest first, at most [TakuNotificationGroups.MAX_PER_GROUP]. */
    val cards: List<TakuNotificationCard>,
    /** How many show in the collapsed stack; the rest are `+N`. */
    val stackVisible: Int,
) {
    val count: Int get() = cards.size
    val hidden: Int get() = (count - stackVisible).coerceAtLeast(0)
}

object TakuNotificationGroups {
    const val MAX_PER_GROUP = 10
    const val STACK_VISIBLE = 3
    const val TOP_STACK_VISIBLE = 5

    /** [cards] are newest first, as [TakuLockscreenNotifications.cards] gives them. */
    fun group(cards: List<TakuNotificationCard>): List<TakuNotificationGroup> {
        val byApp = LinkedHashMap<String, MutableList<TakuNotificationCard>>()
        cards.forEach { card ->
            val list = byApp.getOrPut(keyOf(card)) { ArrayList() }
            if (list.size < MAX_PER_GROUP) list += card
        }
        return byApp.entries.mapIndexed { index, (key, members) ->
            val limit = if (index == 0) TOP_STACK_VISIBLE else STACK_VISIBLE
            TakuNotificationGroup(key, members[0].packageName, members[0].appLabel, members,
                stackVisible = minOf(members.size, limit))
        }
    }

    fun keyOf(card: TakuNotificationCard): String = "${card.packageName}|${card.sbn.user}"

    /** For `cmd statusbar lockscreen notifications` → `groups`; [expanded] holds the open groups' keys. */
    fun json(groups: List<TakuNotificationGroup>, expanded: Set<String>): JSONArray = JSONArray().apply {
        groups.forEach { group ->
            put(JSONObject()
                .put("key", group.key)
                .put("package", group.packageName)
                .put("app", group.appLabel.toString())
                .put("count", group.count)
                .put("stackVisible", group.stackVisible)
                .put("hidden", group.hidden)
                .put("expanded", group.key in expanded)
                .put("keys", JSONArray().apply { group.cards.forEach { put(it.key) } }))
        }
    }
}
