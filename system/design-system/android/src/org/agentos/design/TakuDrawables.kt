package org.agentos.design

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.method.ReplacementTransformationMethod
import android.view.TouchDelegate
import android.view.View
import android.widget.ImageView

/** Tinted design-system glyphs. The drawables ship in the library's res/drawable as white vectors. */
object TakuIcons {
    /** [icon] tinted [color], sized [sizeDp]; null when the resource is not packaged. */
    @JvmStatic
    fun drawable(context: Context, icon: TakuIcon, color: Int, sizeDp: Float): Drawable? {
        @Suppress("DiscouragedApi")
        val id = context.resources.getIdentifier(icon.resource, "drawable", context.packageName)
        if (id == 0) return null
        val drawable = context.getDrawable(id)?.mutate() ?: return null
        drawable.setTint(color)
        val size = TakuTheme.dpInt(context, sizeDp)
        drawable.setBounds(0, 0, size, size)
        return drawable
    }

    /** Shows [icon] in [view] at [sizeDp] in [color]. */
    @JvmStatic
    fun apply(view: ImageView, icon: TakuIcon, color: Int, sizeDp: Float) {
        view.setImageDrawable(drawable(view.context, icon, color, sizeDp))
        view.scaleType = ImageView.ScaleType.CENTER
    }
}

/** Drawables shared by the components. */
object TakuShapes {
    /** A rounded fill; [radiusDp] of [TakuRadius.FULL] makes a pill or circle. */
    @JvmStatic
    @JvmOverloads
    fun fill(context: Context, color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = TakuTheme.dp(context, minOf(radiusDp, 4096f))
            if (strokeDp > 0f) setStroke(TakuTheme.dpInt(context, strokeDp), strokeColor)
        }
}

/**
 * Figma's Glass as a drawable: a translucent [surface] fill, a 1dp rim inside the edge and a brighter
 * rim toward the top-left for the -45 degree light. Backdrop blur is not part of a drawable: windows
 * get it from [TakuWindows.glass]; in-window glass keeps the fill and rim. Refraction, depth and
 * dispersion are not reproduced.
 */
class TakuGlassDrawable(
    private val context: Context,
    surface: Int,
    private val colors: TakuColors,
    private val radiusDp: Float,
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = surface }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bounds = RectF()

    override fun onBoundsChange(bounds: Rect) {
        val width = TakuTheme.dp(context, TakuGlass.RIM_WIDTH)
        rim.strokeWidth = width
        rim.shader = LinearGradient(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(),
            intArrayOf(colors.glassHighlight, colors.glassRim, colors.glassRim), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        val radius = minOf(TakuTheme.dp(context, minOf(radiusDp, 4096f)), minOf(getBounds().width(), getBounds().height()) / 2f)
        bounds.set(getBounds())
        canvas.drawRoundRect(bounds, radius, radius, fill)
        val inset = rim.strokeWidth / 2
        bounds.inset(inset, inset)
        canvas.drawRoundRect(bounds, radius - inset, radius - inset, rim)
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        rim.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        rim.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Small view helpers the components share. */
object TakuViews {
    /**
     * Extends [view]'s touch area to the 48dp target without changing its size. Call after it is
     * attached; the parent delegates touches in the enlarged rectangle to it.
     */
    @JvmStatic
    fun expandTouchTarget(view: View) {
        val parent = view.parent as? View ?: return
        parent.post {
            val rect = Rect()
            view.getHitRect(rect)
            val target = TakuTheme.dpInt(view.context, TakuSize.TOUCH_TARGET)
            val dx = maxOf(0, (target - rect.width()) / 2)
            val dy = maxOf(0, (target - rect.height()) / 2)
            rect.inset(-dx, -dy)
            parent.touchDelegate = TouchDelegate(rect, view)
        }
    }

    /** Pressed and disabled feedback as whole-control opacity (0.8 and the given disabled value). */
    @JvmStatic
    @JvmOverloads
    fun stateAlpha(view: View, disabledAlpha: Float = TakuOpacity.DISABLED, pressedAlpha: Float = TakuOpacity.PRESSED) {
        view.alpha = when {
            !view.isEnabled -> disabledAlpha
            view.isPressed -> pressedAlpha
            else -> 1f
        }
    }
}

/** Title case for the Hanken titles (Figma textCase TITLE): every word starts with a capital. */
internal object TitleCase : ReplacementTransformationMethod() {
    override fun getOriginal(): CharArray = CharArray(0)
    override fun getReplacement(): CharArray = CharArray(0)

    override fun getTransformation(source: CharSequence, view: View): CharSequence {
        val out = StringBuilder(source.length)
        var start = true
        for (char in source) {
            out.append(if (start && char.isLetter()) char.titlecaseChar() else char)
            start = char.isWhitespace()
        }
        return out
    }
}
