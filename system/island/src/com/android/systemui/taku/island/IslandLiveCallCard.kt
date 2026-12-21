/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.PathParser
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import org.json.JSONObject

/**
 * Native SystemUI Live Talk call card for `template = "call"` (Spec B 2.4 & 2.5). Zero text status:
 * mute and sharing show only as button states.
 *
 * - Expanded island: Bot, live waveform and the three call controls share a single glass row.
 *   Tap the card to reopen Live or the bottom handle to collapse it.
 * - Lock screen: the Agent face, title and timer on dark glass, with only Mic and Hang up.
 *   No Share, transcript or tap to open the conversation.
 */
internal class IslandLiveCallCard(
    context: Context,
    private val command: (String, String?, String?) -> Unit,
    private val collapse: (String) -> Unit,
    private val lockScreen: Boolean,
) : LinearLayout(context) {
    private val d = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private var current: IslandActivity? = null
    private var connectedAtMs = 0L
    private val wave = if (lockScreen) null else LiveWaveView(context)
    private val titleView = if (lockScreen) IslandStyle.label(context, 18f, IslandStyle.TEXT_PRIMARY, IslandStyle.medium(context)).apply {
        maxLines = 1
    } else null
    private val timerView = if (lockScreen) IslandStyle.label(context, 14f, IslandStyle.TEXT_BODY).apply {
        maxLines = 1
        fontFeatureSettings = "tnum"
    } else null

    private val shareBtn = CircleCallButton(context, CircleCallButton.Kind.SHARE)
    private val micBtn = CircleCallButton(context, CircleCallButton.Kind.MIC)
    private val stopBtn = CircleCallButton(context, CircleCallButton.Kind.HANGUP)

    /** Only the lock screen draws a timer. The collapsed capsule has its own clock. */
    private val tick = object : Runnable {
        override fun run() {
            updateTimerText()
            if (isAttachedToWindow && connectedAtMs > 0L) mainHandler.postDelayed(this, 1_000L)
        }
    }

    init {
        orientation = VERTICAL
        if (lockScreen) buildLockScreen() else buildIsland()
        shareBtn.setOnClickListener { sendAction("live_share") }
        micBtn.setOnClickListener { sendAction("live_mute") }
        stopBtn.setOnClickListener { sendAction("live_stop") }
    }

    private fun buildLockScreen() {
        setPadding(dp(16), dp(LOCK_PADDING_DP), dp(16), dp(LOCK_PADDING_DP))
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(BotFace(context, square = true), LayoutParams(dp(LOCK_AVATAR_DP), dp(LOCK_AVATAR_DP)).apply { marginEnd = dp(12) })
        val info = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleView)
            addView(timerView)
        }
        addView(info, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(micBtn, LayoutParams(dp(BUTTON_DP), dp(BUTTON_DP)))
        addView(stopBtn, LayoutParams(dp(BUTTON_DP), dp(BUTTON_DP)).apply { marginStart = dp(12) })
    }

    private fun buildIsland() {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(HANDLE_AREA_DP), 0)
            addView(BotFace(context), LayoutParams(dp(32), dp(32)))
            addView(wave, LayoutParams(0, dp(28), 1f).apply { marginStart = dp(10) })
            for (button in listOf(shareBtn, micBtn, stopBtn)) {
                addView(button, LayoutParams(dp(BUTTON_DP), dp(BUTTON_DP)).apply { marginStart = dp(10) })
            }
        }
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, dp(BUTTON_DP)).apply { topMargin = dp(HANDLE_AREA_DP) })
        foreground = GradientDrawable().apply {
            cornerRadius = dp(ISLAND_HEIGHT_DP / 2).toFloat()
            setStroke(dp(1).coerceAtLeast(1), 0x29ffffff)
        }

        val handleWrap = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            setOnClickListener { collapse("user") }
        }
        val handle = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(0x47FFFFFF)
            }
        }
        handleWrap.addView(handle, LayoutParams(dp(36), dp(4)))
        addView(handleWrap, LayoutParams(LayoutParams.MATCH_PARENT, dp(HANDLE_AREA_DP)))

        setOnClickListener {
            val act = current ?: return@setOnClickListener
            if (act.actions.containsKey("live_open")) {
                command("action", act.key, JSONObject().put("id", "live_open").toString())
            } else {
                command("open", act.key, null)
            }
        }
    }

    private fun sendAction(id: String) {
        val act = current ?: return
        if (!act.actions.containsKey(id)) return
        command("action", act.key, JSONObject().put("id", id).toString())
    }

    fun update(activity: IslandActivity) {
        current = activity
        val call = activity.expanded.optJSONObject("call") ?: JSONObject()
        connectedAtMs = call.optLong("connectedAt", 0L)
        val muted = call.optBoolean("muted", false)
        val sharing = call.optBoolean("sharing", false)
        val shareSupported = !lockScreen && call.optBoolean("screenShareSupported", false) &&
            activity.actions.containsKey("live_share")
        val speaking = call.optBoolean("speaking", false)
        val level = call.optDouble("level", 0.0).toFloat().coerceIn(0f, 1f)

        if (lockScreen) {
            titleView?.text = activity.title
            updateTimerText()
            mainHandler.removeCallbacks(tick)
            if (isAttachedToWindow && connectedAtMs > 0L) mainHandler.postDelayed(tick, 1_000L)
        } else {
            contentDescription = activity.title
            wave?.setState(level, speaking, muted)
            shareBtn.isEnabled = shareSupported
            shareBtn.alpha = if (shareSupported) 1f else 0.35f
            shareBtn.setInverted(sharing)
            shareBtn.contentDescription = activity.actions["live_share"]?.title
        }

        micBtn.setInverted(muted)
        micBtn.contentDescription = activity.actions["live_mute"]?.title
        stopBtn.contentDescription = activity.actions["live_stop"]?.title
    }

    private fun updateTimerText() {
        timerView?.text = formatDuration(connectedAtMs, System.currentTimeMillis())
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (lockScreen && connectedAtMs > 0L) {
            mainHandler.removeCallbacks(tick)
            mainHandler.post(tick)
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    fun desiredHeight(): Int = dp(
        if (lockScreen) LOCK_PADDING_DP * 2 + BUTTON_DP
        else ISLAND_HEIGHT_DP)

    fun state(): JSONObject = JSONObject()
        .put("lockScreen", lockScreen)
        .put("connectedAt", connectedAtMs)
        .put("title", current?.title.orEmpty())
        .put("duration", formatDuration(connectedAtMs, System.currentTimeMillis()))
        .put("muted", micBtn.inverted)
        .put("sharing", shareBtn.inverted)

    private fun dp(value: Int) = (value * d).toInt()

    companion object {
        // Dark Backgrounds/Translucent Primary and Glass/Rim over the keyguard's blurred wallpaper.
        const val LOCK_FILL = 0xA31B1B1B.toInt()
        const val LOCK_RIM = 0x29FFFFFF
        const val LOCK_CORNER_DP = 24
        private const val LOCK_PADDING_DP = 14
        private const val LOCK_AVATAR_DP = 40
        private const val BUTTON_DP = 44
        private const val HANDLE_AREA_DP = 14
        private const val ISLAND_HEIGHT_DP = BUTTON_DP + 2 * HANDLE_AREA_DP

        /** `m:ss`, or `h:mm:ss` from an hour; `0:00` before the call connects. */
        fun formatDuration(connectedAtMs: Long, nowMs: Long): String {
            if (connectedAtMs <= 0L) return "0:00"
            val elapsed = ((nowMs - connectedAtMs) / 1_000L).coerceAtLeast(0L)
            val h = elapsed / 3600L
            val m = (elapsed % 3600L) / 60L
            val s = elapsed % 60L
            return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
        }
    }

    /** Draw the Agent even when an older publisher sends its launcher icon. */
    private class BotFace(context: Context, private val square: Boolean = false) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            // 80-unit TakuBotAvatar grid. The lock screen matches the compact capsule's idle gaze.
            canvas.save()
            canvas.scale(width / 80f, height / 80f)
            paint.color = if (square) 0xFFF1F1F3.toInt() else Color.WHITE
            val radius = if (square) 24f else 40f
            canvas.drawRoundRect(0f, 0f, 80f, 80f, radius, radius, paint)
            paint.color = 0xff1b1b1b.toInt()
            val cx = if (square) 51f else 40f
            val cy = if (square) 32f else 40f
            val offset = if (square) 9f else 11.2f
            val eye = if (square) 5f else 4.8f
            val halfHeight = if (square) 12f else 9.6f
            for (side in -1..1 step 2) {
                val x = cx + side * offset
                canvas.drawRoundRect(x - eye, cy - halfHeight, x + eye, cy + halfHeight, eye, eye, paint)
            }
            canvas.restore()
        }
    }

    private class LiveWaveView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val waveform = IslandLiveWaveform()
        private val density = resources.displayMetrics.density
        private var flat = false

        fun setState(level: Float, speaking: Boolean, muted: Boolean) {
            flat = muted && !speaking
            waveform.sample(SystemClock.uptimeMillis(), if (flat) 0f else level)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val animate = !flat && ValueAnimator.areAnimatorsEnabled()
            val now = SystemClock.uptimeMillis()
            val bar = 3f * minOf(density, width / 66f)
            val span = minOf(width.toFloat(), 138f * density)
            val step = (span - bar) / (IslandLiveWaveform.COUNT - 1)
            val cy = height / 2f
            for (i in 0 until IslandLiveWaveform.COUNT) {
                val x = (width - span) / 2f + i * step
                val h = if (flat) bar else waveform.height(i, now, animate) * height / 28f
                canvas.drawRoundRect(x, cy - h / 2, x + bar, cy + h / 2, bar / 2, bar / 2, paint)
            }
            if (animate && isShown && windowVisibility == VISIBLE) postInvalidateOnAnimation()
        }
    }

    /** The mic and sharing controls invert on activation. Hang up stays red. */
    private class CircleCallButton(context: Context, private val kind: Kind) : View(context) {
        enum class Kind { SHARE, MIC, HANGUP }
        var inverted = false
            private set
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = resources.displayMetrics.density * 1.8f
        }

        init {
            isClickable = true
            isFocusable = true
        }

        fun setInverted(value: Boolean) {
            if (inverted != value) {
                inverted = value
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = minOf(width, height) * 0.5f
            bgPaint.color = when {
                kind == Kind.HANGUP -> HANGUP
                inverted -> Color.WHITE
                else -> IslandStyle.CHIP
            }
            canvas.drawCircle(cx, cy, r, bgPaint)
            iconPaint.color = if (inverted && kind != Kind.HANGUP) FOREGROUND else Color.WHITE
            val s = r * 0.40f
            when (kind) {
                Kind.SHARE -> {
                    canvas.drawRoundRect(RectF(cx - s, cy - s * 0.72f, cx + s * 0.35f, cy + s * 0.72f), s * 0.28f, s * 0.28f, iconPaint)
                    val p = Path().apply {
                        moveTo(cx + s * 0.45f, cy - s * 0.25f)
                        lineTo(cx + s * 1.05f, cy - s * 0.55f)
                        lineTo(cx + s * 1.05f, cy + s * 0.55f)
                        lineTo(cx + s * 0.45f, cy + s * 0.25f)
                        close()
                    }
                    canvas.drawPath(p, iconPaint)
                }
                Kind.MIC -> {
                    canvas.drawRoundRect(RectF(cx - s * 0.42f, cy - s, cx + s * 0.42f, cy + s * 0.22f), s * 0.42f, s * 0.42f, iconPaint)
                    canvas.drawArc(RectF(cx - s * 0.78f, cy - s * 0.45f, cx + s * 0.78f, cy + s * 0.65f), 0f, 180f, false, iconPaint)
                    canvas.drawLine(cx, cy + s * 0.65f, cx, cy + s * 1.05f, iconPaint)
                    if (inverted) {
                        canvas.drawLine(cx - s * 0.9f, cy - s * 0.9f, cx + s * 0.9f, cy + s * 0.9f, iconPaint)
                    }
                }
                Kind.HANGUP -> {
                    // Match LiveHangupIcon's 30-unit viewport centred on (12, 11).
                    canvas.save()
                    canvas.translate(cx, cy)
                    canvas.scale(s / 15f, s / 15f)
                    canvas.translate(-12f, -11f)
                    canvas.rotate(135f, 12f, 12f)
                    iconPaint.strokeWidth = 2.5f
                    canvas.drawPath(phone, iconPaint)
                    canvas.restore()
                }
            }
        }

        private companion object {
            // Lucide phone (ISC). See the source and license in system/island/README.md.
            val phone = PathParser.createPathFromPathData(
                "M13.832 16.568a1 1 0 0 0 1.213-.303l.355-.465A2 2 0 0 1 17 15h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2A18 18 0 0 1 2 4a2 2 0 0 1 2-2h3a2 2 0 0 1 2 2v3a2 2 0 0 1-.8 1.6l-.468.351a1 1 0 0 0-.292 1.233 14 14 0 0 0 6.392 6.384"
            )
            const val HANGUP = 0xFFF14E42.toInt()
            /** main/foreground. */
            const val FOREGROUND = 0xFF1B1B1B.toInt()
        }
    }
}
