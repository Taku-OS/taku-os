package org.agentos.agent.bridge

import android.view.View
import android.view.animation.AnimationUtils

/**
 * Draws a change on [view] frame by frame. Not an animator: with the system's animations off that one
 * jumps to its end, also where the app still fades.
 */
internal class FrameRamp(private val view: View) {
  private var step: Runnable? = null

  /**
   * Calls [draw] with the share of [ms] gone, up to 1, on every frame. The time runs from this frame, as
   * that of React Native's native animations does; with [held] it runs from the next one, so that a slow
   * first frame costs waiting and not a part of the way.
   */
  fun start(ms: Int, held: Boolean = false, draw: (Float) -> Unit) {
    cancel()
    var from = if (held) null else AnimationUtils.currentAnimationTimeMillis()
    step = object : Runnable {
      override fun run() {
        val now = AnimationUtils.currentAnimationTimeMillis()
        val done = ((now - (from ?: now.also { from = it })) / ms.toFloat()).coerceAtMost(1f)
        if (done < 1f) view.postOnAnimation(this) else step = null
        draw(done)
      }
    }.also(view::postOnAnimation)
  }

  fun cancel() {
    step?.let(view::removeCallbacks)
    step = null
  }
}
