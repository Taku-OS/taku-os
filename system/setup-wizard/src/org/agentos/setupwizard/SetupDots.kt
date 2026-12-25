// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

internal fun WizardUi.dots(name: String, size: Int = 96): View {
    val glyphs = context.resources.openRawResource(R.raw.setup_dots).bufferedReader().use {
        JSONArray(it.readText())
    }
    val glyph = (0 until glyphs.length()).map(glyphs::getJSONObject).first { it.getString("id") == name }
    val icon = SetupDots(context, glyph, colors.iconsSolid)
    icon.layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { gravity = Gravity.CENTER_HORIZONTAL }
    animateFrames(icon.durationMs, icon::showFrame)
    return if (name == "restore" || name == "signal") orbit(icon, false) else icon
}

private data class Dot(val x: Float, val y: Float, val delayMs: Int)

// Setup Handoff v0.6 G10 and M01–M03. A single elapsed time drives every dot. The
// unmodified dots.json supplies center coordinates and stagger times in matching order.
private class SetupDots(context: Context, glyph: JSONObject, ink: Int) : View(context) {
    private val extent = glyph.getInt("size")
    private val radius = glyph.getDouble("radius").toFloat()
    private val star = glyph.getString("id") == "star"
    private val pointMs = when (glyph.getString("id")) {
        "star" -> 850
        "fingerprint" -> 280
        else -> 420
    }
    private val dots: Array<Dot>
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink }
    private val fullAlpha = paint.alpha
    private val curve = if (star) PathInterpolator(.2f, .78f, .15f, 1f) else PathInterpolator(0f, 0f, .58f, 1f)
    val durationMs: Long
    private var elapsedMs: Long

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val points = glyph.getJSONArray("points")
        val delays = glyph.getJSONArray("delay")
        dots = Array(points.length()) { i ->
            val point = points.getJSONArray(i)
            Dot(point.getDouble(0).toFloat(), point.getDouble(1).toFloat(), delays.getInt(i))
        }
        durationMs = pointMs.toLong() + dots.maxOf { it.delayMs }
        elapsedMs = durationMs
    }

    fun showFrame(timeMs: Long) {
        elapsedMs = timeMs
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val side = minOf(width, height).toFloat()
        canvas.save()
        canvas.translate((width - side) / 2f, (height - side) / 2f)
        canvas.scale(side / extent, side / extent)
        for (dot in dots) {
            val t = ((elapsedMs - dot.delayMs).toFloat() / pointMs).coerceIn(0f, 1f)
            val scale: Float
            val opacity: Float
            if (star) {
                opacity = curve.getInterpolation(t)
                scale = .2f + .8f * opacity
            } else if (t < .55f) {
                val rise = curve.getInterpolation(t / .55f)
                opacity = .32f + .68f * rise
                scale = .58f + .54f * rise
            } else {
                opacity = 1f
                scale = 1.12f - .12f * curve.getInterpolation((t - .55f) / .45f)
            }
            paint.alpha = (fullAlpha * opacity).roundToInt()
            canvas.drawCircle(dot.x, dot.y, radius * scale, paint)
        }
        canvas.restore()
    }
}
