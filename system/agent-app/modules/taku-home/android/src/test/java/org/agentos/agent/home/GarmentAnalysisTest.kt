package org.agentos.agent.home

import android.graphics.Rect
import org.agentos.agent.home.assistant.OutfitChoice
import org.agentos.agent.home.assistant.OutfitTarget
import org.agentos.agent.home.ui.assistant.GarmentDetector
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GarmentAnalysisTest {
  private val area = Rect(0, 40, 800, 800)

  @Test fun targetArrivesAfterClassificationAndCanDisambiguateTheSameFrame() {
    val analysis = GarmentDetector.Analysis(
      listOf(Rect(40, 110, 290, 580), Rect(340, 120, 700, 660)),
      listOf(ByteArray(1000).apply { this[834] = 85 }, ByteArray(1000).apply { this[474] = 95 }),
    )
    val any = analysis.select(800, 1000, area, OutfitTarget.Top)
    assertEquals(OutfitChoice.Required, any.choice)
    assertEquals(2, any.candidates.size)
    assertEquals(40, analysis.select(800, 1000, area, OutfitTarget.Suit).left)
    val sweater = analysis.select(800, 1000, area, OutfitTarget.Cardigan)
    assertEquals(OutfitChoice.Automatic, sweater.choice)
    assertEquals(340, sweater.left)
    assertEquals(OutfitChoice.Required, analysis.select(800, 1000, area, OutfitTarget.Shirt).choice)
  }

  @Test fun noEvidenceFallsBackToOriginalEditableRegion() {
    val selection = GarmentDetector.manual.select(800, 1000, area, OutfitTarget.Top)
    assertEquals(OutfitChoice.Required, selection.choice)
    assertEquals(area.top, selection.top)
    assertEquals(0, selection.candidates.size)
  }
}
