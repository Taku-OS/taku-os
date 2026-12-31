package org.agentos.agent.home.ui

import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedDesign
import org.agentos.agent.shared.nsh.NshProject
import org.json.JSONObject

/**
 * The NSH project that draws the card's body; null on a card whose body the Agent has yet to design and
 * on one stored before bodies were NSH projects.
 * It is not a member of [FeedCard] because host checks compile the card model without `taku-shared`.
 */
internal val FeedCard.project: NshProject?
  get() {
    val ui = json.getJSONObject("ui")
    if (ui.optString("catalog") != FeedCard.NSH_CATALOG) return null
    val raw = ui.optJSONObject("project") ?: return null
    val project = NshProject.parse(raw)?.copy(publication = publication.orEmpty()) ?: return null
    if (raw.has("params")) return project
    return project.copy(paramsJson = (if (ui.has("brief")) FeedDesign.params(this) else ui.optJSONObject("state") ?: JSONObject()).toString())
  }
