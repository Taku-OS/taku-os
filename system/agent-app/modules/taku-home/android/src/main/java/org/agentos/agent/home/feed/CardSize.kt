package org.agentos.agent.home.feed

import org.json.JSONObject

/**
 * The sizes a web card can take: a share of the Feed's six columns (380dp wide, 16dp between cards) and the room its
 * document gets inside the card's 12dp padding. A large card is as tall as its content; the tiles are square.
 */
enum class CardSize(val span: CardSpan, val width: Int) {
  LARGE(CardSpan.FULL, 380), MEDIUM(CardSpan.HALF, 182), SMALL(CardSpan.THIRD, 116);

  val wire = name.lowercase()
  val square get() = this != LARGE

  companion object {
    const val PADDING = 12
    /** The source line under a tile's document. */
    const val SOURCE_LINE = 24
    /** The one system action a medium tile may carry, with its 8dp gap. */
    const val ACTION = 48

    /** A document says its size. One written before sizes existed takes a whole row, like a large card, on the page it was made for. */
    fun of(doc: JSONObject): CardSize = entries.firstOrNull { it.wire == doc.optString("size") } ?: LARGE
  }
}
