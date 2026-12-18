package org.agentos.live.handoff

internal data class HandoffPeer(val id: String, val name: String)

internal data class HandoffState(
    val enabled: Boolean = false,
    val connected: Boolean = false,
    val role: String = "off",
    val peer: String = "",
    val error: String = "",
    /** With [error] "denied": the reason the refusing device gave, see [refusalText]. */
    val refusal: String = "",
    val mic: Boolean = false,
    val peers: List<HandoffPeer> = emptyList(),
    val ownerId: String = "",
    val selfId: String = "",
    val selfName: String = "",
    val meshReady: Boolean = false,
    val inviteCode: String = "",
    val inviting: Boolean = false,
    val connecting: Boolean = false,
) {
    // The local enrollment screen can render the capability; diagnostics never contain it.
    override fun toString() = "HandoffState(role=$role, links=${peers.size}, error=$error)"
}
