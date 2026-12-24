// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.cos
import kotlin.math.sin

/** Dashed tracks shared by every page at the current density. A view keeps its own reference,
 * so dropping the entries after a display size change never affects a frame in flight. */
private object OrbitMasks {
    private val masks = HashMap<RingRaster, Bitmap>()
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ORBIT_STROKE
        pathEffect = DashPathEffect(floatArrayOf(2f, 8f), 0f)
    }

    fun get(raster: RingRaster): Bitmap = masks[raster] ?: run {
        if (masks.keys.any { it.unitPx != raster.unitPx }) masks.clear()
        val side = raster.side
        // Alpha only: the paint supplies color and opacity whenever the mask is drawn.
        val mask = Bitmap.createBitmap(side, side, Bitmap.Config.ALPHA_8)
        Canvas(mask).apply {
            translate(side / 2f, side / 2f)
            scale(raster.unitPx, raster.unitPx)
            drawCircle(0f, 0f, raster.radius, dash)
        }
        mask.prepareToDraw()
        masks[raster] = mask
        mask
    }
}

/** Draw only the decorative tracks on the canvas. Repeatedly changing a View's transform
 * emits accessibility geometry events even when the clickable center is stationary.
 * Each dashed track is rasterized once at device resolution. A frame only rotates, scales
 * and tints the cached mask instead of dashing and tessellating about 90 segments again. */
internal class Orbit(ui: WizardUi, center: View, private val double: Boolean) : FrameLayout(ui.context) {
    private val finish = ui.page == Page.READY
    private val restore = ui.page == Page.RESTORE
    private val size = if (double) 304 else 204
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        color = ui.colors.labelsPrimary
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ui.colors.accentsBrand }
    private var innerMask: Bitmap? = null
    private var outerMask: Bitmap? = null
    private var clock = 0L
    private var spread = 1f
    private var innerScale = 1f
    private var outerScale = 1f

    init {
        layoutParams = LinearLayout.LayoutParams(ui.dp(size), ui.dp(size)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        setWillNotDraw(false)
        addView(center, LayoutParams(center.layoutParams.width, center.layoutParams.height, Gravity.CENTER))
    }

    fun render(time: Long, spread: Float = 1f, first: Float = 1f, second: Float = 1f) {
        // Tracks that were and stay hidden need no redraw.
        val hidden = spread <= 0f && this.spread <= 0f
        clock = time
        this.spread = spread
        innerScale = first
        outerScale = second
        if (!hidden) invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        innerMask = null
        outerMask = null
    }

    override fun onDraw(canvas: Canvas) {
        if (spread <= 0f) return
        val unit = width.toFloat() / size
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        val scale = unit * mix(.42f, 1f, spread)
        canvas.scale(scale, scale)
        canvas.rotate(-16f * (1 - spread))
        dot.alpha = (255 * spread).toInt()
        ring(canvas, false, unit, innerScale, cycle(clock, 0, 22000) * 360)
        if (double) ring(canvas, true, unit, outerScale, cycle(clock, 0, 32000) * -360)
        canvas.restore()
    }

    private fun mask(outside: Boolean, radius: Float, unit: Float): Bitmap =
        (if (outside) outerMask else innerMask) ?: OrbitMasks.get(RingRaster(radius, unit)).also {
            if (outside) outerMask = it else innerMask = it
        }

    private fun ring(canvas: Canvas, outside: Boolean, unit: Float, scale: Float, rotation: Float) {
        val radius = if (outside) 147f else if (double) 115f else if (restore) 93f else 97f
        val angle = if (outside) 2.1f else if (restore) .75f else if (double) -.72f else -.5f
        // The opening rings and the SIM/restore tracks have independent stroke opacities.
        val opacity = when {
            !double -> 84
            // Preserve the completion animation's separate artwork.
            finish -> if (outside) 56 else 132
            outside -> 122
            else -> 235
        }
        ink.alpha = (opacity * spread).toInt()
        val track = mask(outside, radius, unit)
        canvas.save()
        canvas.rotate(rotation)
        canvas.scale(scale, scale)
        // The mask holds device pixels. Map them back to track units around the center.
        canvas.save()
        canvas.scale(1f / unit, 1f / unit)
        canvas.drawBitmap(track, -track.width / 2f, -track.height / 2f, ink)
        canvas.restore()
        canvas.drawCircle(radius * cos(angle), radius * sin(angle), 4f, dot)
        canvas.restore()
    }
}

internal fun WizardUi.orbit(center: View, double: Boolean): Orbit {
    val orbit = Orbit(this, center, double)
    if (page != Page.WELCOME) {
        motion.loop({ orbit.render(it) }, { orbit.render(0L) })
    }
    return orbit
}

/** F03 and F05 change the drawing only. Keep touch targets and accessibility bounds fixed. */
internal fun WizardUi.breathe(child: View, period: Int): View {
    val wrapper = object : FrameLayout(context) {
        var factor = 1f

        override fun dispatchDraw(canvas: Canvas) {
            canvas.save()
            canvas.scale(factor, factor, width / 2f, height / 2f)
            super.dispatchDraw(canvas)
            canvas.restore()
        }
    }
    wrapper.layoutParams = child.layoutParams
    wrapper.addView(child, FrameLayout.LayoutParams(-1, -1))
    fun draw(t: Long) {
        wrapper.factor = 1f - .085f * pulse(t, 0, period)
        wrapper.invalidate()
    }
    motion.loop(::draw) { draw(0L) }
    return wrapper
}
