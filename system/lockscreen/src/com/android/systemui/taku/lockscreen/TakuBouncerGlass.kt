package com.android.systemui.taku.lockscreen

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/**
 * Liquid-glass controls for the unlock screen (bouncer): each shape shows the Taku wallpaper behind it
 * through a lens (blurred, magnified toward the rim, with a little colour dispersion), under a faint
 * white fill and a light rim. The wallpaper comes from the bouncer's own background
 * ([TakuLockscreenBackgroundDrawable.backdrop]), so the glass refracts exactly what the user sees.
 *
 * Without a static wallpaper (a live one) or off the hardware renderer, a shape is the fill and the rim
 * only, which stays legible over the dark overlay.
 */
class TakuGlass(private val backdrop: () -> Backdrop?) {
    /** The recorded page and the view it is drawn in, for positioning the lens. */
    class Backdrop(val page: RenderNode, val host: View)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val lenses = HashMap<Int, Lens>()
    private val hostAt = IntArray(2)
    private val backdropAt = IntArray(2)

    private class Lens(val node: RenderNode, var width: Int = 0, var height: Int = 0)

    /**
     * Draws one glass shape at [rect] (in [view]'s coordinates, which [canvas] uses): a circle when
     * [corner] is null, else a rounded rectangle. [slot] keeps one lens per shape of a drawable.
     */
    fun draw(canvas: Canvas, view: View, rect: RectF, corner: Float?, pressed: Boolean, slot: Int = 0) {
        if (rect.isEmpty) return
        path.rewind()
        if (corner == null) path.addCircle(rect.centerX(), rect.centerY(), minOf(rect.width(), rect.height()) / 2f, Path.Direction.CW)
        else path.addRoundRect(rect, corner, corner, Path.Direction.CW)
        val density = view.resources.displayMetrics.density
        val source = backdrop()
        if (source != null && canvas.isHardwareAccelerated) {
            // The node reaches past the shape: the rim refracts content from just outside it.
            val radius = minOf(rect.width(), rect.height()) / 2f
            val pad = (radius * (REACH - 1f) + BLUR_DP * density * 2f).toInt() + 1
            val w = rect.width().toInt().coerceAtLeast(1) + 2 * pad
            val h = rect.height().toInt().coerceAtLeast(1) + 2 * pad
            val lens = lenses.getOrPut(slot) { Lens(RenderNode("TakuGlass$slot")) }
            if (lens.width != w || lens.height != h) {
                lens.width = w
                lens.height = h
                lens.node.setPosition(0, 0, w, h)
                lens.node.setRenderEffect(effect(w, h, radius, circle = corner == null, blur = BLUR_DP * density))
            }
            // Where this shape sits over the backdrop, wherever the bouncer has moved it.
            view.getLocationInWindow(hostAt)
            source.host.getLocationInWindow(backdropAt)
            val x = hostAt[0] - backdropAt[0] + rect.left - pad
            val y = hostAt[1] - backdropAt[1] + rect.top - pad
            lens.node.beginRecording(w, h).also { recording ->
                recording.translate(-x, -y)
                recording.drawRenderNode(source.page)
            }
            lens.node.endRecording()
            canvas.save()
            canvas.clipPath(path)
            canvas.translate(rect.left - pad, rect.top - pad)
            canvas.drawRenderNode(lens.node)
            canvas.restore()
        }
        fill.color = if (pressed) PRESSED_FILL else FILL
        canvas.drawPath(path, fill)
        rim.strokeWidth = RIM_DP * density
        rim.shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom, RIM_LIGHT, RIM_DARK, Shader.TileMode.CLAMP)
        canvas.drawPath(path, rim)
    }

    /**
     * Blur first, then the lens (createChainEffect applies the inner effect first). A circle (key, pattern
     * dot) is a convex lens; a rounded rectangle (password field) is frosted only, since a radial lens
     * would bend a wide field unevenly.
     */
    private fun effect(width: Int, height: Int, radius: Float, circle: Boolean, blur: Float): RenderEffect {
        val lens = RuntimeShader(LENS).apply {
            setFloatUniform("size", width.toFloat(), height.toFloat())
            setFloatUniform("radius", radius)
            setFloatUniform("zoom", if (circle) ZOOM else 1f)
            setFloatUniform("reach", if (circle) REACH else 1f)
            setFloatUniform("rim", RIM_BAND)
            setFloatUniform("dispersion", if (circle) LENS_DISPERSION else 0f)
        }
        return RenderEffect.createChainEffect(
            RenderEffect.createRuntimeShaderEffect(lens, "content"),
            RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP),
        )
    }

    companion object {
        /** Frosted white glass, like the iPhone keypad; bright while pressed. */
        val FILL = Color.argb(0.14f, 1f, 1f, 1f)
        val PRESSED_FILL = Color.argb(0.50f, 1f, 1f, 1f)
        /** Rim: light from the top left, fading toward the bottom right. */
        val RIM_LIGHT = Color.argb(0.55f, 1f, 1f, 1f)
        val RIM_DARK = Color.argb(0.18f, 1f, 1f, 1f)
        const val RIM_DP = 1f
        /** Frost: what is behind a key is soft, not sharp. */
        const val BLUR_DP = 6f
        /** The middle of a key shows what is behind it 1.25× larger (samples at 0.8 of the distance). */
        const val ZOOM = 0.8f
        /** At the very rim, samples come from 1.2× the radius: the edge bends in what is just outside. */
        const val REACH = 1.2f
        /** The refracting rim band: the outer 22 % of the radius. Inside it the zoom is even. */
        const val RIM_BAND = 0.22f
        const val LENS_DISPERSION = 0.02f

        /**
         * A convex glass disc: an even magnification over the middle, and only in a thin band at the rim
         * the light bends, pulling in content from just outside the disc with a slight colour split.
         * (The previous lens compressed toward the rim over the whole disc, which looked warped.)
         */
        const val LENS = """
            uniform shader content;
            uniform float2 size;
            uniform float radius;
            uniform float zoom;
            uniform float reach;
            uniform float rim;
            uniform float dispersion;

            half4 main(float2 p) {
                float2 c = size * 0.5;
                float2 v = p - c;
                float d = length(v);
                float band = smoothstep(1.0 - rim, 1.0, d / max(radius, 1.0));
                float2 q = c + v * mix(zoom, reach, band * band);
                float2 dir = d > 0.0 ? v / d : float2(0.0);
                float shift = dispersion * radius * band;
                half4 cr = content.eval(q + dir * shift);
                half4 cg = content.eval(q);
                half4 cb = content.eval(q - dir * shift);
                return half4(cr.r, cg.g, cb.b, max(cr.a, max(cg.a, cb.a)));
            }
        """
    }
}

