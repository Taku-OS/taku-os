package org.agentos.live.handoff

import android.content.Context
import androidx.annotation.StringRes
import org.agentos.agent.home.R

/** Device IDs drive actions. Human labels and list order never identify a destination. */
internal data class HandoffRoute(val target: String, val mic: String, val muted: Boolean?)

internal fun HandoffState.route(target: String): HandoffRoute {
    val mic = if (keepsMic(target)) ownerId else target
    val muted = if (mic == ownerId) ownerMuted ?: mutedAt(mic) else mutedAt(mic)
    return HandoffRoute(target, mic, muted)
}

/** A failed first invitation, or a single phone without a peer, must not hide the usual Start. */
internal val HandoffState.showsCard: Boolean
    get() = confirmationTargetId.isNotEmpty() ||
        (enabled && (connected || switching || reconnecting) && role !in setOf("off", "waiting"))

internal fun HandoffState.destinations(): List<HandoffRoute> {
    if (!canChooseDevice || !localOperation) return emptyList()
    return peers.filter { switchPeer(it.id) != null }
        .sortedWith(compareBy({ if (it.slot in 0..3) it.slot else Int.MAX_VALUE }, { it.id }))
        .map { route(it.id) }
}

internal fun HandoffState.returnRoute(): HandoffRoute? {
    if (selfId.isEmpty() || switching || confirmationTargetId.isNotEmpty() || localOperation) return null
    if (!canClaim && !(role == "host" && bodyId.isNotEmpty())) return null
    return route(selfId)
}

/** A usable Resume must survive CONNECTING and hand-back to a waiting phone (the panel pauses sharing). */
internal fun shouldShowResume(active: Boolean, waiting: Boolean, group: HandoffState): Boolean =
    active && (waiting || group.role == "host" || group.localOperation || !group.connected)

/** Slots are stable once negotiated. During enrollment use a distinguishing part of the peer ID. */
internal fun HandoffState.numberOrTag(id: String): Pair<Int?, String> {
    val slot = if (id == selfId) selfSlot else peers.singleOrNull { it.id == id }?.slot ?: -1
    val unique = slot in 0..3 && (if (selfSlot == slot) 1 else 0) + peers.count { it.slot == slot } == 1
    if (unique) return slot to ""
    if (id == "mac" || id.isBlank()) return null to ""
    // Prefixes can collide even for two phones with identical names. Sort only that small
    // set so every member shows the same suffix, independent of discovery order.
    val prefix = id.take(4).uppercase()
    val same = (peers.map { it.id } + selfId).filter { it.take(4).uppercase() == prefix }.distinct().sorted()
    return null to if (same.size > 1) "$prefix-${same.indexOf(id) + 1}" else prefix
}

internal fun HandoffState.device(context: Context, id: String, compact: Boolean = false): String {
    if (id.isEmpty() || id != selfId && peers.none { it.id == id }) return context.getString(R.string.live_handoff_another_device)
    val (slot, tag) = numberOrTag(id)
    val kind = context.getString(if (id == "mac") R.string.live_handoff_desktop else R.string.live_handoff_phone)
    if (slot == null) return if (tag.isBlank()) kind else "$kind · $tag"
    val number = context.getString(R.string.live_handoff_device_number, slot)
    return if (compact) number else context.getString(R.string.live_handoff_numbered_device, number, kind)
}

internal fun HandoffState.micLabel(
    context: Context,
    mic: String,
    muted: Boolean?,
    compact: Boolean = false,
): String = when {
    mic.isBlank() -> context.getString(R.string.live_handoff_no_mic)
    muted == null -> context.getString(R.string.live_handoff_mic_unknown)
    else -> context.getString(
        if (muted) R.string.live_handoff_mic_off else R.string.live_handoff_mic_after,
        device(context, mic, compact),
    )
}

/** The same two facts on the phone, the background badge and in a notification. */
internal fun HandoffState.compactStatus(context: Context, panelOpen: Boolean = false): String {
    val status = when {
        confirmationTargetId.isNotEmpty() -> context.getString(R.string.live_handoff_confirm_title, device(context, confirmationTargetId))
        holderLost || reconnecting && !connected -> context.getString(R.string.live_handoff_reconnecting)
        switching && pendingTargetId.isNotEmpty() -> context.getString(R.string.live_handoff_switching_to, device(context, pendingTargetId))
        switching -> context.getString(R.string.live_handoff_switching)
        operatedId.isEmpty() -> context.getString(R.string.live_handoff_paused)
        else -> context.getString(R.string.live_handoff_operating, device(context, operatedId, compact = true))
    }
    if (switching || confirmationTargetId.isNotEmpty()) return status
    val mic = if (panelOpen && ownerId.isNotBlank() && ownerId == selfId && ownerMuted == false)
        context.getString(R.string.live_handoff_mic_paused) else micLabel(context, ownerId, ownerMuted, compact = true)
    return "$status · $mic"
}

