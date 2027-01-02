package org.agentos.design

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import org.agentos.design.glass.GlassOptics
import org.agentos.design.glass.LiquidGlass
import org.agentos.design.glass.SmoothCorners

/** Figma's glass presets, with their frost, refraction, depth, dispersion and light from the tokens. */
enum class TakuGlassPreset(frost: Float, refraction: Float, depth: Float, dispersion: Float) {
    /** Clear refractive surfaces: no frost, full refraction. */
    CLEAR(TakuGlass.BLUR_CLEAR, TakuGlass.REFRACTION_CLEAR, TakuGlass.DEPTH_CLEAR, TakuGlass.DISPERSION_CLEAR),
    /** Headers, reply previews, contextual controls and glass dialogs. */
    LIGHT(TakuGlass.BLUR_LIGHT, TakuGlass.REFRACTION_LIGHT, TakuGlass.DEPTH_LIGHT, TakuGlass.DISPERSION_LIGHT),
    /** Dynamic Island, voice controls, action sheets and floating controls. */
    SOFT(TakuGlass.BLUR_SOFT, TakuGlass.REFRACTION_SOFT, TakuGlass.DEPTH_SOFT, TakuGlass.DISPERSION_SOFT),
    /** Task cards, composer, plugin picker and search. */
    COMPACT_SURFACES(TakuGlass.BLUR_COMPACT_SURFACES, TakuGlass.REFRACTION_COMPACT_SURFACES,
        TakuGlass.DEPTH_COMPACT_SURFACES, TakuGlass.DISPERSION_COMPACT_SURFACES),
    /** Attachment and popup menus over conversation content. */
    POPUP_MENU(TakuGlass.BLUR_POPUP_MENU, TakuGlass.REFRACTION_POPUP_MENU, TakuGlass.DEPTH_POPUP_MENU, TakuGlass.DISPERSION_POPUP_MENU);

    @JvmField val optics = GlassOptics(frost, refraction, depth, dispersion, TakuGlass.LIGHT_ANGLE, TakuGlass.LIGHT_INTENSITY)

    /** The frost as a CSS radius (σ) in dp, for window backdrops. */
    val frost: Float get() = optics.frost
}

/** Color helpers for stacked translucent fills and for colors between two states. */
object TakuColor {
    private val between = android.animation.ArgbEvaluator()

    /** The color [fraction] of the way from [from] to [to]. */
    internal fun blend(from: Int, to: Int, fraction: Float): Int = between.evaluate(fraction, from, to) as Int

