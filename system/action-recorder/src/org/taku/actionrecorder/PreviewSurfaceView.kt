package org.taku.actionrecorder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import org.agentos.design.TakuColors
import org.agentos.design.TakuRadius
import org.agentos.design.TakuTheme

/**
 * Embedded BScreen preview view: a dark viewer stage (design-system Backgrounds/Primary of the dark
 * appearance in both appearances, like a video surface) with Accents/Brand semantic control
 * outlines, using identical display geometry mapping to `MirrorActivity`.
 */
internal class PreviewSurfaceView(context: Context) : View(context) {
    data class HighlightBox(
        val nodeId: Int,
        val bounds: Rect,
        val selected: Boolean,
    )

    interface GestureListener {
        fun onTap(screenX: Int, screenY: Int)
        fun onSwipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Long)
    }

    var gestureListener: GestureListener? = null

    private var frame: Bitmap? = null
    private var frameWidth = 720
    private var frameHeight = 1280
    private var boxes: List<HighlightBox> = emptyList()

    private val cornerPx = TakuTheme.dp(context, TakuRadius.MEDIUM_ELEMENTS)
    private val brand = TakuTheme.colors(context).accentsBrand
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint().apply { color = TakuColors.DARK.backgroundsPrimary }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = withAlpha(brand, 0x66)
    }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = brand
    }
    private val selectedFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = withAlpha(brand, 0x24)
    }

    /** The brand accent at the outlines' own opacity (40% outline, 14% selected fill). */
    private fun withAlpha(color: Int, alpha: Int): Int =
        android.graphics.Color.argb(alpha, android.graphics.Color.red(color), android.graphics.Color.green(color), android.graphics.Color.blue(color))

    private var tracking = false
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
            }
        }
        clipToOutline = true
    }

    fun updateFrame(bitmap: Bitmap, displayWidth: Int, displayHeight: Int) {
        frame?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
        frame = bitmap
        if (displayWidth > 0) frameWidth = displayWidth
        if (displayHeight > 0) frameHeight = displayHeight
        invalidate()
    }

    fun updateBoxes(next: List<HighlightBox>) {
        boxes = next
        invalidate()
    }

    fun clear() {
        frame?.let { if (!it.isRecycled) it.recycle() }
        frame = null
        boxes = emptyList()
        invalidate()
    }

    private fun computeGeometry(): Triple<Float, Float, Float> {
        val scale = minOf(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
        if (scale <= 0f) return Triple(0f, 0f, 0f)
        val left = (width - frameWidth * scale) / 2f
        val top = (height - frameHeight * scale) / 2f
        return Triple(scale, left, top)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        val (scale, left, top) = computeGeometry()
        if (scale <= 0f) return
        val dest = RectF(left, top, left + frameWidth * scale, top + frameHeight * scale)
        frame?.let { bmp ->
            if (!bmp.isRecycled) canvas.drawBitmap(bmp, null, dest, framePaint)
        }
        for (box in boxes) {
            val mapped = RectF(
                left + box.bounds.left * scale,
                top + box.bounds.top * scale,
                left + box.bounds.right * scale,
                top + box.bounds.bottom * scale,
            )
            if (box.selected) {
                canvas.drawRect(mapped, selectedFillPaint)
                canvas.drawRect(mapped, selectedPaint)
            } else {
                canvas.drawRect(mapped, boxPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val listener = gestureListener ?: return false
        val (scale, left, top) = computeGeometry()
        if (scale <= 0f) return false
        val x = (event.x - left) / scale
        val y = (event.y - top) / scale
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || x < 0f || y < 0f || x >= frameWidth || y >= frameHeight) {
            tracking = false
            parent?.requestDisallowInterceptTouchEvent(false)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                tracking = true
                downX = x
                downY = y
                downAt = event.eventTime
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (tracking) {
                    tracking = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    val duration = event.eventTime - downAt
                    val distance = Math.hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
                    if (distance < 18f && duration < 500L) {
                        listener.onTap(Math.round(x), Math.round(y))
                    } else {
                        val bounded = maxOf(150L, minOf(1200L, duration))
                        listener.onSwipe(
                            Math.round(downX),
                            Math.round(downY),
                            Math.round(x),
                            Math.round(y),
                            bounded,
                        )
                    }
                    performClick()
                }
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
