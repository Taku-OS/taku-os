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

    /** A failed run: a sentence for the errors the user can act on, the code otherwise. */
    fun failed(context: Context, error: String?, reason: String? = null): String {
        val zh = zh(context)
        return when {
            error == "AGENT_UNAVAILABLE" && reason == "paused" ->
                if (zh) "Taku AI 已暂停。请在 Taku AI 中恢复后再试。" else "Taku AI is paused. Resume it in Taku AI, then try again."
            error == "AGENT_UNAVAILABLE" && reason == "no_model" ->
                if (zh) "还没有为「应用文本处理」选择模型。请在 Taku AI 中设置。"
                else "No model is set for App text processing. Choose one in Taku AI."
            error == "AGENT_UNAVAILABLE" ->
                if (zh) "Taku AI 的模型暂时不可用。请检查 Taku AI 中的模型后再试。"
                else "The Taku AI model isn't available right now. Check it in Taku AI and try again."
            error == "NOT_PERMITTED" || error == "CONSENT_REQUIRED" ->
                if (zh) "此应用不能使用 AI 操作。可在 Taku AI → 应用权限中管理。"
                else "This app can't use AI actions. Manage it in Taku AI → App permissions."
            else -> (if (zh) "未能完成" else "Couldn't finish") + (error?.let { " ($it)" } ?: "")
        }
    }

    /**
     * The consent question (the centred alert, [TakuAiConsentDialog]), in the style of the App Permission Center's confirmations
     * ("Allow Root for {app}?") and the assistant's approval cards (Allow / Don't allow): a title that
     * names the app and what is allowed, then what is sent and what else Allow changes.
     */
    fun consentTitle(context: Context, app: CharSequence, needs: List<String>): String = when {
        TakuLockscreenAi.NEED_SCOPE in needs ->
            if (zh(context)) "允许「$app」通过 Taku AI 使用 AI 操作？" else "Allow $app to use AI actions with Taku AI?"
        else -> if (zh(context)) "为 AI 操作开启 Taku AI？" else "Turn on Taku AI for AI actions?"
    }

    fun consentBody(context: Context, app: CharSequence, needs: List<String>, permissionMode: String?): String {
        val zh = zh(context)
        val lines = mutableListOf(
            if (zh) "这条通知的内容和「$app」的请求会发送到你的 Taku AI 文本模型。Taku 只生成文字，不会替你发送任何内容。"
            else "This notification's content and $app's request go to your Taku AI text model. Taku only writes text; nothing is sent for you.",
        )
        if (TakuLockscreenAi.NEED_AI in needs) lines += if (zh) "同时会在 Taku AI 中开启「Taku 系统助手」。"
            else "This also turns on Taku System Assistant in Taku AI."
        if (TakuLockscreenAi.NEED_SCOPE in needs && permissionMode == "deny") lines += if (zh)
            "应用权限将从「禁止第三方应用」切换为「手动授权」。" else "App permissions will switch from Block third-party apps to Ask & manage manually."
        return lines.joinToString("\n")
    }

    fun allow(context: Context) = if (zh(context)) "允许" else "Allow"

    /** On the card while the consent alert asks. */
    fun waitingConsent(context: Context) = if (zh(context)) "等待你的授权…" else "Waiting for your permission…"

    fun dontAllow(context: Context) = if (zh(context)) "不允许" else "Don't allow"

    fun sendReply(context: Context) = if (zh(context)) "发送回复" else "Send reply"

    fun close(context: Context) = if (zh(context)) "关闭" else "Close"

    /** Tone id (as the assistant takes it) and label, in Figma's order. */
    fun tones(context: Context): List<Pair<String, String>> = if (zh(context)) {
        listOf("shorter" to "更简短", "warmer" to "更热情", "cooler" to "更冷静")
    } else {
        listOf("shorter" to "Shorter", "warmer" to "Warmer", "cooler" to "Cooler")
    }
}
