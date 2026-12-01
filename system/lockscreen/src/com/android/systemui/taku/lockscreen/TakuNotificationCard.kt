package com.android.systemui.taku.lockscreen

import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Bundle
import android.widget.RemoteViews
import android.os.Parcelable
import android.service.notification.StatusBarNotification
import com.android.systemui.statusbar.notification.collection.BundleEntry
import com.android.systemui.statusbar.notification.collection.GroupEntry
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import com.android.systemui.statusbar.notification.collection.PipelineEntry

/**
 * One notification action as a card button. Reply (RemoteInput) and contextual actions are not shown,
 * except a reply the app marked as an AI action ([agent] with result "reply"): its RemoteInput
 * receives the draft the user sends.
 */
data class TakuCardAction(val index: Int, val title: CharSequence, val agent: TakuAgentAction? = null)

/**
 * An AI action the app defined on one of its notification buttons (docs/notification-agent-actions.md):
 * the app's preset [prompt], optional [data], and what happens to the agent's answer ([result]). Taku
 * shows the button under its exact title; nothing about it is decided by Taku.
 */
data class TakuAgentAction(val prompt: String, val data: String?, val result: String) {
    companion object {
        const val EXTRA_PROMPT = "org.agentos.taku.AGENT_PROMPT"
        const val EXTRA_DATA = "org.agentos.taku.AGENT_DATA"
        const val EXTRA_RESULT = "org.agentos.taku.AGENT_RESULT"
        const val RESULT_REPLY = "reply"
        const val RESULT_SHOW = "show"
        const val RESULT_TASK = "task"
        const val MAX_PROMPT = 4000
        const val MAX_DATA = 16000

        /** The action's AI extras, or null when it has none or they are out of bounds. */
        fun from(action: Notification.Action): TakuAgentAction? {
            val extras = action.extras ?: return null
            val prompt = extras.getCharSequence(EXTRA_PROMPT)?.toString()?.trim()
            if (prompt.isNullOrEmpty() || prompt.length > MAX_PROMPT) return null
            val data = extras.getCharSequence(EXTRA_DATA)?.toString()
            if (data != null && data.length > MAX_DATA) return null
            val result = extras.getString(EXTRA_RESULT) ?: RESULT_SHOW
            if (result !in setOf(RESULT_REPLY, RESULT_SHOW, RESULT_TASK)) return null
            // A reply needs somewhere to send it: the action's own free-form RemoteInput.
            if (result == RESULT_REPLY && action.remoteInputs.orEmpty().none { it.allowFreeFormInput }) return null
            return TakuAgentAction(prompt, data, result)
        }
    }
}

/**
 * What the app's notification shows only when expanded, from Android's expandable-notification API:
 * the template it applied with `setStyle` (big text, big picture, inbox lines, a conversation, media,
 * a call, progress) or its own expanded layout (`setCustomBigContentView`, also with
 * `DecoratedCustomViewStyle`). The app decides all of it; Taku only draws it in the card.
 */
class TakuCardDetails(
    /** "bigText", "bigPicture", "inbox", "messaging", "media", "call", "progress", "custom" or "actions". */
    val style: String,
    val bigTitle: CharSequence? = null,
    val bigText: CharSequence? = null,
    val summary: CharSequence? = null,
    val picture: Icon? = null,
    val pictureDescription: CharSequence? = null,
    val lines: List<CharSequence> = emptyList(),
    val messages: List<TakuCardMessage> = emptyList(),
    /** max, current; max 0 with [indeterminate] for an indeterminate bar. */
    val progressMax: Int = 0,
    val progress: Int = 0,
    val indeterminate: Boolean = false,
    /** The app's own expanded layout. */
    val custom: RemoteViews? = null,
)

class TakuCardMessage(val sender: CharSequence?, val text: CharSequence?)

/**
 * What one lock-screen card shows for one real notification (Figma 979:574). The content comes from
 * the notification itself; nothing is invented. [sbn] identifies the posted revision, so a card is
 * rebound only when the app posts an update or its sensitivity changes.
 */
