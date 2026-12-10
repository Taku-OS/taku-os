package org.taku.actionrecorder

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.roundToInt

/**
 * Full-screen non-touchable overlay drawing a thin, semi-transparent luminous blue glow
 * along all four edges of the screen to indicate active live recording mode.
 */
internal class EdgeGlowView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val glowDepth = 16f * density
    private val rimWidth = 3f * density

    private val topPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = rimWidth
        color = Color.argb(175, 59, 130, 246) // Luminous Taku recording blue (#3B82F6)
    }

    private var pulseFactor = 0.82f
    private var paused = false
    private var flashBoost = 0f

    private val pulseAnimator = ValueAnimator.ofFloat(0.58f, 0.96f).apply {
        duration = 1600L
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener { anim ->
            pulseFactor = anim.animatedValue as Float
            invalidate()
        }
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setPaused(isPaused: Boolean) {
        if (paused == isPaused) return
        paused = isPaused
        if (paused) {
            pulseAnimator.pause()
        } else if (isAttachedToWindow) {
            if (pulseAnimator.isStarted) pulseAnimator.resume() else pulseAnimator.start()
        }
        invalidate()
    }

    /** Brief subtle brightening when a live action is automatically captured. */
    fun pulseCapture() {
        ValueAnimator.ofFloat(0.45f, 0f).apply {
            duration = 420L
            addUpdateListener { anim ->
                flashBoost = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!paused) pulseAnimator.start()
    }

    override fun onDetachedFromWindow() {
        pulseAnimator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val edgeStrong = Color.argb(135, 59, 130, 246)
        val edgeMid = Color.argb(48, 96, 165, 250)
        val edgeClear = Color.argb(0, 96, 165, 250)
        val colors = intArrayOf(edgeStrong, edgeMid, edgeClear)
        val stops = floatArrayOf(0f, 0.42f, 1f)

        topPaint.shader = LinearGradient(0f, 0f, 0f, glowDepth, colors, stops, Shader.TileMode.CLAMP)
        bottomPaint.shader = LinearGradient(0f, h.toFloat(), 0f, h - glowDepth, colors, stops, Shader.TileMode.CLAMP)
        leftPaint.shader = LinearGradient(0f, 0f, glowDepth, 0f, colors, stops, Shader.TileMode.CLAMP)
        rightPaint.shader = LinearGradient(w.toFloat(), 0f, w - glowDepth, 0f, colors, stops, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val effectiveAlpha = if (paused) {
            0.28f
        } else {
            (pulseFactor + flashBoost).coerceAtMost(1f)
        }
        val alphaInt = (effectiveAlpha * 255f).roundToInt().coerceIn(0, 255)
        topPaint.alpha = alphaInt
        bottomPaint.alpha = alphaInt
        leftPaint.alpha = alphaInt
        rightPaint.alpha = alphaInt
        rimPaint.alpha = (effectiveAlpha * 185f).roundToInt().coerceIn(0, 255)

        canvas.drawRect(0f, 0f, w, glowDepth, topPaint)
        canvas.drawRect(0f, h - glowDepth, w, h, bottomPaint)
        canvas.drawRect(0f, 0f, glowDepth, h, leftPaint)
        canvas.drawRect(w - glowDepth, 0f, w, h, rightPaint)

        val halfRim = rimWidth / 2f
        canvas.drawRect(halfRim, halfRim, w - halfRim, h - halfRim, rimPaint)
    }
}
