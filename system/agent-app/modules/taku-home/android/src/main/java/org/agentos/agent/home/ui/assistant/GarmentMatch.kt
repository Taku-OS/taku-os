package org.agentos.agent.home.ui.assistant

import org.agentos.agent.home.assistant.OutfitTarget

/** ImageNet indices from the pinned Lite0 labels_without_background.txt (zero based).
 * Score only upper-body garments supported by the Outfit renderer. A trouser, shoe or tie
 * cannot win based on its position, size, or a high generic classification score.
 */
internal object GarmentMatch {
  private const val BOW_TIE = 457
  private const val WINDSOR_TIE = 906
  private const val CARDIGAN = 474 // 264 is the dog breed
  private const val FUR_COAT = 568
  private const val JERSEY = 610
  private const val SUIT = 834
  private const val SWEATSHIRT = 841
  private const val TRENCH_COAT = 869

  private const val AUTO_SCORE = 48
  private const val POSSIBLE_SCORE = 20
  private const val WEAK_SCORE = 10

  private val tops = listOf(SUIT, CARDIGAN, FUR_COAT, JERSEY, SWEATSHIRT, TRENCH_COAT)
  private val jackets = listOf(SUIT, FUR_COAT, TRENCH_COAT)

  private fun categories(target: OutfitTarget) = when (target) {
    OutfitTarget.Top -> tops
    OutfitTarget.Jacket -> jackets
    OutfitTarget.Suit -> listOf(SUIT)
    OutfitTarget.Shirt -> listOf(JERSEY)
    OutfitTarget.Sweatshirt -> listOf(SWEATSHIRT)
    OutfitTarget.Cardigan -> listOf(CARDIGAN)
  }

  // Keep weaker alternatives in the ambiguity check. A clearer photo of one jacket doesn't
  // tell us which of two jackets the user meant. Scores are uint8 probabilities in 1/256 units.
  private fun ByteArray.score(label: Int) = this[label].toInt() and 255

  fun possible(target: OutfitTarget, scores: List<ByteArray>): List<Int> {
    val allowed = categories(target)
    return scores.indices.filter { index ->
      val row = scores[index]
      val score = allowed.maxOf { row.score(it) }
      // Retain a weak match when no other class explains that region much better.
      score >= POSSIBLE_SCORE || (score >= WEAK_SCORE && row.indices.none { row.score(it) > score * 2 })
    }
  }

  fun unique(target: OutfitTarget, scores: List<ByteArray>): Int? {
    val index = possible(target, scores).singleOrNull() ?: return null
    val allowed = categories(target)
    val row = scores[index]
    val best = allowed.maxBy { row.score(it) }
    val score = row.score(best)
    if (score < AUTO_SCORE || tops.any { it !in allowed && row.score(it) * 2 >= score }) return null
    // Formalwear frequently scores as both a suit and its neckwear. Require actual suit
    // evidence even in that case. Other objects must never outrank a selected garment.
    if (row.indices.any { row.score(it) > score && !(best == SUIT && (it == BOW_TIE || it == WINDSOR_TIE)) }) return null
    return index
  }
}
