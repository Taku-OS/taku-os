package org.agentos.live.handoff

/** [code] is for an agent, [detail] is the sentence the phone shows. "OK" means it is listening. */
internal data class Quiet(val code: String, val detail: String)

/** What only the Live session knows. Read together, on main. */
internal data class LiveFacts(
    /** A Live session exists on this phone, running or about to. */
    val live: Boolean = false,
    /** That session has let go of control and is waiting to hear that the next device listens. */
    val waiting: Boolean = false,
    val screenUsable: Boolean = true,
    val panelInFront: Boolean = false,
    val connecting: Boolean = false,
    val micMuted: Boolean = false,
)

/**
 * The one reason this phone does not react when spoken to. The panel, the notification, the
 * indicator and assistant/taku-live-get all read this, so they cannot disagree.
 */
internal fun HandoffState.quiet(facts: LiveFacts): Quiet {
    val owner = peers.singleOrNull { it.id == ownerId }?.numbered() ?: "其他设备"
    if (enabled && role != "waiting") {
        when {
            role == "paused" -> return Quiet("PAUSED", "Live 已结束${pauseCause()}。在任意一台设备上开始，那一台就会聆听。")
            holderLost -> return Quiet("HOLDER_LOST", "$owner 失联了，正在由另一台设备接替聆听。")
            role == "transferring" -> return Quiet("TRANSFERRING", "正在把控制权交给另一台设备。")
            role == "standby" && bodyId == selfId && selfId.isNotEmpty() ->
                return Quiet("BODY", "$owner 正在聆听，并在操作本机。对它说话就行，本机不收音。")
            role == "standby" && facts.waiting -> return Quiet("HANDING_OFF", "已交给 $owner，等它开始聆听。它起不来的话本机会接回来。")
            role == "standby" -> return Quiet("NOT_HOST", "$owner 正在聆听，本机不收音。说“切到${slotLabel(selfSlot).replace(" ", "").ifEmpty { "本机" }}”或点“切到本机”可以换过来。")
            takingOver && !facts.screenUsable -> return Quiet("LOCKED", "控制权在本机，但手机已锁屏或熄屏，无法聆听。")
            takingOver -> return Quiet("TAKING_OVER", "本机正在接手，马上开始聆听。")
            !facts.live -> return Quiet("HOST_IDLE", "控制权在本机，但 Taku Live 没有在运行。")
        }
    } else if (!facts.live) return Quiet("OFF", "Taku Live 没有在运行。")
    return when {
        !facts.screenUsable -> Quiet("LOCKED", "手机已锁屏或熄屏，Taku Live 已暂停。")
        facts.panelInFront -> Quiet("PANEL_FOREGROUND", "正停在 Taku Live 面板上，离开面板后才会收音。")
        facts.connecting -> Quiet("CONNECTING", "正在连接 Taku Live。")
        facts.micMuted -> Quiet("MIC_MUTED", "麦克风已静音。")
        else -> Quiet("OK", peers.singleOrNull { it.id == bodyId }?.let { "正在聆听，正在操作 ${it.numbered()}。说“切到${slotLabel(selfSlot).replace(" ", "").ifEmpty { "本机" }}”可以换回本机。" } ?: "正在聆听。")
    }
}

private fun HandoffState.pauseCause() = when (error) {
    "disconnected" -> "：有设备断开了连接"
    "timeout" -> "：设备没有及时响应"
    "unavailable" -> "：原设备未能安全交出控制"
    "unready" -> "：接手的设备没能开始聆听"
    "restarted" -> "：控制设备重新启动过"
    "" -> ""
    else -> "：$error"
}

/**
 * The outcome and reason of a session that ended without a result of its own.
 * [stopped]: the group's reason for ending it, empty when the user ended it here.
 * [released]: the device it handed control to confirmed that it listens. [waiting]: it had let go and not heard back.
 * [took]: it was started to take control over. [ran]: a model session existed.
 */
internal fun unfinishedOutcome(
    stopped: String,
    waiting: Boolean,
    released: Boolean,
    took: Boolean,
    ran: Boolean,
    banner: String?,
    holder: String,
): Pair<String, String> {
    val peer = holder.ifBlank { "另一台设备" }
    val how = when (stopped) {
        "" -> "在本机结束"
        "stop" -> "被另一台设备停止"
        "reverted", "superseded" -> "控制权回到了 $peer"
        else -> "被设备组停止（${handoffError(stopped)?.trimEnd('。') ?: stopped}）"
    }
    return when {
        released -> "HANDED_OFF" to "已把控制权交给 $peer，它已开始聆听。"
        stopped in setOf("reverted", "superseded") -> "REVERTED" to "本机没能及时开始聆听，$how。"
        stopped.isNotEmpty() && waiting -> "STOPPED_BY_PEER" to "已把控制权交给 $peer，等它开始聆听时$how。"
        stopped.isNotEmpty() -> "STOPPED_BY_PEER" to "本机控制时$how。"
        took && !ran -> "NOT_STARTED" to (banner?.takeIf { it.isNotBlank() } ?: "本机接到了控制权，但没能开始聆听。")
        !banner.isNullOrBlank() -> "NOT_STARTED" to banner
        !ran -> "NOT_STARTED" to "会话在连接前就结束了。"
        else -> "CANCELLED" to "会话在得到结果前被取消。"
    }
}
