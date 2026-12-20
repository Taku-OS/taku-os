package org.agentos.live.handoff

/** [slot]: the number the user calls this device by, 0 to 3. -1 while it has none. */
internal data class HandoffPeer(
    val id: String,
    val name: String,
    val slot: Int = -1,
    /** Null identifies older peers that don't announce the microphone policy. */
    val muted: Boolean? = null,
    val singleSession: Boolean = false,
    val canAnchor: Boolean = false,
)

internal data class HandoffState(
    val enabled: Boolean = false,
    val connected: Boolean = false,
    val role: String = "off",
    val peer: String = "",
    val error: String = "",
    /** With [error] "denied": the reason the refusing device gave, see [refusalHint]. */
    val refusal: String = "",
    val peers: List<HandoffPeer> = emptyList(),
    val ownerId: String = "",
    val selfId: String = "",
    val selfName: String = "",
    /** This phone's number in the group, -1 while it has none. */
    val selfSlot: Int = -1,
    /** Remembered independently of temporary pauses while the panel is in front. */
    val selfMuted: Boolean = false,
    val ownerMuted: Boolean? = null,
    /** The holder has a ready session. This is separate from its mute choice. */
    val listening: Boolean = role == "host" || role == "standby",
    val singleSession: Boolean = true,
    val canAnchor: Boolean = false,
    val pendingTargetId: String = "",
    val confirmationTargetId: String = "",
    val confirmationId: String = "",
    val canCancel: Boolean = false,
    val reconnecting: Boolean = false,
    /** This phone holds control and its Live session is not hearing the user yet. */
    val takingOver: Boolean = false,
    /** The holder is not reachable and Live is on. A member is about to take over. */
    val holderLost: Boolean = false,
    /** The phone the model sees and operates, when that is not the holder itself. This phone's own id on that phone. */
    val bodyId: String = "",
    /** The holder has asked a phone to be the body and waits for its answer. */
    val bodyAsked: Boolean = false,
    val meshReady: Boolean = false,
    val inviteCode: String = "",
    val inviting: Boolean = false,
    val connecting: Boolean = false,
    /** Local or peer ID for this refusal only. Never infer it from the current holder. */
    val refusalDeviceId: String = "",
) {
    /** A saved desktop may be between discovery and a new dial, with no active socket yet. */
    val connectionOngoing get() = connected || inviting || connecting || reconnecting

    /** True only if the current holder can lend its live connection and both phones allow it. */
    fun keepsMic(targetId: String): Boolean {
        if (ownerId.isEmpty() || targetId.isEmpty()) return false
        if (ownerId == targetId) return true
        if (ownerId == MAC_ID || targetId == MAC_ID) return false
        val anchor = if (ownerId == selfId) singleSession && canAnchor
            else peers.any { it.id == ownerId && it.singleSession && it.canAnchor }
        return anchor && if (targetId == selfId) singleSession else peers.any { it.id == targetId && it.singleSession }
    }

    fun mutedAt(id: String): Boolean? = if (id == selfId) selfMuted else peers.find { it.id == id }?.muted

    // The local enrollment screen can render the capability; diagnostics never contain it.
    override fun toString() = "HandoffState(role=$role, links=${peers.size}, error=$error)"
}
