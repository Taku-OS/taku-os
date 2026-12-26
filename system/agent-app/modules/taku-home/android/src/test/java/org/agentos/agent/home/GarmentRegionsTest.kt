package org.agentos.agent.home

import org.agentos.agent.home.ui.assistant.GarmentRegion
import org.agentos.agent.home.ui.assistant.GarmentRegions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GarmentRegionsTest {
  @Test fun gradientBackdropKeepsBothSleevesAndDropsSmallAccessories() {
    val regions = find(200, 240) { x, y ->
      when {
        y < 2 || y >= 238 -> 0x111111 // leftover gallery matte
        x in 88..155 && y in 36..133 -> 0x20314a
        x in 64..179 && y in 46..70 -> 0x284266
        x in 113..130 && y in 36..82 -> 0xffffff // shirt inside the jacket
        x in 18..73 && y in 145..224 -> 0x363638 // another product
        x in 9..34 && y in 40..61 -> 0x191919
        else -> 0xfff4de - (y / 12) * 0x010101
      }
    }
    assertEquals(2, regions.size)
    assertCovers(regions[0], GarmentRegion(64, 36, 180, 134))
    assertCovers(regions[1], GarmentRegion(18, 145, 74, 225))
  }

  @Test fun twoSimilarTopsRemainSeparateAcrossThinBridges() {
    val regions = find(260, 140) { x, y ->
      val local = x % 130
      when {
        local in 32..93 && y in 16..117 -> 0xe8e8e8
        local in 14..111 && y in 24..47 -> 0xeeeeee
        x in 111..144 && y == 43 -> 0x989898
        else -> 0x151515
      }
    }
    assertEquals(2, regions.size)
    assertCovers(regions[0], GarmentRegion(14, 16, 112, 118))
    assertCovers(regions[1], GarmentRegion(144, 16, 242, 118))
  }

  @Test fun clippedItemStaysInBoundsOnDarkBackground() {
    val regions = find(120, 180) { x, y ->
      if (x >= 42 && y in 60..129) 0xf0eace else 0x131017
    }
    val region = regions.single()
    assertEquals(120, region.right)
    assertCovers(region, GarmentRegion(42, 60, 120, 130))
  }

  @Test fun noSuggestionsForFlatOrClutteredFramesAndUiBars() {
    assertTrue(find(128, 192) { _, _ -> 0xffffff }.isEmpty())
    assertTrue(find(128, 192) { _, y -> if (y in 6..22) 0x121212 else 0xffffff }.isEmpty())
    assertTrue(find(128, 192) { x, y -> if ((x + y) % 2 == 0) 0 else 0xffffff }.isEmpty())
    assertTrue(GarmentRegions.find(IntArray(4), 32, 32).isEmpty())
  }

  private fun find(width: Int, height: Int, color: (Int, Int) -> Int): List<GarmentRegion> {
    val pixels = IntArray(width * height) { color(it % width, it / width) or 0xff000000.toInt() }
    return GarmentRegions.find(pixels, width, height)
  }

  private fun assertCovers(actual: GarmentRegion, objectBounds: GarmentRegion) {
    assertTrue(actual.left in objectBounds.left - 5..objectBounds.left)
    assertTrue(actual.top in objectBounds.top - 5..objectBounds.top)
    assertTrue(actual.right in objectBounds.right..objectBounds.right + 5)
    assertTrue(actual.bottom in objectBounds.bottom..objectBounds.bottom + 5)
  }
}