    /** [top] drawn over [bottom] (source-over), as one ARGB color. */
    @JvmStatic
    fun over(top: Int, bottom: Int): Int {
        val ta = (top ushr 24) / 255f
        val ba = (bottom ushr 24) / 255f
        val a = ta + ba * (1f - ta)
        if (a <= 0f) return 0
        fun channel(shift: Int) = (((top shr shift and 0xFF) * ta + (bottom shr shift and 0xFF) * ba * (1f - ta)) / a).toInt().coerceIn(0, 255)
        return ((a * 255f + 0.5f).toInt() shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}

/** Drawables shared by the components. */
object TakuShapes {
    /**
     * A rounded fill with Figma's corner smoothing; [radiusDp] of [TakuRadius.FULL] makes a pill or
     * circle. The drawable's outline is the same smoothed shape, for clipping and shadows.
     */
    @JvmStatic
    @JvmOverloads
    fun fill(context: Context, color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f): TakuShapeDrawable =
        TakuShapeDrawable(context, color, radiusDp, strokeColor, strokeDp)
}

/** A filled (and optionally stroked) rounded rectangle with smoothed corners. */
class TakuShapeDrawable(
    private val context: Context,
    color: Int,
    private val radiusDp: Float,
    strokeColor: Int = 0,
    private val strokeDp: Float = 0f,
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; this.color = strokeColor }
    private val path = Path()
    private val strokePath = Path()
    private val rect = RectF()

    /** The fill color (ARGB). */
    var color: Int
        get() = fill.color
        set(value) { fill.color = value; invalidateSelf() }

    override fun onBoundsChange(bounds: Rect) {
        rect.set(bounds)
        val radius = minOf(TakuTheme.dp(context, minOf(radiusDp, 4096f)), minOf(rect.width(), rect.height()) / 2f)
        SmoothCorners.path(path, rect, radius, TakuShape.CORNER_SMOOTHING)
        val width = TakuTheme.dp(context, strokeDp)
        stroke.strokeWidth = width
        rect.inset(width / 2f, width / 2f)
        SmoothCorners.path(strokePath, rect, maxOf(radius - width / 2f, 0f), TakuShape.CORNER_SMOOTHING)
    }

    override fun draw(canvas: Canvas) {
        if (fill.alpha > 0) canvas.drawPath(path, fill)
        if (strokeDp > 0f && stroke.alpha > 0) canvas.drawPath(strokePath, stroke)
    }

    override fun getOutline(outline: Outline) {
        if (!path.isEmpty) outline.setPath(path)
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        stroke.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        stroke.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Liquid glass as [host]'s background: what is behind [host] is frosted, bent at the edge and lit
 * per [preset], under [surface] (pass stacked fills through [TakuColor.over]) and the glass rim, with
 * smoothed corners. Real backdrop only reaches the host's own window; glass in a dialog, sheet or
 * popup window also needs [TakuWindows.glass]. See [LiquidGlass].
 */
class TakuGlassDrawable(
    private val host: View,
    preset: TakuGlassPreset,
    surface: Int,
    colors: TakuColors,
    radiusDp: Float,
) : Drawable() {
    private var layerAlpha = 255
    @JvmField val glass = LiquidGlass(host) { usedBy(host) }.apply {
        optics = preset.optics
        radius = radiusDp
        smoothing = TakuShape.CORNER_SMOOTHING
        this.surface = surface
        rim = colors.glassRim
        highlight = colors.glassHighlight
        rimWidth = TakuGlass.RIM_WIDTH
    }

    private fun usedBy(view: View): Boolean {
        val background = view.background
        if (background === this) return true
        val layers = background as? LayerDrawable ?: return false
        return (0 until layers.numberOfLayers).any { layers.getDrawable(it) === this }
    }

    override fun onBoundsChange(bounds: Rect) = glass.setBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)

    override fun draw(canvas: Canvas) {
        if (layerAlpha == 255) return glass.draw(canvas)
        val save = canvas.saveLayerAlpha(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), layerAlpha)
        glass.draw(canvas)
        canvas.restoreToCount(save)
    }

    override fun getOutline(outline: Outline) = glass.getOutline(outline)

    override fun setAlpha(alpha: Int) {
        layerAlpha = alpha
        invalidateSelf()
    }

    /** Glass is not tinted; color filters are ignored. */
    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * A container drawn as liquid glass (see [TakuGlassDrawable]); its children are clipped to the
 * smoothed outline. Set [preset], [surface] and [radiusDp], or use the defaults: Glass/Soft over
 * the glass fill, radius 24.
 */
class TakuGlassView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    var preset = TakuGlassPreset.SOFT
        set(value) { field = value; restyle() }
    /** The fill over the bent backdrop; 0 for the glass fill. */
    var surface = 0
        set(value) { field = value; restyle() }
    var radiusDp = TakuRadius.CARDS_AND_MENUS
        set(value) { field = value; restyle() }

    init {
        clipToOutline = true
        outlineProvider = ViewOutlineProvider.BACKGROUND
        restyle()
    }

    private fun restyle() {
        val colors = TakuTheme.colors(this)
        background = TakuGlassDrawable(this, preset, if (surface != 0) surface else colors.glassSurface, colors, radiusDp)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        restyle()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) {
        super.onConfigurationChanged(newConfig)
        restyle()
    }
}
