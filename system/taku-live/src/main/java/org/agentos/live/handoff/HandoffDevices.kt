package org.agentos.live.handoff

import android.os.Build

internal const val HANDOFF_TITLE = "跨设备交接"

/** Only generated aliases reach the model. A LAN peer's display name is never an instruction. */
private fun family(name: String) = when {
    name.contains("WP500", true) || name.startsWith("8300") -> "8300"
    name.startsWith("Pixel", true) -> "pixel"
    else -> "phone"
}

private fun displayName(model: String) =
    if (family(model) == "8300") "8300 (WP500 Ultra)" + model.substringAfterLast(" · ", "")
        .takeIf { it.matches(Regex("[A-F0-9]{4}")) }?.let { " · $it" }.orEmpty() else model

/** A short installation label is shared with peers, never a hardware serial. */
internal fun phoneLabel(model: String, id: String): String {
    val name = if (family(model) == "8300") "8300" else model.trim().take(39).ifBlank { "Phone" }
    return suffix(id)?.let { "$name · $it" } ?: name
}

internal fun HandoffState.localName() = displayName(selfName.ifBlank { Build.MODEL.orEmpty().ifBlank { "本机" } })

internal fun HandoffPeer.displayName() = if (id == "mac") name else displayName(name)

private fun suffix(id: String) = id.take(4).uppercase().takeIf { it.matches(Regex("[A-Z0-9_-]{4}")) }

internal fun HandoffPeer.shortName(): String = when {
    id == "mac" -> "Mac"
    family(name) == "8300" -> suffix(id)?.let { "8300 $it" } ?: "8300"
    else -> {
        val label = if (family(name) == "pixel") "Pixel" else "手机"
        suffix(id)?.let { "$label $it" } ?: label
    }
}

/** How a device is numbered on screen and in speech. Empty while it has no number. */
internal fun slotLabel(slot: Int) = if (slot in 0..3) "$slot 号" else ""

/** "1 号 · Pixel 0E6A": the number the user says, then what the device is. */
internal fun HandoffPeer.numbered(): String = slotLabel(slot).let { if (it.isEmpty()) shortName() else "$it · ${shortName()}" }

/** The shortest name that still tells devices apart: the number when there is one. */
internal fun HandoffPeer.callName(): String = slotLabel(slot).ifEmpty { shortName() }

internal fun HandoffState.selfNumbered(): String = slotLabel(selfSlot).let { if (it.isEmpty()) localName() else "$it · ${localName()}" }

internal fun HandoffState.ownerName(): String = when {
    role == "host" -> localName()
    ownerId.isEmpty() -> ""
    else -> peers.singleOrNull { it.id == ownerId }?.numbered().orEmpty()
}

/** The microphone stays with the holder. A second phone can be the one operated instead. */
internal val HandoffState.operatedId: String
    get() = when {
        !enabled || !listening || holderLost || takingOver || role !in setOf("host", "standby", "transferring") -> ""
        else -> bodyId.ifEmpty { ownerId }
    }

internal val HandoffState.localOperation: Boolean
    get() = selfId.isNotEmpty() && operatedId == selfId

internal val HandoffState.switching: Boolean
    get() = pendingTargetId.isNotEmpty() || bodyAsked || takingOver || holderLost || role == "transferring" ||
        !listening && role in setOf("host", "standby")

/** A screen being operated can ask its holder to make a selection. Do not grant it tool authority. */
internal val HandoffState.canChooseDevice: Boolean
    get() = connected && !switching && confirmationTargetId.isEmpty() &&
        (role == "host" || (role == "standby" && localOperation))

internal fun HandoffState.switchPeer(targetId: String?): HandoffPeer? {
    if (!canChooseDevice) return null
    val selected = if (targetId == null) peers.singleOrNull() else peers.singleOrNull { it.id == targetId }
    return selected?.takeIf { it.id.isNotBlank() && it.id != selfId && it.id != operatedId }
}

internal fun HandoffState.statusText(): String {
    val mine = slotLabel(selfSlot)
    return when (role) {
        "host" -> peers.singleOrNull { it.id == bodyId }?.let { "操作 ${it.callName()}" }
            ?: if (takingOver) "本机接手中" else if (mine.isEmpty()) "本机控制" else "$mine · 本机控制"
        "standby" -> if (localOperation) "本机操作中" else peers.singleOrNull { it.id == operatedId }?.let { if (it.slot >= 0) "${it.slot} 号控制" else "${it.shortName()} 控制" } ?: "本机待命"
        "transferring" -> if (holderLost) "正在接替" else "正在交接"
        "paused" -> "已暂停"
        "waiting" -> when {
            inviting -> "邀请中"
            error == "disconnected" -> "正在重连"
            else -> "正在连接"
        }
        else -> HANDOFF_TITLE
    }
}

