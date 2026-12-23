package org.agentos.design

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.sin

/** Floating Control / Glass, above the soft lens and below the icon. See FloatingControlGlass in Glass.tsx. */
internal class FloatingControlFinish(context: Context, private val colors: TakuColors) {
    private val density = context.resources.displayMetrics.density
    private val stroke = TakuGlass.FLOATING_CONTROL_RIM_WIDTH * density
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        color = colors.glassFloatingControlInnerEdge
    }
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(edge).apply { color = Color.WHITE }
    private val outline = Path()
    private val shadows = if (colors === TakuColors.DARK) emptyList() else TakuShadow.BASE.map { layer ->
        layer to Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = layer.color
            // CSS box-shadow uses half the blur as sigma. Android's blur mask takes a radius.
            val radius = (layer.blur * density / 2f - 0.5f) / 0.57735f
            if (radius > 0f) maskFilter = BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL)
        }
    }
    private var radius = 0f

    private fun resize(r: Float) {
        radius = r
        outline.rewind()
        outline.addCircle(0f, 0f, r, Path.Direction.CW)
        val angle = Math.toRadians(TakuGlass.LIGHT_ANGLE.toDouble())
        val x = r * cos(angle).toFloat()
        val y = r * sin(angle).toFloat()
        body.shader = LinearGradient(-x, y, x, -y, colors.glassFloatingControlTintStart,
            colors.glassFloatingControlTintEnd, Shader.TileMode.CLAMP)
        val start = colors.glassFloatingControlRimStart
        val end = colors.glassFloatingControlRimEnd
        val fade = TakuGlass.FLOATING_CONTROL_RIM_FADE
        rim.shader = LinearGradient(-x, y, x, -y,
            intArrayOf(start, start and 0x00ffffff, end and 0x00ffffff, end),
            floatArrayOf(0f, fade, 1f - fade, 1f), Shader.TileMode.CLAMP)
    }

    fun draw(canvas: Canvas, width: Int, height: Int) {
        val r = minOf(width, height) / 2f
        if (r <= stroke) return
        if (radius != r) resize(r)
        val save = canvas.save()
        canvas.translate(width / 2f, height / 2f)
        if (shadows.isNotEmpty()) {
            val clip = canvas.save()
            canvas.clipOutPath(outline)
            for ((layer, paint) in shadows) {
                canvas.drawCircle(layer.x * density, layer.y * density, r + layer.spread * density, paint)
            }
            canvas.restoreToCount(clip)
        }
        if (edge.alpha > 0) canvas.drawCircle(0f, 0f, r - stroke, edge)
        canvas.drawCircle(0f, 0f, r - stroke / 2f, body)
        canvas.drawCircle(0f, 0f, r - stroke / 2f, rim)
        canvas.restoreToCount(save)
    }
}