class TakuNotificationCard(
    val key: String,
    val sbn: StatusBarNotification,
    val packageName: String,
    val appLabel: CharSequence,
    val appIcon: Drawable?,
    /** Large icon or the latest message's sender picture; null falls back to [appIcon]. */
    val image: Icon?,
    val title: CharSequence,
    val text: CharSequence?,
    /** Conversation or channel name ("#Product"), or the notification's sub text. */
    val context: CharSequence?,
    val whenMillis: Long,
    val showWhen: Boolean,
    val conversation: Boolean,
    val actions: List<TakuCardAction>,
    val sensitive: Boolean,
    val dismissable: Boolean,
    val clickable: Boolean,
    /** The expanded form the app defined, or null. */
    val details: TakuCardDetails? = null,
) {
    /**
     * Every card shows compact; a long press expands it only when the app gave the notification an
     * expanded form (an expandable template, its own expanded layout, or buttons, which Android also
     * shows only expanded). This is the platform's own rule (`Notification.Builder`: no style, no
     * custom expanded view and no actions means no expanded view), so long text alone does not expand.
     * A sensitive card shows the public version and never expands.
     */
    val expandable: Boolean get() = !sensitive && (details != null || actions.isNotEmpty())

    fun sameContent(other: TakuNotificationCard): Boolean =
        other.sbn === sbn && other.sensitive == sensitive && other.dismissable == dismissable

    companion object {
        /** Top-level pipeline entries as one flat list: groups and bundles contribute their children. */
        fun flatten(entries: List<PipelineEntry>): List<NotificationEntry> {
            val out = ArrayList<NotificationEntry>()
            fun add(entry: PipelineEntry) {
                when (entry) {
                    is NotificationEntry -> out += entry
                    is GroupEntry -> {
                        val children = entry.children
                        if (children.isEmpty()) entry.summary?.let { out += it } else out += children
                    }
                    is BundleEntry -> entry.children.forEach(::add)
                    else -> {}
                }
            }
            entries.forEach(::add)
            return out
        }

        fun from(context: Context, entry: NotificationEntry, sensitive: Boolean, apps: AppInfoCache): TakuNotificationCard {
            val sbn = entry.sbn
            // A sensitive notification shows its public version when the app provides one, else only the app.
            val notification = if (sensitive) sbn.notification.publicVersion else sbn.notification
            val app = apps.get(context, sbn)
            val extras = notification?.extras ?: Bundle.EMPTY
            val messaging = extras.getString(Notification.EXTRA_TEMPLATE) == MESSAGING_STYLE
            val latest = if (messaging) latestMessage(extras) else null
            val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            val title = latest?.sender?.takeIf { it.isNotBlank() }
                ?: extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.takeIf { it.isNotBlank() }
                ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.takeIf { it.isNotBlank() }
                ?: app.label
            val text = latest?.text
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.takeIf { it.isNotBlank() }
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
            val actions = if (sensitive || notification == null) emptyList() else
                notification.actions.orEmpty().withIndex()
                    .map { (index, action) -> Triple(index, action, TakuAgentAction.from(action)) }
                    .filter { (_, action, agent) ->
                        action.actionIntent != null && !action.isContextual && !action.title.isNullOrBlank() &&
                            (action.remoteInputs.isNullOrEmpty() || agent?.result == TakuAgentAction.RESULT_REPLY)
                    }
                    .map { (index, action, agent) -> TakuCardAction(index, action.title, agent) }
                    .takeLast(MAX_ACTIONS)
            val original = sbn.notification
            val details = if (sensitive || notification == null) null else details(notification, actions.isNotEmpty())
            return TakuNotificationCard(
                key = entry.key,
                sbn = sbn,
                packageName = sbn.packageName,
                appLabel = app.label,
                appIcon = app.icon,
                image = if (notification == null) null else latest?.icon ?: notification.getLargeIcon(),
                title = title,
                text = text,
                context = if (notification == null) null else
                    conversationTitle?.takeIf { messaging && it.isNotBlank() }
                        ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.takeIf { it.isNotBlank() },
                whenMillis = original.`when`.takeIf { it > 0 } ?: sbn.postTime,
                showWhen = extras.getBoolean(Notification.EXTRA_SHOW_WHEN, true),
                conversation = messaging,
                actions = actions,
                sensitive = sensitive,
                dismissable = entry.row?.canViewBeDismissed() ?: entry.isClearable,
                clickable = original.contentIntent != null || original.fullScreenIntent != null,
                details = details,
            )
        }

        private class Message(val sender: CharSequence?, val text: CharSequence?, val icon: Icon?)

        /**
         * The expanded form [notification] defines, by its template (`EXTRA_TEMPLATE`) and extras, or
         * its custom expanded view; null when it has none (then only [hasActions] can make it expand).
         */
        @Suppress("DEPRECATION")
        private fun details(notification: Notification, hasActions: Boolean): TakuCardDetails? {
            val extras = notification.extras ?: Bundle.EMPTY
            val template = extras.getString(Notification.EXTRA_TEMPLATE)?.substringAfterLast('$')
            val bigTitle = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.takeIf { it.isNotBlank() }
            val summary = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.takeIf { it.isNotBlank() }
            val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
            val progress = extras.getInt(Notification.EXTRA_PROGRESS, 0)
            val hasProgress = progressMax > 0 || indeterminate
            fun make(style: String, picture: Icon? = null, description: CharSequence? = null,
                     bigText: CharSequence? = null, lines: List<CharSequence> = emptyList(),
                     messages: List<TakuCardMessage> = emptyList(), custom: RemoteViews? = null) =
                TakuCardDetails(style, bigTitle, bigText, summary, picture, description, lines, messages,
                    progressMax, progress, indeterminate, custom)
            // The app's own expanded layout comes first: Android shows it instead of any template.
            notification.bigContentView?.let { return make("custom", custom = it) }
            return when (template) {
                "BigTextStyle" -> extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.takeIf { it.isNotBlank() }
                    ?.let { make("bigText", bigText = it) }
                "BigPictureStyle" -> (extras.getParcelable(Notification.EXTRA_PICTURE_ICON, Icon::class.java)
                    ?: extras.getParcelable(Notification.EXTRA_PICTURE, android.graphics.Bitmap::class.java)
                        ?.let(Icon::createWithBitmap))
                    ?.let { make("bigPicture", picture = it,
                        description = extras.getCharSequence(Notification.EXTRA_PICTURE_CONTENT_DESCRIPTION)) }
                "InboxStyle" -> extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                    ?.filter { !it.isNullOrBlank() }?.takeIf { it.isNotEmpty() }
                    ?.let { make("inbox", lines = it.take(MAX_LINES)) }
                "MessagingStyle" -> messages(extras).takeIf { it.isNotEmpty() }?.let { make("messaging", messages = it) }
                "MediaStyle", "DecoratedMediaCustomViewStyle" -> if (hasActions) make("media") else null
                "CallStyle" -> if (hasActions) make("call") else null
                else -> null
            } ?: when {
                hasProgress -> make("progress")
                hasActions -> make("actions")
                else -> null
            }
        }

        /** The latest [MAX_MESSAGES] messages of a MessagingStyle notification, oldest first. */
        private fun messages(extras: Bundle): List<TakuCardMessage> {
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java) ?: return emptyList()
            return messages.mapNotNull { it as? Bundle }.takeLast(MAX_MESSAGES).map { bundle ->
                val person = bundle.getParcelable(KEY_SENDER_PERSON, Person::class.java)
                TakuCardMessage(person?.name ?: bundle.getCharSequence(KEY_SENDER), bundle.getCharSequence(KEY_TEXT))
            }
        }

        /** The newest message of a MessagingStyle notification (the bundles `Notification` writes). */
        private fun latestMessage(extras: Bundle): Message? {
            val messages: Array<Parcelable> =
                extras.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java) ?: return null
            val last = messages.lastOrNull() as? Bundle ?: return null
            val person = last.getParcelable(KEY_SENDER_PERSON, Person::class.java)
            return Message(
                sender = person?.name ?: last.getCharSequence(KEY_SENDER),
                text = last.getCharSequence(KEY_TEXT),
                icon = person?.icon,
            )
        }

        private val MESSAGING_STYLE = Notification.MessagingStyle::class.java.name
        private const val KEY_TEXT = "text"
        private const val KEY_SENDER = "sender"
        private const val KEY_SENDER_PERSON = "sender_person"
        /** Android shows up to three action buttons on an expanded notification. */
        const val MAX_ACTIONS = 3
        /** InboxStyle: Android shows the first six lines. */
        const val MAX_LINES = 6
        const val MAX_MESSAGES = 5
    }
}

