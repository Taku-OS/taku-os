package org.agentos.agent.bridge

import android.content.Context
import android.graphics.Canvas
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import org.agentos.design.glass.GlassOptics
import org.agentos.design.glass.LiquidGlass
import org.agentos.design.glass.WindowBackdrop

/**
 * The design system's liquid glass for React Native (`GlassSurface` in src/design-system/Glass.tsx):
 * a leaf view, placed first inside the surface and filling it, that draws what is behind the surface
 * frosted, bent at the edge and lit, under the surface fill and rim, with smoothed corners. The
 * renderer is the design system's shared [LiquidGlass] (system/design-system/android/glass), so the
 * app and the Kotlin components draw the same glass.
 */
class TakuGlassView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  val glass = LiquidGlass(this)

  init { setWillNotDraw(false) }

  /** [frost σ dp, refraction, depth dp, dispersion, light angle °, light intensity], from the glass tokens. */
  fun optics(values: List<Float>) {
    if (values.size == 6) glass.optics = GlassOptics(values[0], values[1], values[2], values[3], values[4], values[5])
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    glass.setBounds(0, 0, w, h)
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    glass.draw(canvas)
  }
}

/**
 * Frosts everything behind the window this view is in (σ [sigma] dp) while it is attached: the scrim
 * of a React Native `Modal`, whose own window cannot read the app behind it.
 */
class TakuWindowBlurView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  var sigma = 0f
    set(value) { field = value; apply() }

  private fun apply() {
    if (isAttachedToWindow) WindowBackdrop.behind(this, sigma * resources.displayMetrics.density)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    apply()
  }

  override fun onDetachedFromWindow() {
    WindowBackdrop.behind(this, 0f)
    super.onDetachedFromWindow()
  }
}
