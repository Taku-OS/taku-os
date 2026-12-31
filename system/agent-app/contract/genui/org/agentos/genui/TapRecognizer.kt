package org.agentos.genui

import android.view.MotionEvent
import kotlin.math.hypot

/**
 * Tells a completed tap from every other gesture: one finger that goes down and comes up again
 * without leaving [touchSlopPx]. A swipe, a second finger and a gesture taken over by another view
 * are not taps.
 */
class TapRecognizer(private val touchSlopPx: Int) {
  private var pressed = false
  private var downX = 0f
  private var downY = 0f

  /** True when [event] completes a tap. */
  fun onTouch(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        pressed = true
        downX = event.x
        downY = event.y
      }
      MotionEvent.ACTION_MOVE -> if (leftSlop(event)) pressed = false
      MotionEvent.ACTION_UP -> {
        val tapped = pressed && !leftSlop(event)
        pressed = false
        return tapped
      }
      else -> pressed = false
    }
    return false
  }

  fun reset() {
    pressed = false
  }

  // Moves are batched: a quick swipe out and back may only show in the event's history.
  private fun leftSlop(event: MotionEvent): Boolean =
    away(event.x, event.y) || (0 until event.historySize).any { away(event.getHistoricalX(it), event.getHistoricalY(it)) }

  private fun away(x: Float, y: Float) = hypot(x - downX, y - downY) > touchSlopPx
}
