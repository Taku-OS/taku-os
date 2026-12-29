package org.agentos.agent.home

import org.agentos.agent.home.ui.assistant.OutfitSpan
import org.agentos.agent.home.ui.assistant.OutfitViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutfitCropTest {
  @Test fun galleryBarsAreTrimmedWithoutLosingThePicture() {
    val span = OutfitSpan.suggest(1600, 900, true) { row, col ->
      when {
        row in 340 until 1250 -> 0xff66aa
        col in 260..290 -> 0xffffff // sparse chrome
        row in 90 until 1510 -> 0x1a1a1a
        else -> 0
      }
    }
    assertTrue(span.start in 332..340)
    assertTrue(span.end in 1250..1258)
  }

  @Test fun avoidArbitraryCutsOnUniformScreensOrSmallReferences() {
    assertEquals(OutfitSpan(0, 720), OutfitSpan.suggest(720, 1200, false) { _, _ -> 0xffffff })
    assertEquals(OutfitSpan(0, 128), OutfitSpan.suggest(128, 128, true) { _, _ -> 0 })
    assertEquals(OutfitSpan(48, 1152), OutfitSpan.suggest(1200, 720, true) { _, x -> x * 256 })
  }

  @Test fun draggingCornersKeepsTheOppositeCornerAndMinimumSize() {
    val span = OutfitSpan(180, 720)
    assertEquals(OutfitSpan(0, 720), span.drag(182, -500, 20, 900))
    assertEquals(OutfitSpan(592, 720), span.drag(180, 900, 20, 900))
    assertEquals(OutfitSpan(180, 308), span.drag(716, -900, 20, 900))
    assertEquals(OutfitSpan(180, 900), span.drag(720, 500, 20, 900))
  }

  @Test fun draggingCenterMovesSelectionInsideOriginalFrame() {
    val span = OutfitSpan(180, 720)
    assertEquals(OutfitSpan(360, 900), span.drag(400, 700, 20, 900))
    assertEquals(OutfitSpan(0, 540), span.drag(400, -700, 20, 900))
  }

  @Test fun galleryPhotoAndMarkerStayAtTheOriginalScreenPosition() {
    // Half-sized JPEG. The top island and navigation bar cover only the black matte.
    val view = OutfitViewport(412, 920, 824, 1840, 352, 1760, OutfitSpan(203, 717))
    assertEquals(0, view.left)
    assertEquals(0, view.top)
    assertEquals(824, view.width)
    assertEquals(1840, view.height)
    assertEquals(176f, view.left + 88 * view.sx, .01f)
    assertEquals(816f, view.top + 408 * view.sy, .01f)
    assertEquals(OutfitSpan(176, 880), view.selectable)
  }

  @Test fun edgeToEdgePhotoAndRotatedScreenKeepEveryCornerReachable() {
    for ((width, height) in listOf(412 to 920, 920 to 412, 960 to 1080)) {
      val view = OutfitViewport(720, 1600, width, height, 176, height - 48, OutfitSpan(0, 1600))
      assertTrue(view.left >= 0 && view.left + view.width <= width)
      assertTrue(view.top >= 176 && view.top + view.height <= height - 48)
      assertEquals(view.sx, view.sy, .002f)
      assertEquals(OutfitSpan(0, 1600), view.selectable)
    }
  }

  @Test fun dragNeverPlacesAHandleUnderThePanelOrNavigationBar() {
    val span = OutfitSpan(203, 717)
    assertEquals(OutfitSpan(176, 717), span.drag(204, -700, 24, 880, 176))
    assertEquals(OutfitSpan(176, 690), span.drag(400, -700, 24, 880, 176))
    assertEquals(OutfitSpan(366, 880), span.drag(400, 700, 24, 880, 176))
  }
}