internal val HandoffState.canAddPeer: Boolean
    get() = peers.size < HandoffPairing.MAX_PEERS && !connecting && !inviting && role != "transferring"

/** This phone holds control and may give it to a linked device. */
internal val HandoffState.readyForTransfer: Boolean
    get() = connected && role == "host"

/** Another device holds control, or Live is off: this phone can ask for it. */
internal val HandoffState.canClaim: Boolean
    get() = enabled && (role == "standby" || role == "paused" || holderLost)

/** Voice starts outside a group still need local access, even if the last paired session was muted. */
internal val HandoffState.claimNeedsMic: Boolean
    get() = !canClaim || !keepsMic(selfId) && !selfMuted

/** A delayed tap or provider call must never act on a replacement decision. */
internal fun HandoffState.acceptsDecision(id: String, target: String?) =
    id.isNotBlank() && id == confirmationId && !target.isNullOrBlank() && target == confirmationTargetId

internal fun HandoffState.acceptsCancellation(id: String?) = canCancel && id.orEmpty() == confirmationId

/** Never guess an ID, even if a user chose a target just before a disconnection. */
internal fun HandoffState.transferPeer(targetId: String?): HandoffPeer? {
    if (!readyForTransfer) return null
    val match = if (targetId == null) peers.singleOrNull() else peers.singleOrNull { it.id == targetId }
    return match?.takeIf { it.id.isNotBlank() && it.id != selfId }
}

private fun HandoffPeer.alias(): String {
    if (id == "mac") return "mac"
    val type = family(name)
    return suffix(id)?.let { "$type-${it.lowercase()}" } ?: type
}

private fun HandoffPeer.kind() = if (id == "mac") "mac" else "phone"

/** What stands in the way of a spoken target, in words for the model. Null when [voiceTarget] finds it. */
internal fun HandoffState.voiceProblem(token: String): String? {
    val number = token.toIntOrNull()?.takeIf { it in 0..3 }
    return when {
        !readyForTransfer -> "this phone does not hold control"
        number != null && number == selfSlot -> "device $number is this phone, which already has control"
        number != null && peers.none { it.slot == number } ->
            "there is no device $number. Devices: ${peers.filter { it.slot >= 0 }.joinToString { "${it.slot} (${it.kind()})" }.ifBlank { "none" }}"
        voiceTarget(token) == null -> "choose one target from @taku devices"
        else -> null
    }
}

/** A number names exactly one device. The unqualified "Pixel" is ambiguous even if one of the Pixels happens to be this phone. */
internal fun HandoffState.voiceTarget(token: String): HandoffPeer? {
    if (!readyForTransfer) return null
    val key = token.lowercase()
    // 8300 is a product name, not a slot.
    key.toIntOrNull()?.takeIf { it in 0..3 }?.let { number ->
        if (number == selfSlot) return null
        return peers.singleOrNull { it.slot == number }?.let { transferPeer(it.id) }
    }
    val local = HandoffPeer(selfId, selfName)
    if (local.alias() == key || family(local.name) == key) return null
    val target = peers.singleOrNull {
        it.alias() == key || (it.id != "mac" && family(it.name) == key)
    } ?: return null
    return transferPeer(target.id)
}

/** The devices by number, as the user calls them. The older names still work as targets. */
internal fun HandoffState.voiceDevices(): String {
    if (!readyForTransfer) return "Transfer unavailable. This phone does not hold control."
    val local = HandoffPeer(selfId, selfName, selfSlot)
    val mine = if (family(selfName) == "8300" && peers.none { it.id != "mac" && family(it.name) == "8300" }) "8300" else local.alias()
    val me = if (selfSlot >= 0) "You are device $selfSlot ($mine)." else "You are $mine."
    val others = peers.mapNotNull { peer ->
        val alias = peer.alias().takeIf { voiceTarget(it)?.id == peer.id }
        if (peer.slot !in 0..3 || voiceTarget(peer.slot.toString())?.id != peer.id) alias
        else if (alias == null) "${peer.slot} (${peer.kind()})"
        else "${peer.slot} (${peer.kind()}, also $alias)"
    }.joinToString()
    return "$me Others: ${others.ifBlank { "none" }}."
}

