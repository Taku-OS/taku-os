package org.agentos.agent.home.ui.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import org.agentos.agent.home.assistant.LiveInkMark

/** What Live models drew on the screen, in its physical pixels. */
internal class LiveInkView(context: Context) : View(context) {
  private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
  private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
  private val words = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private val density = resources.displayMetrics.density

  var marks: List<LiveInkMark> = emptyList()
    set(value) { field = value; invalidate() }

  override fun onDraw(canvas: Canvas) {
    for (mark in marks) {
      val (x, y) = mark.points.first()
      val ink = color(mark.color)
      when {
        mark.label != null -> label(canvas, mark.label, x, y, mark.size, ink)
        mark.points.size == 1 -> canvas.drawCircle(x, y, mark.size / 2, dot.apply { color = ink })
        else -> canvas.drawPath(Path().apply { moveTo(x, y); mark.points.drop(1).forEach { (toX, toY) -> lineTo(toX, toY) } },
          line.apply { color = ink; strokeWidth = mark.size })
      }
    }
  }

  private fun label(canvas: Canvas, text: String, x: Float, y: Float, size: Float, ink: Int) {
    words.textSize = size.coerceIn(MIN_TEXT_DP * density, MAX_TEXT_DP * density)
    val pad = PAD_DP * density
    val room = (width - 2 * pad).toInt().coerceAtLeast(1)
    val layout = StaticLayout.Builder.obtain(text, 0, text.length, words, minOf(room, Layout.getDesiredWidth(text, words).toInt() + 1)).build()
    val left = x.coerceIn(pad, (width - pad - layout.width).coerceAtLeast(pad))
    val top = y.coerceIn(pad, (height - pad - layout.height).coerceAtLeast(pad))
    // Any app may be beneath, so the words bring their own ground.
    canvas.drawRoundRect(left - pad, top - pad / 2, left + layout.width + pad, top + layout.height + pad / 2, pad, pad, dot.apply { color = ink })
    words.color = if (Color.luminance(ink) > .5f) Color.BLACK else Color.WHITE
    canvas.save()
    canvas.translate(left, top)
    layout.draw(canvas)
    canvas.restore()
  }

  companion object {
    private const val MIN_TEXT_DP = 14f
    private const val MAX_TEXT_DP = 32f
    private const val PAD_DP = 8f
    private val PRIMARY = Color.rgb(0x3B, 0x82, 0xF6)

    /** A model names colours in its own words; one Android does not know is drawn in the usual one. */
    fun color(name: String): Int = runCatching { Color.parseColor(name) }.getOrDefault(PRIMARY)
  }
}
