package org.agentos.live.handoff

import android.content.Context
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

/** Present the outcome and a useful next step, never a remote error string. */
internal fun HandoffState.errorText(context: Context): String? {
    if (error == "cancelled") return null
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
    val cause = when (refusal) {
        "mic_changed" -> R.string.live_handoff_changed
        "upgrade" -> R.string.live_handoff_update
        "continuity_off" -> R.string.live_handoff_enable
        "screen_locked", "mac_locked" -> R.string.live_handoff_unlock
        "screen_access_off" -> R.string.live_handoff_screen_access
        "microphone_off", "no_microphone_permission" -> R.string.live_handoff_mic_denied
        "no_account", "account_not_linked" -> R.string.live_handoff_sign_in
        "wrong_backend" -> R.string.live_handoff_backend
        "over_limit" -> R.string.live_handoff_limit
        "voice_busy", "previous_session_ending", "transfer_in_progress", "releasing" -> R.string.live_handoff_busy
        "notifications_off" -> R.string.live_handoff_need_notifications
        "background_start_refused", "session_failed", "no_session" -> R.string.live_handoff_background
        "window_protected" -> R.string.live_handoff_protected
        "share_disabled" -> R.string.live_handoff_share_disabled
        "read_only" -> R.string.live_handoff_read_only
        "no_screen_recording_permission" -> R.string.live_handoff_no_screen_recording_permission
        "app_open_failed" -> R.string.live_handoff_app_open_failed
        "dive_unavailable" -> R.string.live_handoff_dive_unavailable
        "app_not_found" -> R.string.live_handoff_missing
        "unsafe_context" -> R.string.live_handoff_blocked
        "target_declined" -> R.string.live_handoff_declined
        "timeout" -> R.string.live_handoff_timeout
        "link_lost" -> R.string.live_handoff_offline
        else -> return summary?.let(context::getString)
    }
    return if (summary == null || error == "denied" || cause == summary) context.getString(cause)
        else context.getString(summary) + " " + context.getString(cause)
}
