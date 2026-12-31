package org.agentos.agent.home.feed

import org.agentos.genui.GenUiPin
import org.json.JSONObject

/**
 * The pill TakuAssistant gave the cards it published itself before it knew [GenUiPin]: the first characters of
 * what the card is for, and a sun. A pin that anyone chose looks like that at most by chance, so the card is
 * also held against the rest of what only TakuAssistant wrote.
 */
internal object GeneratedPin {
  private const val LABEL_LENGTH = 24

  /** [card] with the pill it would be given today, or null when its pin was chosen for it. */
  fun renamed(card: FeedCard): FeedCard? {
    if (!generated(card)) return null
    // Where the label was cut, the summary is often the whole of it.
    val purpose = card.summary.takeIf { card.pin.label.length == LABEL_LENGTH && it.startsWith(card.pin.label) } ?: card.pin.label
    val json = JSONObject(card.json.toString()).put("pin", GenUiPin.of(asked = null, purpose = purpose, summary = card.summary))
    return FeedCard.parse(json, forcedSource = "agent", allowLegacyRead = true)
  }

  private fun generated(card: FeedCard): Boolean {
    val pin = card.pin
    return pin.icon == PinIcon.Pixel("sun") && pin.value == null && pin.detail == null && pin.trailing == null && pin.label.length <= LABEL_LENGTH &&
      card.app == "Taku" && card.actions.isEmpty() && card.rank == 1.5 + card.createdAt * 1e-14 &&
      card.json.getJSONObject("ui").optJSONObject("project")?.optString("presentationRef") == "feed:${card.id}"
  }
}
