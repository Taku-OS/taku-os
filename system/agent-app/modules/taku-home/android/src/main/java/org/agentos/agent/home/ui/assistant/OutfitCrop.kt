package org.agentos.agent.home.ui.assistant

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** A source-pixel interval with an exclusive end, shared by both axes of the crop. */
internal data class OutfitSpan(val start: Int, val end: Int) {
  fun drag(anchor: Int, delta: Int, reach: Int, limit: Int, minimum: Int = 0): OutfitSpan {
    val radius = minOf(reach, (end - start) / 3)
    return when {
      anchor <= start + radius -> copy(start = (start + delta).coerceIn(minimum, end - MIN_EDGE))
      anchor >= end - radius -> copy(end = (end + delta).coerceIn(start + MIN_EDGE, limit))
      else -> {
        val shift = delta.coerceIn(minimum - start, limit - end)
        OutfitSpan(start + shift, end + shift)
      }
    }
  }

  companion object {
    const val MIN_EDGE = 128

    /**
     * Trim solid gallery mattes, never guess which person is the intended subject. Ignore the
     * thin system bars on the vertical axis. Ambiguous/oversized trims keep the wider selection.
     */
    fun suggest(length: Int, across: Int, vertical: Boolean, pixel: (Int, Int) -> Int): OutfitSpan {
      require(length >= MIN_EDGE)
      val inset = if (vertical) minOf(length / 25, (length - MIN_EDGE) / 2) else 0
      val step = maxOf(1, length / 400)
      // Gallery can put a dark-grey matte right against pure black Android system bars.
      fun channel(color: Int, shift: Int) = (color shr shift and 255).coerceAtLeast(24)
      fun edge(reverse: Boolean): Int {
        fun index(i: Int) = if (reverse) length - 1 - i else i
        val background = pixel(index(inset), across / 2)
        for (i in inset until length / 3 step step) {
          var different = 0
          for (j in 1..31) {
            val sample = pixel(index(i), across * j / 32)
            if (abs(channel(sample, 0) - channel(background, 0)) > 14 ||
              abs(channel(sample, 8) - channel(background, 8)) > 14 ||
              abs(channel(sample, 16) - channel(background, 16)) > 14) {
              if (++different >= 2) return maxOf(inset, i - step)
            }
          }
        }
        return inset
      }
      val start = edge(false)
      val end = length - edge(true)
      return if (end - start >= MIN_EDGE) OutfitSpan(start, end) else OutfitSpan(inset, length - inset)
    }
  }
}

/**
 * One transform for the frozen screenshot, candidate hit targets, and manual crop handles.
 * Keep a gallery photo in place when only its matte is under the island. If the island would
 * cover actual content (or after a rotation), contain the whole frame below it instead.
 */
internal class OutfitViewport(
  sourceWidth: Int, sourceHeight: Int,
  screenWidth: Int, screenHeight: Int,
  safeTop: Int, safeBottom: Int,
  content: OutfitSpan,
) {
  val left: Int
  val top: Int
  val width: Int
  val height: Int
  val sx: Float
  val sy: Float
  val selectable: OutfitSpan

  init {
    val natural = screenWidth.toFloat() / sourceWidth
    val centeredTop = (screenHeight - sourceHeight * natural) / 2f
    val inPlace = centeredTop + content.start * natural >= safeTop &&
      centeredTop + content.end * natural <= safeBottom
    val scale = if (inPlace) natural else minOf(natural, (safeBottom - safeTop).toFloat() / sourceHeight)
    width = (sourceWidth * scale).roundToInt().coerceAtLeast(1)
    height = (sourceHeight * scale).roundToInt().coerceAtLeast(1)
    left = (screenWidth - width) / 2
    top = if (inPlace) (screenHeight - height) / 2 else (safeTop + safeBottom - height) / 2
    sx = width.toFloat() / sourceWidth
    sy = height.toFloat() / sourceHeight
    selectable = OutfitSpan(
      ceil((safeTop - top) / sy).toInt().coerceIn(0, content.start),
      floor((safeBottom - top) / sy).toInt().coerceIn(content.end, sourceHeight),
    )
  }
}