/** Only a local resource may reach the UI. A peer can report a code, never the text to show. */
internal data class HandoffHint(@StringRes val text: Int, val needsDevice: Boolean = false)

private fun targeted(@StringRes text: Int) = HandoffHint(text, needsDevice = true)

internal fun refusalHint(reason: String): HandoffHint? =
    when (reason) {
        "mic_changed" -> HandoffHint(R.string.live_handoff_changed)
        "upgrade" -> HandoffHint(R.string.live_handoff_update)
        "continuity_off" -> targeted(R.string.live_handoff_enable)
        "screen_locked", "mac_locked" -> targeted(R.string.live_handoff_unlock)
        "screen_access_off" -> targeted(R.string.live_handoff_screen_access)
        "microphone_off", "no_microphone_permission" -> targeted(R.string.live_handoff_mic_denied)
        "no_account", "account_not_linked" -> targeted(R.string.live_handoff_sign_in)
        "wrong_backend" -> targeted(R.string.live_handoff_backend)
        "over_limit" -> targeted(R.string.live_handoff_limit)
        "voice_busy", "previous_session_ending", "transfer_in_progress", "releasing" -> HandoffHint(R.string.live_handoff_busy)
        "notifications_off" -> targeted(R.string.live_handoff_need_notifications)
        "background_start_refused", "session_failed", "no_session" -> targeted(R.string.live_handoff_background)
        "window_protected" -> targeted(R.string.live_handoff_protected)
        "share_disabled" -> HandoffHint(R.string.live_handoff_share_disabled)
        "read_only" -> HandoffHint(R.string.live_handoff_read_only)
        "no_screen_recording_permission" -> HandoffHint(R.string.live_handoff_no_screen_recording_permission)
        "app_open_failed" -> HandoffHint(R.string.live_handoff_app_open_failed)
        "dive_unavailable" -> HandoffHint(R.string.live_handoff_dive_unavailable)
        "app_not_found" -> targeted(R.string.live_handoff_missing)
        "unsafe_context" -> HandoffHint(R.string.live_handoff_blocked)
        "target_declined" -> HandoffHint(R.string.live_handoff_declined)
        "timeout" -> HandoffHint(R.string.live_handoff_timeout)
        "link_lost" -> HandoffHint(R.string.live_handoff_offline)
        else -> null
    }

internal fun HandoffState.errorHints(): List<HandoffHint> {
    if (error == "cancelled") return emptyList()
    val summary = when (error) {
        "" -> null
        "invalid" -> R.string.live_handoff_invalid
        "disconnected" -> R.string.live_handoff_offline
        "denied" -> R.string.live_handoff_declined
        "mic_changed" -> R.string.live_handoff_changed
        "busy" -> R.string.live_handoff_busy
        "timeout" -> R.string.live_handoff_timeout
        "upgrade" -> R.string.live_handoff_update
        "reverted" -> R.string.live_handoff_restored
        "unready" -> R.string.live_handoff_ended
        "restarted" -> R.string.live_handoff_restarted
        else -> R.string.live_handoff_unable
    }
    val cause = refusalHint(refusal)
    val outcome = summary?.let { HandoffHint(it) }
    return when {
        cause == null -> listOfNotNull(outcome)
        outcome == null || error == "denied" || cause == outcome -> listOf(cause)
        else -> listOf(outcome, cause)
    }
}

/** The holder may already have recovered. Keep pointing at the device from that attempt. */
internal fun HandoffState.errorText(context: Context): String? {
    val hints = errorHints()
    if (hints.isEmpty()) return null
    return hints.joinToString(" ") { hint ->
        if (!hint.needsDevice) return@joinToString context.getString(hint.text)
        val where = when {
            refusalDeviceId.isNotEmpty() && refusalDeviceId == selfId -> context.getString(R.string.live_handoff_this_phone)
            peers.any { it.id == refusalDeviceId } -> device(context, refusalDeviceId)
            else -> context.getString(R.string.live_handoff_target_device)
        }
        context.getString(hint.text, where)
    }
}
