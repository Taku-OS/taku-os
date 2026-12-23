package org.agentos.agent.home.ui.assistant

/** Bounds in the sampled image, with exclusive right and bottom edges. */
internal data class GarmentRegion(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Propose foreground crops on plain backdrops. The classifier decides what each crop contains. */
internal object GarmentRegions {
  fun find(pixels: IntArray, width: Int, height: Int): List<GarmentRegion> {
    if (minOf(width, height) < 16 || width.toLong() * height != pixels.size.toLong()) return emptyList()
    val mask = foreground(pixels, width, height) ?: return emptyList()

    // Erode one pixel to break thin shadow bridges and isolated specks. Excluding the outer
    // border also lets the flood fill check all four neighbours without wrapping between rows.
    val remaining = BooleanArray(pixels.size)
    for (y in 1 until height - 1) {
      for (i in y * width + 1 until (y + 1) * width - 1) {
        remaining[i] = mask[i] && mask[i - 1] && mask[i + 1] && mask[i - width] && mask[i + width]
      }
    }

    val regions = mutableListOf<Pair<Int, GarmentRegion>>()
    val queue = IntArray(pixels.size)
    for (start in remaining.indices) {
      if (!remaining[start]) continue
      var count = 0
      var head = 0
      fun enqueue(i: Int) {
        if (remaining[i]) {
          remaining[i] = false
          queue[count++] = i
        }
      }
      var left = width
      var right = 0
      var top = height
      var bottom = 0
      enqueue(start)
      while (head < count) {
        val i = queue[head++]
        val x = i % width
        val y = i / width
        left = minOf(left, x)
        right = maxOf(right, x + 1)
        top = minOf(top, y)
        bottom = maxOf(bottom, y + 1)
        enqueue(i - 1)
        enqueue(i + 1)
        enqueue(i - width)
        enqueue(i + width)
      }
      val w = right - left
      val h = bottom - top
      // Ignore small accessories, UI bars and sparse outlines.
      if (count < pixels.size / 24 || count < w * h / 5 || maxOf(w, h) > 4 * minOf(w, h)) continue
      val pad = 1 + maxOf(w, h) / 32
      val region = GarmentRegion(
        maxOf(0, left - pad), maxOf(0, top - pad),
        minOf(width, right + pad), minOf(height, bottom + pad),
      )
      regions += count to region
    }
    return regions.sortedByDescending { it.first }.map { it.second }
  }

  private fun foreground(pixels: IntArray, width: Int, height: Int): BooleanArray? {
    // Sample slightly in from the border to avoid thin remnants of the viewer's matte.
    val inset = maxOf(1, minOf(width, height) / 40)
    val border = IntArray(2 * (width + height))
    for (x in 0 until width) {
      border[2 * x] = pixels[inset * width + x]
      border[2 * x + 1] = pixels[(height - inset - 1) * width + x]
    }
    for (y in 0 until height) {
      border[2 * (width + y)] = pixels[y * width + inset]
      border[2 * (width + y) + 1] = pixels[(y + 1) * width - inset - 1]
    }
    fun median(shift: Int) = IntArray(border.size) { border[it] shr shift and 255 }
      .apply { sort() }[border.size / 2]
    val red = median(16)
    val green = median(8)
    val blue = median(0)
    // Count both brightness and colour changes. White fabric can have almost the
    // same brightness as a cream backdrop while its red-blue balance is different.
    fun difference(color: Int): Int {
      val r = (color shr 16 and 255) - red
      val g = (color shr 8 and 255) - green
      val b = (color and 255) - blue
      return maxOf(0, maxOf(r, g, b)) - minOf(0, minOf(r, g, b))
    }
    val spread = IntArray(border.size) { difference(border[it]) }.apply { sort() }
    // A busy border gives no reliable background. Otherwise tolerate gradual shading.
    if (spread[border.size / 2] > 48) return null
    val threshold = (spread[border.size * 3 / 4] * 2 + 14).coerceIn(28, 76)
    return BooleanArray(pixels.size) { difference(pixels[it]) > threshold }
  }
}