/** App label and icon per package, read from the ApplicationInfo the notification carries. */
class AppInfoCache {
    class App(val label: CharSequence, val icon: Drawable?)

    private val cache = HashMap<String, Pair<Long, App>>()

    fun get(context: Context, sbn: StatusBarNotification): App {
        val info = sbn.notification.extras.getParcelable(EXTRA_APPLICATION_INFO, ApplicationInfo::class.java)
            ?: try {
                context.packageManager.getApplicationInfo(sbn.packageName, PackageManager.ApplicationInfoFlags.of(0))
            } catch (missing: PackageManager.NameNotFoundException) {
                null
            }
        val cacheKey = "${sbn.user}:${sbn.packageName}"
        val version = info?.let { it.sourceDir.hashCode().toLong() } ?: 0L
        cache[cacheKey]?.let { (cachedVersion, app) -> if (cachedVersion == version) return app }
        val pm = context.packageManager
        val app = App(info?.let(pm::getApplicationLabel) ?: sbn.packageName, info?.let(pm::getApplicationIcon))
        cache[cacheKey] = version to app
        return app
    }

    fun retain(packages: Set<String>) {
        cache.keys.retainAll { key -> key.substringAfter(':') in packages }
    }

    private companion object {
        /** `Notification.EXTRA_BUILDER_APPLICATION_INFO`: every Builder-made notification carries it. */
        const val EXTRA_APPLICATION_INFO = "android.appInfo"
    }
}
