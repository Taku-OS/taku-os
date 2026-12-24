package org.agentos.agent.home.ui.onboarding

import kotlin.math.abs

/** G10, dots.json scaled from 116 to 64 dp. The centre-to-centre pitch is exactly 5 dp. */
internal object StarGrid {
  const val duration = 1102
  data class Point(val x: Int, val y: Int, val delay: Int) {
    fun fraction(time: Float) = ((time - delay) / 850f).coerceIn(0f, 1f)
  }
  val points = buildList {
    val rows = intArrayOf(1, 1, 3, 3, 5, 9, 13, 9, 5, 3, 3, 1, 1)
    rows.forEachIndexed { row, width ->
      repeat(width) { col ->
        val dx = col - width / 2
        val dy = row - 6
        add(Point(32 + 5 * dx, 32 + 5 * dy, 42 * (abs(dx) + abs(dy))))
      }
    }
  }
}
