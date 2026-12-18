package org.agentos.live.handoff

/** [slot]: the number the user calls this device by, 0 to 3. -1 while it has none. */
internal data class HandoffPeer(val id: String, val name: String, val slot: Int = -1)

internal data class HandoffState(
    val enabled: Boolean = false,
    val connected: Boolean = false,
    val role: String = "off",
    val peer: String = "",
    val error: String = "",
    /** With [error] "denied": the reason the refusing device gave, see [refusalText]. */
    val refusal: String = "",
    val peers: List<HandoffPeer> = emptyList(),
    val ownerId: String = "",
    val selfId: String = "",
    val selfName: String = "",
    /** This phone's number in the group, -1 while it has none. */
    val selfSlot: Int = -1,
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
) {
    // The local enrollment screen can render the capability; diagnostics never contain it.
    override fun toString() = "HandoffState(role=$role, links=${peers.size}, error=$error)"
}
