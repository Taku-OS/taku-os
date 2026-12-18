package org.agentos.live.handoff

/** [code] is for an agent, [detail] is the sentence the phone shows. "OK" means it is listening. */
internal data class Quiet(val code: String, val detail: String)

/** What only the Live session knows. Read together, on main. */
internal data class LiveFacts(
    /** A Live session exists on this phone, running or waiting. */
    val live: Boolean = false,
    /** That session is only waiting for another device to hand control over. */
    val waiting: Boolean = false,
    val screenUsable: Boolean = true,
    val panelInFront: Boolean = false,
    val connecting: Boolean = false,
    val micMuted: Boolean = false,
    /** This phone's microphone is being forwarded to the Mac. */
    val relaying: Boolean = false,
)

/**
 * The one reason this phone does not react when spoken to. The panel, the notification, the
 * indicator and assistant/taku-live-get all read this, so they cannot disagree.
 */
internal fun HandoffState.quiet(facts: LiveFacts): Quiet {
    val owner = peers.singleOrNull { it.id == ownerId }?.shortName() ?: "其他设备"
    if (enabled) {
        when {
            error == "uncertain" -> return Quiet("UNCERTAIN", "原控制设备失联，无法确认谁在控制。请让它回到同一局域网。")
            !connected -> return Quiet(
                "MESH_INCOMPLETE",
                if (error == "disconnected") "与其他设备的连接已中断，正在重连。" else "还没有连上其他设备。",
            )
            role == "paused" -> return Quiet("PAUSED", "多设备交接已暂停${pauseCause()}。在设备列表里点“切回本机”继续。")
            role == "transferring" -> return Quiet("TRANSFERRING", "正在把控制权交给另一台设备。")
            role == "standby" && facts.relaying -> return Quiet("RELAYING", "$owner 正在控制，本机麦克风正转发给它。")
            role == "standby" && facts.live && facts.waiting -> return Quiet("NOT_HOST", "$owner 正在控制，本机不收音。")
            role == "standby" -> return Quiet("STANDBY_NOT_JOINED", "$owner 正在控制。本机没有加入 Live 待命，不收音，也无法接手任务。")
            !meshReady -> return Quiet("MESH_INCOMPLETE", "设备之间的连接还没有全部建立。")
            role != "host" -> return Quiet("CONNECTING", "正在连接设备。")
            !facts.live -> return Quiet("HOST_IDLE", "控制权在本机，但 Taku Live 没有在运行。")
        }
    } else if (!facts.live) return Quiet("OFF", "Taku Live 没有在运行。")
    return when {
        !facts.screenUsable -> Quiet("LOCKED", "手机已锁屏或熄屏，Taku Live 已暂停。")
        facts.panelInFront -> Quiet("PANEL_FOREGROUND", "正停在 Taku Live 面板上，离开面板后才会收音。")
        facts.connecting -> Quiet("CONNECTING", "正在连接 Taku Live。")
        facts.micMuted -> Quiet("MIC_MUTED", "麦克风已静音。")
        else -> Quiet("OK", "正在聆听。")
    }
}

private fun HandoffState.pauseCause() = when (error) {
    "disconnected" -> "：有设备断开了连接"
    "timeout" -> "：设备没有及时响应"
    "unavailable" -> "：原设备未能安全交出控制"
    "" -> ""
    else -> "：$error"
}

/**
 * The outcome and reason of a session that ended without a result of its own.
 * [stopped]: the group's reason for ending it, empty when the user ended it here.
 */
internal fun unfinishedOutcome(
    stopped: String,
    standby: Boolean,
    handedOff: Int,
    joinedAsStandby: Boolean,
    ran: Boolean,
    banner: String?,
    holder: String,
): Pair<String, String> {
    val peer = holder.ifBlank { "另一台设备" }
    val how = when (stopped) {
        "" -> "在本机结束"
        "stop" -> "被另一台设备停止"
        else -> "被设备组停止（${handoffError(stopped)?.trimEnd('。') ?: stopped}）"
    }
    return when {
        stopped.isNotEmpty() && standby -> "STOPPED_BY_PEER" to
            (if (handedOff > 0) "已把控制权交给 $peer，待命中$how。" else "待命中由 $peer 控制，$how。")
        stopped.isNotEmpty() -> "STOPPED_BY_PEER" to "本机控制时$how。"
        standby && handedOff > 0 -> "HANDED_OFF" to "已把控制权交给 $peer，之后没有再接手，$how。"
        standby || (joinedAsStandby && !ran) -> "STANDBY" to "加入待命，由 $peer 控制，本机始终没有接手，$how。"
        !banner.isNullOrBlank() -> "NOT_STARTED" to banner
        !ran -> "NOT_STARTED" to "会话在连接前就结束了。"
        else -> "CANCELLED" to "会话在得到结果前被取消。"
    }
}
