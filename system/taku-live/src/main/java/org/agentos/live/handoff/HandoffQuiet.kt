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
    val operated = peers.singleOrNull { it.id == operatedId }?.numbered()?.let { "正在操作 $it。" }.orEmpty()
    val audio = when (ownerMuted) {
        true -> "$owner 已静音"
        false -> "$owner 正在收音"
        null -> "$owner 的收音状态待确认"
    }
    if (enabled && role != "waiting") {
        when {
            confirmationId.isNotEmpty() -> return Quiet("CONFIRM_MIC", "等待确认交接后的收音方式。取消会保留原设备和静音选择。")
            role == "paused" -> return Quiet("PAUSED", "Live 已结束${pauseCause()}。可以在任意设备上重新开始。")
            holderLost -> return Quiet("HOLDER_LOST", "$owner 失联了，正在等待另一台设备接手。")
            role == "transferring" -> return Quiet("TRANSFERRING", "正在交接，接手成功后才会切换。")
            role == "standby" && facts.waiting -> return Quiet("HANDING_OFF", "正在等待 $owner 接手。交接失败会回到原设备。")
            role == "standby" && !listening -> return Quiet("HANDING_OFF", "正在等待 $owner 接手。")
            role == "standby" && localOperation -> return Quiet("BODY", "正在操作本机。$audio，本机不收音。")
            role == "standby" -> return Quiet("NOT_HOST", "$operated$audio，本机不收音。点“在这台手机继续”可以换过来。")
            takingOver && !facts.screenUsable -> return Quiet("LOCKED", "控制权在本机，但手机已锁屏或熄屏，无法聆听。")
            takingOver -> return Quiet("TAKING_OVER", if (ownerMuted == true) "本机正在接手，将保持静音。" else "本机正在接手。")
            !facts.live -> return Quiet("HOST_IDLE", "控制权在本机，但 Taku Live 没有在运行。")
        }
    } else if (!facts.live) return Quiet("OFF", "Taku Live 没有在运行。")
    return when {
        !facts.screenUsable -> Quiet("LOCKED", "手机已锁屏或熄屏，Taku Live 已暂停。")
        facts.panelInFront -> Quiet("PANEL_FOREGROUND", "面板打开时，本机暂停共享。点“继续共享”回到应用。")
        facts.connecting -> Quiet("CONNECTING", "正在连接 Taku Live。")
        facts.micMuted || ownerMuted == true -> Quiet("MIC_MUTED", "${operated}本机已静音。")
        else -> Quiet("OK", "${operated}本机正在收音。")
    }
}

private fun HandoffState.pauseCause() = when (error) {
    "disconnected" -> "：有设备断开了连接"
    "timeout" -> "：设备没有及时响应"
    "unavailable" -> "：原设备未能安全交出控制"
    "unready" -> "：设备未能接手"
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
        released -> "HANDED_OFF" to "$peer 已接手。"
        stopped in setOf("reverted", "superseded") -> "REVERTED" to "本机未能接手，$how。"
        stopped.isNotEmpty() && waiting -> "STOPPED_BY_PEER" to "等待 $peer 接手时$how。"
        stopped.isNotEmpty() -> "STOPPED_BY_PEER" to "本机控制时$how。"
        took && !ran -> "NOT_STARTED" to (banner?.takeIf { it.isNotBlank() } ?: "本机未能接手。")
        !banner.isNullOrBlank() -> "NOT_STARTED" to banner
        !ran -> "NOT_STARTED" to "会话在连接前就结束了。"
        else -> "CANCELLED" to "会话在得到结果前被取消。"
    }
}