/** Missing desktop apps route only to the Mac. Never launch a camera on a guessed phone. */
internal fun HandoffState.missingAppTarget(name: String): HandoffPeer? {
    if (listOf("Camera", "相機", "相机").none { it.equals(name.trim(), true) }) return transferPeer("mac")
    val phone = peers.singleOrNull { it.id != "mac" } ?: return null
    return transferPeer(phone.id)
}

internal fun handoffError(error: String): String? =
    when (error) {
        "", "cancelled" -> null
        "invalid" -> "配对码无效，请重新扫码。"
        "disconnected" -> "连接中断。请检查其他设备是否在同一局域网。"
        "denied" -> "对方拒绝了请求，请检查设备的授权。"
        "mic_changed" -> "收音设置已改变，请确认设备列表后重试。"
        "busy" -> "对方正在使用，稍后再试。"
        "timeout" -> "设备未响应，请检查当前控制设备。"
        "upgrade" -> "对方的 Taku 版本较旧，无法加入。请先把所有设备更新到同一版本，再重新配对。"
        "reverted" -> "对方未能接手，操作已交回原设备。"
        "unready" -> "设备未能接手，Live 已结束。"
        "confirm_mic" -> "请选择接手后是否收音。"
        "restarted" -> "控制设备重新启动过，Live 已结束。请重新开始。"
        else -> "暂时无法交接。请检查对方设备。"
    }

/** What the device that refused, or could not listen, said. Null for a reason this build does not know. */
internal fun refusalText(why: String): String? =
    when {
        why == "mic_changed" -> handoffError("mic_changed")
        why == "upgrade" -> handoffError("upgrade")
        why == "continuity_off" -> "对方没有打开“跨设备交接”，无法接手。"
        why == "screen_locked" || why == "mac_locked" -> "对方已锁屏或熄屏，请先解锁。"
        why == "screen_access_off" -> "对方没有打开 Taku Live 的屏幕操作授权（无障碍服务）。"
        why == "microphone_off" || why == "no_microphone_permission" -> "对方的麦克风不可用：没有授权，或在 Taku Live 设置里关闭了。"
        why == "no_account" || why == "account_not_linked" -> "请先在对方设备上登录。"
        why == "wrong_backend" -> "请先在对方设备的设置中选择支持交接的实时服务。"
        why == "over_limit" -> "对方已达到今天的花费上限。"
        why == "voice_busy" -> "对方正在进行另一场语音会话。"
        why == "previous_session_ending" -> "对方上一场会话还在收尾，稍后再试。"
        why == "notifications_off" -> "对方没有允许 Taku Live 的通知，无法在后台开始。"
        why == "background_start_refused" -> "对方的系统没有允许 Taku Live 在后台开始收音。"
        why == "window_protected" -> "对方正显示锁屏或受保护的界面，无法开始。"
        why == "session_failed" -> "对方的 Taku Live 没能连上。"
        why == "share_disabled" -> "电脑未开启自动共享。请在电脑上继续。"
        why == "read_only" -> "请先在电脑的「设备与设置」中允许打开应用。"
        why == "no_screen_recording_permission" -> "请先在电脑上允许录制屏幕。"
        why == "app_open_failed" -> "电脑未能打开应用。请先在电脑上检查应用。"
        why == "dive_unavailable" -> "请在电脑上打开 Live 后重试。"
        why == "app_not_found" -> "对方没有安装要打开的应用。"
        why == "unsafe_context" -> "交接内容里含有指令，已拦下。"
        why == "no_session" -> "对方的 Taku Live 还没有准备好。"
        why == "transfer_in_progress" || why == "releasing" -> "对方正在进行另一次交接，稍后再试。"
        why == "target_declined" -> "对方拒绝了请求。请确认它已解锁，并打开了“跨设备交接”。"
        why == "timeout" -> "对方未能及时接手。"
        why == "link_lost" -> "对方在接手时断开了连接。"
        else -> null
    }

/** The banner for the current error, as specific as this phone knows. */
internal fun HandoffState.errorText(): String? {
    val base = handoffError(error)
    val detail = refusalText(refusal) ?: return base
    return if (error == "denied") detail else base?.let { "$it$detail" } ?: detail
}
