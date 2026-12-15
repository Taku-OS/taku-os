package com.android.systemui.taku.lockscreen

import android.animation.ValueAnimator
import android.content.Context
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Choreographer
import android.view.RoundedCorner
import android.view.View

// Ported from Taku Home: system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/
// home/ui/effects/WorkingGlowView.kt (WorkingGlowView). The frame loop, the reduced-motion rule and
// the drawing are unchanged. Home shows it in its own overlay window (ui/assistant/WorkingGlowOverlay.kt)
// and removes the window once faded; here it is a child of the keyguard root (TakuEdgeGlowSection)
// that turns GONE once faded, so the window's alpha is 1.

/**
 * The screen-edge glow on the lock screen. Never takes input and is not announced by accessibility:
 * the AI run it stands for is announced by its card.
 */
internal class TakuEdgeGlowView(
  context: Context,
  private val clock: TakuEdgeGlowClock = TakuEdgeGlowClock(),
  private val windowAlpha: Float = 1f,
  private val onHidden: (TakuEdgeGlowView) -> Unit = {},
) : View(context), Choreographer.FrameCallback {
  private val glow = TakuEdgeGlowShader()
  private val paint = Paint()
  private var previousFrame = 0L
  private var scheduled = false
  private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
    override fun onChange(selfChange: Boolean) { invalidate(); schedule() }
  }

  init {
    isClickable = false
    isFocusable = false
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
  }

  /** Asked for: the glow fades in, or out when false. */
  val working: Boolean get() = clock.working

  /** The fade's current strength, 0 (nothing drawn) to 1. */
  val level: Float get() = clock.level

  fun setWorking(on: Boolean) {
    clock.working = on
    schedule()
  }

  private fun schedule() {
    if (scheduled || !isAttachedToWindow || windowVisibility != VISIBLE || !clock.visible) return
    scheduled = true
    Choreographer.getInstance().postFrameCallback(this)
  }

  private fun stop() {
    Choreographer.getInstance().removeFrameCallback(this)
    scheduled = false
    previousFrame = 0L
  }

  override fun doFrame(frameTimeNanos: Long) {
    scheduled = false
    val dt = if (previousFrame == 0L) 0f else (frameTimeNanos - previousFrame) / 1_000_000f
    previousFrame = frameTimeNanos
    clock.advance(dt)
    invalidate()
    if (!clock.visible) { previousFrame = 0L; onHidden(this); return }
    // Reduced motion retains the static designer light; no continuous redraw at full strength.
    if (ValueAnimator.areAnimatorsEnabled() || clock.progress < 1f || !clock.working) schedule()
    else previousFrame = 0L
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
    schedule()
  }

  override fun onDetachedFromWindow() {
    stop()
    context.contentResolver.unregisterContentObserver(observer)
    super.onDetachedFromWindow()
  }

  override fun onWindowVisibilityChanged(visibility: Int) {
    super.onWindowVisibilityChanged(visibility)
    if (visibility == VISIBLE) schedule() else stop()
  }

  override fun onDraw(canvas: Canvas) {
    if (clock.level <= .0005f || width == 0 || height == 0) return
    val density = resources.displayMetrics.density
    val radius = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() ?: (48f * density)
    glow.update(width.toFloat(), height.toFloat(), radius, density, clock.timeSeconds, clock.level,
      still = !ValueAnimator.areAnimatorsEnabled(), windowAlpha = windowAlpha)
    paint.shader = glow.shader
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
  }
}
