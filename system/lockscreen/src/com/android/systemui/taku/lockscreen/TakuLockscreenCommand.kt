package com.android.systemui.taku.lockscreen

import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.statusbar.commandline.Command
import com.android.systemui.statusbar.commandline.CommandRegistry
import java.io.PrintWriter
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.inject.Inject
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * `cmd statusbar lockscreen ...`: the Agent's view of the lock screen. It runs on a background thread.
 * Card and Taku operations hop to the main thread, where the cards run, and call
 * [TakuLockscreenNotifications]. Shortcut operations call [TakuLockscreenShortcuts], the picker's
 * interactor, which blocks. Every reply is one JSON line.
 *
 * Constructed with [TakuKeyguardBlueprint], so the command exists whenever the Taku lock screen does.
 */
@SysUISingleton
class TakuLockscreenCommand
@Inject
constructor(
    registry: CommandRegistry,
    private val notifications: TakuLockscreenNotifications,
    private val shortcuts: TakuLockscreenShortcuts,
    private val lockStatus: TakuLockStatusSection,
    private val edgeGlow: TakuEdgeGlowSection,
    // Also what starts reporting the AI work to the island: it lives as long as the Taku lock screen.
    private val aiWorking: TakuAiWorking,
    private val island: TakuLockscreenIsland,
    private val cards: TakuNotificationSection,
    private val bouncer: TakuBouncerSection,
    private val background: TakuBackgroundSection,
    private val unlockSlide: TakuUnlockSlideSection,
    private val ai: TakuLockscreenAi,
    private val assistant: TakuAssistantSection,
    private val expansion: TakuLockscreenExpansion,
    private val keyguardInteractor: com.android.systemui.keyguard.domain.interactor.KeyguardInteractor,
    @Main private val mainExecutor: Executor,
    @Background backgroundExecutor: Executor,
) {
    init {
        // A duplicate name throws; SystemUI must still start, so fall back to the prefixed name.
        try {
            registry.registerCommand(COMMAND, { Handler() }, backgroundExecutor)
        } catch (taken: IllegalStateException) {
            Log.e(TAG, "cmd statusbar $COMMAND is taken; using $FALLBACK_COMMAND", taken)
            registry.registerCommand(FALLBACK_COMMAND, { Handler() }, backgroundExecutor)
        }
    }

    private fun onMain(block: () -> JSONObject): JSONObject {
        val task = FutureTask(block)
        mainExecutor.execute(task)
        return try {
            task.get(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (timeout: TimeoutException) {
            task.cancel(false)
            TakuLockscreenNotifications.Result.error("TIMEOUT").json()
        }
    }

    fun run(args: List<String>): JSONObject = when (args.getOrNull(0)) {
        "state" -> if (args.size == 1) onMain {
            TakuLockscreenNotifications.Result.OK.json().put("state", state())
        } else usage()
        "notifications" -> if (args.size == 1) onMain {
            TakuLockscreenNotifications.Result.OK.json()
                .put("state", state())
                .put("notifications", notifications.notificationsJson().also { list ->
                    // The layout each card shows now: compact, or expanded after a long press.
                    for (i in 0 until list.length()) list.getJSONObject(i).let { item ->
                        val open = cards.isCardExpanded(item.getString("key"))
                        item.put("expanded", open).put("layout", if (open) "expanded" else "compact")
                    }
                })
                // By app, as the lock screen shows them (TakuNotificationGroups).
                .put("groups", cards.groupsJson())
        } else usage()
        "open" -> if (args.size == 2) onMain { notifications.open(args[1]).json() } else usage()
        "dismiss" -> if (args.size == 2) onMain { notifications.dismiss(args[1]).json() } else usage()
        // A card button, as a tap on it: an AI button runs the AI exactly as `ai run` (and the card) does.
        "action" -> {
            val index = args.getOrNull(2)?.toIntOrNull()
            if (args.size == 3 && index != null) onMain {
                val card = notifications.cards.value.firstOrNull { it.key == args[1] }
                if (card?.actions?.firstOrNull { it.index == index }?.agent != null) runAi(args[1], index)
                else notifications.action(args[1], index).json()
            } else usage()
        }
        "taku" -> if (args.size == 1) onMain { notifications.openTaku().json() } else usage()
        // The notification area's drag: open (compact clock, full list) or closed (tall clock).
        "expand", "collapse" -> if (args.size == 1) onMain {
            if (!keyguardInteractor.isKeyguardShowing.value) TakuLockscreenNotifications.Result.error("KEYGUARD_NOT_SHOWING").json()
            else {
                if (args[0] == "expand") expansion.expand() else expansion.collapse()
                TakuLockscreenNotifications.Result.OK.json().put("expanded", args[0] == "expand")
            }
        } else usage()
        // An app group's stack: open it as a column, or close it again (a tap on the stack, "Collapse").
        "group" -> if (args.size == 3 && (args[2] == "expand" || args[2] == "collapse")) onMain {
            val open = args[2] == "expand"
            when {
                !keyguardInteractor.isKeyguardShowing.value -> TakuLockscreenNotifications.Result.error("KEYGUARD_NOT_SHOWING").json()
                !cards.setGroupExpanded(args[1], open) -> TakuLockscreenNotifications.Result.error("NOT_FOUND").json()
                else -> {
                    // An open group shows in the open list, as the user would reach it.
                    if (open) expansion.expand()
                    TakuLockscreenNotifications.Result.OK.json().put("expanded", open)
                }
            }
        } else usage()
        // One card's expanded form, as a long press: only what the app defined (NOT_EXPANDABLE otherwise).
        "card" -> if (args.size == 3 && (args[2] == "expand" || args[2] == "collapse")) onMain {
            val open = args[2] == "expand"
            val card = notifications.cards.value.firstOrNull { it.key == args[1] }
            when {
                !keyguardInteractor.isKeyguardShowing.value -> TakuLockscreenNotifications.Result.error("KEYGUARD_NOT_SHOWING").json()
                card == null -> TakuLockscreenNotifications.Result.error("NOT_FOUND").json()
                open && !card.expandable -> TakuLockscreenNotifications.Result.error("NOT_EXPANDABLE").json()
                !cards.setCardExpanded(args[1], open) -> TakuLockscreenNotifications.Result.error("NOT_FOUND").json()
                else -> TakuLockscreenNotifications.Result.OK.json().put("expanded", open)
            }
        } else usage()
        "ai" -> aiCommand(args.drop(1))
        "shortcuts" -> shortcutsCommand(args.drop(1))
        else -> usage()
    }

    /** The lock screen's state plus what the island shows on it. */
    private fun state(): JSONObject = notifications.stateJson().put("lockStatus", lockStatus.stateJson())
        // Pulled open by the user (or `expand`); independent of `authenticated`.
        .put("expanded", expansion.expanded.value)
        .put("expansion", expansion.progress.value.toDouble())
        // The Dynamic Island on the lock screen: the activity shown, and its capsule and card as drawn.
        .put("island", island.stateJson().put("capsule", lockStatus.capsuleJson() ?: JSONObject.NULL)
            .put("cardView", cards.islandCardJson() ?: JSONObject.NULL))
        // While an AI shortcut works (Figma 979:783): the working runs, the island activity (`island`
        // key `taku:ai:working`), the capsule's text as drawn and the edge glow.
        .put("aiWorking", aiWorking.stateJson(lockStatus.aiCapsuleText(), edgeGlow))
        // The unlock screen (stock bouncer) as styled by Taku.
        .put("bouncer", bouncer.stateJson())
        // The lock screen's own wallpaper: its source and the layer's opacity.
        .put("wallpaper", background.stateJson())
        // The swipe-up unlock: whether the layer slides (no authentication needed) and how far it is lifted.
        .put("unlockSlide", unlockSlide.stateJson())

    /**
     * The AI shortcuts: the apps' AI actions the menu offers (`ai`), and the runs on the cards. Each
     * operation is the same as the chip, tone pill, "Send reply", Cancel, or Allow / Don't allow in the card.
     */
    private fun aiCommand(args: List<String>): JSONObject {
        fun result(r: TakuLockscreenNotifications.Result) = r.json().put("runs", ai.runsJson())
        return when (args.getOrNull(0)) {
            // The menu checks the App Permission Center: on this background thread, not main.
            null, "list" -> if (args.size <= 1) TakuLockscreenNotifications.Result.OK.json()
                .put("menu", assistant.menuJson())
                .put("menuOpen", onMain { JSONObject().put("open", assistant.menuOpen) }.optBoolean("open"))
                // The centred consent alert: shown for which run (answer with `ai consent KEY allow|deny`).
                .put("consentDialog", onMain { assistant.consentJson() })
                .put("runs", onMain { JSONObject().put("runs", ai.runsJson()) }.optJSONArray("runs")) else usage()
            "run" -> {
                val index = args.getOrNull(2)?.toIntOrNull()
                if (args.size == 3 && index != null) onMain { runAi(args[1], index) } else usage()
            }
            "tone" -> if (args.size == 3) onMain {
                val draft = ai.runs.value[args[1]]?.text.orEmpty()
                result(ai.rewrite(args[1], args[2], draft))
            } else usage()
            // TEXT replaces the draft; without it the draft is sent as it stands.
            "send" -> if (args.size >= 2) onMain {
                result(ai.send(args[1], if (args.size > 2) args.drop(2).joinToString(" ") else null))
            } else usage()
            "cancel" -> if (args.size == 2) onMain { result(ai.cancel(args[1])) } else usage()
            // A run in state "consent": the consent alert's Allow / Don't allow. The grant is an Agent's: the
            // assistant applies the App Permission Center's locks (USER_ONLY in Block and manual modes).
            "consent" -> if (args.size == 3 && (args[2] == "allow" || args[2] == "deny")) onMain {
                result(ai.consent(args[1], args[2] == "allow", fromUser = false))
            } else usage()
            else -> usage()
        }
    }

    /**
     * A menu chip or a card's AI button (`ai run`, or `action` on an AI button): the same
     * [TakuNotificationSection.runAi] the GUI calls, answered with the runs as `ai run` answers. Main thread.
     */
    private fun runAi(key: String, index: Int): JSONObject =
        if (!keyguardInteractor.isKeyguardShowing.value) TakuLockscreenNotifications.Result.error("KEYGUARD_NOT_SHOWING").json()
        else {
            assistant.closeMenu()
            cards.runAi(key, index).json().put("runs", ai.runsJson())
        }

    private fun shortcutsCommand(args: List<String>): JSONObject = runBlocking {
        when (args.getOrNull(0)) {
            null, "list" -> if (args.size <= 1) shortcuts.list() else usage()
            "set" -> if (args.size == 3) shortcuts.set(args[1], args[2]).json() else usage()
            "clear" -> if (args.size == 2) shortcuts.clear(args[1]).json() else usage()
            "app" -> when (args.size) {
                1 -> TakuLockscreenNotifications.Result.OK.json().put("openApp", shortcuts.openAppJson())
                2 -> shortcuts.setOpenApp(args[1]).json().put("openApp", shortcuts.openAppJson())
                else -> usage()
            }
            else -> usage()
        }
    }

    private fun usage() = TakuLockscreenNotifications.Result.error("USAGE").json().put("usage", USAGE)

    private inner class Handler : Command {
        override fun execute(pw: PrintWriter, args: List<String>) = pw.println(run(args))
        override fun help(pw: PrintWriter) = pw.println(USAGE)
    }

    companion object {
        private const val TAG = "TakuLockscreenCommand"
        const val COMMAND = "lockscreen"
        const val FALLBACK_COMMAND = "taku-lockscreen"
        private const val MAIN_TIMEOUT_SECONDS = 5L
        const val USAGE = "lockscreen state | notifications | expand | collapse | group GROUP expand|collapse" +
            " | card KEY expand|collapse | ai [list] | ai run KEY INDEX | ai tone KEY shorter|warmer|cooler" +
            " | ai send KEY [TEXT] | ai cancel KEY | ai consent KEY allow|deny" +
            " | open KEY | dismiss KEY | action KEY INDEX | taku" +
            " | shortcuts [list] | shortcuts set SLOT SHORTCUT | shortcuts clear SLOT" +
            " | shortcuts app [COMPONENT|default]"
    }
}
