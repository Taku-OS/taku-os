package org.agentos.live.skydive.overlay

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * The card behind a screen label, in the Taku OS look: a dark ink capsule or a white ink card,
 * a hairline edge, and the mark's accent as a leading dot (one line) or a left bar (several lines).
 * The shape follows the laid-out height, so short text that wraps still gets the card.
 * The shadow comes from the label view's elevation through [getOutline].
 */
internal class InkLabelBackground(
    private val card: OverlayPalette.Card,
    private val accent: Int,
    private val density: Float,
) : Drawable() {
    private val fill =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (card == OverlayPalette.Card.CAPSULE) OverlayPalette.INK_CAPSULE else OverlayPalette.INK_CARD
        }
    private val edge =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1f * density).coerceAtLeast(1f)
            color = if (card == OverlayPalette.Card.CAPSULE) OverlayPalette.INK_CAPSULE_HIGHLIGHT else OverlayPalette.INK_CARD_HAIRLINE
        }
    private val fillAlpha = fill.color ushr 24
    private val edgeAlpha = edge.color ushr 24
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shape = RectF()
    private val bar = RectF()
    private var opacity = 255

    private val multiLine: Boolean get() = bounds.height() > ONE_LINE_MAX_DP * density

    /** One line is a full pill; several lines keep the system's large card corner. */
    private fun radius(): Float = if (multiLine) CARD_RADIUS_DP * density else bounds.height() / 2f

    override fun draw(canvas: Canvas) {
        val half = edge.strokeWidth / 2f
        shape.set(bounds.left + half, bounds.top + half, bounds.right - half, bounds.bottom - half)
        val r = radius()
        fill.alpha = fillAlpha * opacity / 255
        edge.alpha = edgeAlpha * opacity / 255
        canvas.drawRoundRect(shape, r, r, fill)
        canvas.drawRoundRect(shape, r, r, edge)
        mark.color = OverlayPalette.withAlpha(accent, opacity)
        if (multiLine) {
            val inset = 12f * density
            val x = bounds.left + 13f * density
            bar.set(x, bounds.top + inset, x + 3f * density, bounds.bottom - inset)
            canvas.drawRoundRect(bar, bar.width() / 2f, bar.width() / 2f, mark)
        } else {
            canvas.drawCircle(bounds.left + 15f * density, bounds.exactCenterY(), 4f * density, mark)
        }
    }

    override fun getOutline(outline: Outline) {
        outline.setRoundRect(bounds, radius())
        outline.alpha = opacity / 255f
    }

    override fun setAlpha(alpha: Int) {
        opacity = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        edge.colorFilter = colorFilter
        mark.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        const val CARD_RADIUS_DP = 18f
        private const val ONE_LINE_MAX_DP = 52f

        /** Text padding (start, top, end, bottom) in dp, leaving room for the accent. */
        fun padding(multiLine: Boolean): IntArray = if (multiLine) intArrayOf(28, 12, 18, 12) else intArrayOf(28, 9, 16, 9)
    }
}