/**
 * One glass shape filling the view's bounds: a circle (PIN keys) or a rounded rectangle with
 * [cornerDp] (the password field). It brightens while the view is pressed.
 */
class TakuGlassDrawable(private val glass: TakuGlass, private val cornerDp: Float? = null) : Drawable() {
    private val rect = RectF()
    private var pressed = false

    override fun draw(canvas: Canvas) {
        val view = callback as? View ?: return
        rect.set(bounds)
        val inset = TakuGlass.RIM_DP * view.resources.displayMetrics.density / 2f
        rect.inset(inset, inset)
        if (cornerDp == null) {
            // The key's circle, centred in its cell.
            val radius = minOf(rect.width(), rect.height()) / 2f
            rect.set(rect.centerX() - radius, rect.centerY() - radius, rect.centerX() + radius, rect.centerY() + radius)
        }
        glass.draw(canvas, view, rect, cornerDp?.let { it * view.resources.displayMetrics.density }, pressed)
    }

    override fun isStateful(): Boolean = true

    override fun onStateChange(state: IntArray): Boolean {
        val now = android.R.attr.state_pressed in state
        if (now == pressed) return false
        pressed = now
        invalidateSelf()
        return true
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * The pattern grid's background: a glass circle under each of the 3 × 3 dots, at the same centres the
 * pattern view uses (its padding split into equal squares).
 */
class TakuGlassGridDrawable(private val glass: TakuGlass) : Drawable() {
    private val rect = RectF()

    override fun draw(canvas: Canvas) {
        val view = callback as? View ?: return
        val density = view.resources.displayMetrics.density
        val square = (view.width - view.paddingLeft - view.paddingRight) / SIZE.toFloat()
        val squareHeight = (view.height - view.paddingTop - view.paddingBottom) / SIZE.toFloat()
        val radius = minOf(square * CELL_FRACTION, squareHeight * CELL_FRACTION, CELL_RADIUS_DP * density)
        if (radius <= 0f) return
        for (row in 0 until SIZE) for (column in 0 until SIZE) {
            val cx = view.paddingLeft + column * square + square / 2f
            val cy = view.paddingTop + row * squareHeight + squareHeight / 2f
            rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
            glass.draw(canvas, view, rect, null, pressed = false, slot = row * SIZE + column)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val SIZE = 3
        /** Each circle is at most 64 dp across, and never more than 80 % of its square. */
        const val CELL_RADIUS_DP = 32f
        const val CELL_FRACTION = 0.4f
    }
}
