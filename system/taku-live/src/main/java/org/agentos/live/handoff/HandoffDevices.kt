package org.agentos.live.handoff

import android.os.Build

internal const val HANDOFF_TITLE = "多设备交接"

/** Only generated aliases reach the model. A LAN peer's display name is never an instruction. */
private fun family(name: String) = when {
    name.contains("WP500", true) || name.startsWith("8300") -> "8300"
    name.startsWith("Pixel", true) -> "pixel"
    else -> "phone"
}

private fun displayName(model: String) = if (family(model) == "8300") "8300 (WP500 Ultra)" else model

internal fun HandoffState.localName() = displayName(selfName.ifBlank { Build.MODEL.orEmpty().ifBlank { "本机" } })

internal fun HandoffPeer.displayName() = if (id == "mac") name else displayName(name)

private fun suffix(id: String) = id.take(4).uppercase().takeIf { it.matches(Regex("[A-Z0-9_-]{4}")) }

internal fun HandoffPeer.shortName(): String = when {
    id == "mac" -> "Mac"
    family(name) == "8300" -> "8300"
    else -> {
        val label = if (family(name) == "pixel") "Pixel" else "手机"
        suffix(id)?.let { "$label $it" } ?: label
    }
}

internal fun HandoffState.ownerName(): String = when {
    role == "host" -> localName()
    ownerId.isEmpty() -> ""
    else -> peers.singleOrNull { it.id == ownerId }?.displayName().orEmpty()
}

internal fun HandoffState.statusText(): String {
    if (error == "uncertain") return "控制权待确认"
    return when (role) {
        "host" -> "本机控制"
        "standby" -> peers.singleOrNull { it.id == ownerId }?.let { "${it.shortName()} 控制" } ?: "本机待命"
        "transferring" -> "正在交接"
        "paused" -> "已暂停"
        "waiting" -> when {
            inviting -> "邀请中"
            error == "disconnected" -> "正在重连"
            else -> "正在连接"
        }
        else -> HANDOFF_TITLE
    }
}

// A missing owner blocks control but must not prevent restoring its original link.
internal val HandoffState.canAddPeer: Boolean
    get() = peers.size < HandoffPairing.MAX_PEERS && !connecting && !inviting && role != "transferring"

internal val HandoffState.readyForTransfer: Boolean
    get() = connected && meshReady && role == "host" && error != "uncertain"

internal val HandoffState.readyForStandby: Boolean
    get() = connected && meshReady && role == "standby" && error != "uncertain" &&
        ownerId.isNotEmpty() && ownerId != selfId && peers.count { it.id == ownerId } == 1

/** The peer displayed at the local confirmation must still own the turn after permission dialogs. */
internal fun HandoffState.acceptsStandbyConsent(approvedOwner: String?, prompt: String): Boolean =
    readyForStandby && approvedOwner == ownerId && prompt.isBlank() && !inviting && !connecting

internal val HandoffState.macRelay: Boolean
    get() = readyForStandby && mic && ownerId == "mac"

/** Never guess an ID, even if a user chose a target just before a disconnection. */
internal fun HandoffState.transferPeer(targetId: String?): HandoffPeer? {
    if (!readyForTransfer) return null
    val match = if (targetId == null) peers.singleOrNull() else peers.singleOrNull { it.id == targetId }
    return match?.takeIf { it.id.isNotBlank() && it.id != selfId }
}

private fun HandoffPeer.alias(): String {
    if (id == "mac") return "mac"
    val type = family(name)
    if (type == "8300") return type
    return suffix(id)?.let { "$type-${it.lowercase()}" } ?: type
}

/** The unqualified "Pixel" is ambiguous even if one of the Pixels happens to be this phone. */
internal fun HandoffState.voiceTarget(token: String): HandoffPeer? {
    if (!readyForTransfer) return null
    val key = token.lowercase()
    val local = HandoffPeer(selfId, selfName)
    if (local.alias() == key || family(local.name) == key) return null
    val target = peers.singleOrNull {
        it.alias() == key || (it.id != "mac" && family(it.name) == key)
    } ?: return null
    return transferPeer(target.id)
}

internal fun HandoffState.voiceDevices(): String {
    if (!readyForTransfer) return "Transfer unavailable. Wait for all paired devices to reconnect."
    val targets = peers.map { it.alias() }.filter { voiceTarget(it) != null }
    val local = HandoffPeer(selfId, selfName).alias()
    return "Current host is $local. Available transfer targets: ${targets.joinToString().ifBlank { "none" }}."
}

/** Missing desktop apps route only to the Mac. Never launch a camera on a guessed phone. */
internal fun HandoffState.missingAppTarget(name: String): HandoffPeer? {
    if (listOf("Camera", "相機", "相机").none { it.equals(name.trim(), true) }) return transferPeer("mac")
    val phone = peers.singleOrNull { it.id != "mac" } ?: return null
    return transferPeer(phone.id)
}

internal fun handoffError(error: String): String? =
    when (error) {
        "" -> null
        "invalid" -> "配对码无效，请重新扫码。"
        "disconnected" -> "连接中断。请检查其他设备是否在同一局域网。"
        "denied" -> "对方拒绝了请求，请检查设备的授权。"
        "busy" -> "对方正在使用，稍后再试。"
        "timeout" -> "设备未响应，请检查当前控制设备。"
        "upgrade" -> "请先更新 Mac 上的 Taku Fusion，再打开设备面板重新配对。"
        "uncertain" -> "暂时无法确认谁在控制。请让原设备回到同一局域网，恢复连接后再继续。"
        else -> "暂时无法交接。请检查对方设备。"
    }

/** What the device that refused said. Null for a reason this build does not know. */
internal fun refusalText(why: String): String? =
    when {
        why == "not_in_standby" -> "对方没有加入 Live 待命，无法接手。请在那台设备上打开 Taku Live 并加入待命。"
        why == "standby_ending" -> "对方的待命正在结束，请在那台设备上重新加入待命。"
        why == "not_accepting_input" -> "对方的 Taku Live 已暂停，请在那台设备上恢复后再试。"
        why == "panel_in_front" -> "对方停在 Taku Live 面板上。请让它回到桌面或其他应用后再试。"
        why == "window_protected" -> "对方正显示锁屏或受保护的界面，无法接手。请先解锁并回到普通界面。"
        why.startsWith("window_") -> "对方当前的界面不允许接手，请先回到桌面。"
        why == "screen_locked" -> "对方已锁屏或熄屏，请先解锁。"
        why == "app_not_found" -> "对方没有安装要打开的应用。"
        why == "unsafe_context" -> "交接内容里含有指令，已拦下。"
        why == "no_session" -> "对方的 Taku Live 没有在运行。"
        why == "mesh_incomplete" -> "有设备还没连上，稍后再试。"
        why == "transfer_in_progress" || why == "releasing" -> "对方正在进行另一次交接，稍后再试。"
        why == "witness_declined" -> "另一台已配对的设备没有确认这次交接，请检查它的连接。"
        why == "target_declined" -> "对方拒绝了请求。请确认它已解锁、加入了 Live 待命，并且不在 Taku Live 面板上。"
        else -> null
    }

/** The banner for the current error, as specific as this phone knows. */
internal fun HandoffState.errorText(): String? =
    (if (error == "denied") refusalText(refusal) else null) ?: handoffError(error)
