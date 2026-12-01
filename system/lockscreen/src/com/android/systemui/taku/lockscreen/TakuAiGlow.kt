package com.android.systemui.taku.lockscreen

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import java.util.Locale

/**
 * The AI box of Figma 979:1132–979:1138: white at 48 %, 8 dp corners, and the "working gradient": four
 * coloured glows outside its edge, each a 12 dp blur shifted toward one side (green up, light blue
 * left, orange down, blue right). While the agent works ([working]) the glow breathes.
 */
class TakuAiGlowDrawable(private val density: Float, private val working: Boolean) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FILL }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        maskFilter = BlurMaskFilter(12f * density, BlurMaskFilter.Blur.OUTER)
    }
    private val rect = RectF()
    private var level = 1f
    private var animator: ValueAnimator? = null

    /** Breathes while [host] is attached. */
    fun start(host: View) {
        if (!working) return
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0.45f, 1f).apply {
            duration = BREATH_MS
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                level = it.animatedValue as Float
                invalidateSelf()
            }
        }
        host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { animator?.start() }
            override fun onViewDetachedFromWindow(view: View) { animator?.cancel() }
        })
        if (host.isAttachedToWindow) animator?.start()
    }

    override fun draw(canvas: Canvas) {
        rect.set(bounds)
        val radius = 8f * density
        GLOWS.forEach { (color, dx, dy) ->
            glow.color = color
            glow.alpha = (255 * level).toInt()
            canvas.save()
            canvas.translate(dx * density, dy * density)
            canvas.drawRoundRect(rect, radius, radius, glow)
            canvas.restore()
        }
        canvas.drawRoundRect(rect, radius, radius, fill)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val BREATH_MS = 900L
        val FILL = Color.argb(0.48f, 1f, 1f, 1f)
        /** Colour and offset (dp) of each of the four Figma shadows. */
        val GLOWS = listOf(
            Triple(Color.rgb(0x3C, 0xFF, 0x00), 0f, -2f),
            Triple(Color.rgb(0x82, 0xD5, 0xFF), -3f, 0f),
            Triple(Color.rgb(0xFF, 0x66, 0x3B), 0f, 1f),
            Triple(Color.rgb(0x47, 0x66, 0xFF), 3f, 0f),
        )
    }
}

/**
 * Texts of the AI run that the framework does not provide ("Cancel" is `android.R.string.cancel`).
 * The lock-screen patch adds sources only, not SystemUI resources, so they are kept here for English
 * and Chinese; other languages read English.
 */
object TakuAiStrings {
    private fun zh(context: Context) = context.resources.configuration.locales[0]?.language == Locale.CHINESE.language

    fun working(context: Context, mode: String) = when {
        mode == TakuAgentAction.RESULT_REPLY -> if (zh(context)) "正在起草回复…" else "Drafting a reply…"
        else -> if (zh(context)) "Taku 正在处理…" else "Taku is working…"
    }

    fun failed(context: Context, error: String?) =
        (if (zh(context)) "未能完成" else "Couldn't finish") + (error?.let { " ($it)" } ?: "")

    fun sendReply(context: Context) = if (zh(context)) "发送回复" else "Send reply"

    fun close(context: Context) = if (zh(context)) "关闭" else "Close"

    /** Tone id (as the assistant takes it) and label, in Figma's order. */
    fun tones(context: Context): List<Pair<String, String>> = if (zh(context)) {
        listOf("shorter" to "更简短", "warmer" to "更热情", "cooler" to "更冷静")
    } else {
        listOf("shorter" to "Shorter", "warmer" to "Warmer", "cooler" to "Cooler")
    }
}
