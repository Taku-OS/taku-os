package org.agentos.agent.home

import org.agentos.agent.home.assistant.OutfitTarget
import org.agentos.agent.home.ui.assistant.GarmentMatch
import org.junit.Assert.*
import org.junit.Test

class GarmentMatchTest {
  private fun scores(vararg labels: Pair<Int, Int>) = ByteArray(1000).also { row ->
    labels.forEach { (label, score) -> row[label] = score.toByte() }
  }
  private val suit = scores(834 to 76, 457 to 98, 906 to 23)
  private val trousers = scores(608 to 129, 610 to 5)
  private val sweater = scores(474 to 186)

  @Test fun singleMatchingGarmentWinsRegardlessOfOrderOrAccessories() {
    assertEquals(1, GarmentMatch.unique(OutfitTarget.Suit, listOf(trousers, suit, sweater)))
    assertEquals(0, GarmentMatch.unique(OutfitTarget.Top, listOf(suit, trousers)))
    assertEquals(1, GarmentMatch.unique(OutfitTarget.Cardigan, listOf(suit, sweater)))
  }

  @Test fun multiplePlausibleMatchesNeedUserInputEvenIfOneIsClearer() {
    assertNull(GarmentMatch.unique(OutfitTarget.Suit, listOf(suit, suit)))
    assertEquals(listOf(0, 2), GarmentMatch.possible(OutfitTarget.Suit, listOf(suit, trousers, suit)))
    assertNull(GarmentMatch.unique(OutfitTarget.Suit, listOf(scores(834 to 224), scores(834 to 32))))
    assertNull(GarmentMatch.unique(OutfitTarget.Top, listOf(suit, sweater)))
    assertNull(GarmentMatch.unique(OutfitTarget.Suit, listOf(suit, scores(834 to 19, 457 to 26))))
    assertEquals(0, GarmentMatch.unique(OutfitTarget.Suit, listOf(suit, scores(834 to 11, 608 to 158))))
  }

  @Test fun missingWrongOrWeakCategoriesCannotSelectAnotherItem() {
    for (row in listOf(trousers, sweater, scores(457 to 251), scores(834 to 16),
        scores(834 to 60, 474 to 56), scores(834 to 55, 608 to 140))) {
      assertNull(GarmentMatch.unique(OutfitTarget.Suit, listOf(row)))
    }
    assertNull(GarmentMatch.unique(OutfitTarget.Suit, emptyList()))
    assertNull(GarmentMatch.unique(OutfitTarget.Shirt, listOf(suit)))
  }
}
