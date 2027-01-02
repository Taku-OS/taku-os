package org.agentos.agent.bridge

import android.content.Context
import android.view.animation.PathInterpolator
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView

/**
 * A list row that shows how the list changed (src/chat/useListMotion.ts). Its new place, the scroll
 * offset a shorter list is pulled back to and the offset in [motion] reach the screen in one mount, so
 * the row is seen exactly where it was and sets off from there. React Native's native driver cannot do
 * that: its values travel in a queue of their own and may arrive a frame before the layout they go with.
 */
class RowMotionView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  /**
   * What the row does from now on: an id of the change, the offset it comes from (dp), whether it fades
   * in (1), out (-1) or is there (0), and how long it waits, moves and fades (ms). It fades out at once,
   * and in from halfway through the move of the others. The change after another takes over at once. Null
   * adds nothing to it.
   */
  var motion: List<Float>? = null
  private var played: List<Float>? = null
  private val ramp = FrameRamp(this)

  /** The rows of one mount set off in the same frame, one that is new in it included: hence not before it is attached. */
  fun update() {
    val next = motion ?: return
    if (next == played || !isAttachedToWindow) return
    played = next
    val (_, shift, fades, wait, move) = next
    val fade = next[5]
    val from = shift * resources.displayMetrics.density
    val appears = wait + move / 2
    val length = maxOf(wait + move, if (fades > 0f) appears + fade else if (fades < 0f) fade else 0f)
    fun show(ms: Float) {
      translationY = if (ms < wait) from else from * (1f - MOVE.getInterpolation(share(ms - wait, move)))
      alpha = if (fades > 0f) share(ms - appears, fade) else if (fades < 0f) 1f - share(ms, fade) else 1f
    }
    show(0f)
    if (length > 0f) ramp.start(length.toInt(), held = true) { show(it * length) } else ramp.cancel()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    update()
  }

  private fun share(ms: Float, of: Float) = if (of <= 0f) (if (ms >= 0f) 1f else 0f) else (ms / of).coerceIn(0f, 1f)

  private companion object {
    /** `chatMotion.drawerEase`. */
    val MOVE = PathInterpolator(0.22f, 1f, 0.36f, 1f)
  }
}
