// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.cos
import kotlin.math.sin

/** Draw only the decorative tracks on the canvas. Repeatedly changing a View's transform
 * emits accessibility geometry events even when the clickable center is stationary. */
internal class Orbit(ui: WizardUi, center: View, private val double: Boolean) : FrameLayout(ui.context) {
    private val finish = ui.page == Page.READY
    private val restore = ui.page == Page.RESTORE
    private val size = if (double) 304 else 204
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ui.colors.labelsPrimary
        style = Paint.Style.STROKE
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(2f, 8f), 0f)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ui.colors.accentsBrand }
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
        clock = time
        this.spread = spread
        innerScale = first
        outerScale = second
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (spread <= 0f) return
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        val scale = width.toFloat() / size * mix(.42f, 1f, spread)
        canvas.scale(scale, scale)
        canvas.rotate(-16f * (1 - spread))
        dot.alpha = (255 * spread).toInt()
        ring(canvas, false, innerScale, cycle(clock, 0, 22000) * 360)
        if (double) ring(canvas, true, outerScale, cycle(clock, 0, 32000) * -360)
        canvas.restore()
    }

    private fun ring(canvas: Canvas, outside: Boolean, scale: Float, rotation: Float) {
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
        canvas.save()
        canvas.rotate(rotation)
        canvas.scale(scale, scale)
        canvas.drawCircle(0f, 0f, radius, ink)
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
