package org.agentos.agent.home.feed

import org.json.JSONObject

/** Reads Memory's schedule-conflict invitations: which cards Home accepts, and the decisions each one cites. */
internal object MemoryInvitation {
  /** Parses one card of Memory's snapshot; throws when it is not a live invitation Home can check again. */
  fun parse(input: JSONObject, retained: Set<String>): FeedCard = FeedCard.parse(input, "agent").also { card ->
    require(card.id.startsWith(MemoryFeed.PREFIX)) { "id is not an invitation's" }
    require(card.id in retained) { "id is not retained" }
    require(card.expiresAt != null) { "expiresAt is required" }
    require(card.packageName == MemoryFeed.PACKAGE) { "source.package must be ${MemoryFeed.PACKAGE}" }
    require(references(card).isNotEmpty()) { "state.decisions is empty" }
  }

  /** The decision versions the card was built from, and its group's when it covers several plans. */
  fun references(card: FeedCard): List<Pair<String, Long>> {
    val state = card.state
    val refs = state.getJSONArray("decisions")
    return List(refs.length()) { index ->
      val ref = refs.getJSONObject(index)
      ref.getString("decisionId") to ref.getLong("decisionRevision")
    } + if (state.has("groupRevision")) {
      listOf(state.getString("groupRevision").also { require(it.isNotBlank()) } to state.getLong("decisionCount"))
    } else emptyList()
  }
}
