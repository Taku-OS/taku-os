/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.sin

/**
 * Native SystemUI Live Talk call card for `template = "call"` (Spec B 2.4 & 2.5, Figma 979:835).
 *
 * - Expanded Island mode (`lockScreen = false`): dark glass card with Bot avatar, live waveform,
 *   Screen Share (when supported), Mic, Hangup buttons, tap blank area to open chat fullscreen Live,
 *   and bottom grabber handle to collapse to the timer capsule. Zero text status.
 * - Lockscreen mode (`lockScreen = true`): narrow dark-glass horizontal card with Bot avatar,
 *   title, live ticking call duration (`m:ss` / `h:mm:ss`), Mic and Hangup buttons only
 *   (no Screen Share, no transcript).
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

    private val avatar = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x26FFFFFF)
        }
        clipToOutline = true
    }

    private val wave = LiveWaveView(context)
    private val titleView = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 15f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        maxLines = 1
    }
    private val timerView = TextView(context).apply {
        setTextColor(0xFFA0A2AA.toInt())
        textSize = 13f
        maxLines = 1
    }

    private val shareBtn = CircleCallButton(context, CircleCallButton.Kind.SHARE)
    private val micBtn = CircleCallButton(context, CircleCallButton.Kind.MIC)
    private val stopBtn = CircleCallButton(context, CircleCallButton.Kind.HANGUP)

    private val tick = object : Runnable {
        override fun run() {
            updateTimerText()
            if (isAttachedToWindow && lockScreen && connectedAtMs > 0L) {
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(if (lockScreen) 10 else 6))

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val avatarSize = dp(if (lockScreen) 38 else 40)
        row.addView(avatar, LayoutParams(avatarSize, avatarSize).apply { marginEnd = dp(10) })

        if (lockScreen) {
            val info = LinearLayout(context).apply { orientation = VERTICAL }
            info.addView(titleView)
            info.addView(timerView)
            row.addView(info, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        } else {
            row.addView(wave, LayoutParams(dp(64), dp(28)).apply { marginEnd = dp(8) })
            row.addView(View(context), LayoutParams(0, 1, 1f))
            row.addView(shareBtn, LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(8) })
        }

        val btnSize = dp(if (lockScreen) 38 else 40)
        row.addView(micBtn, LayoutParams(btnSize, btnSize).apply { marginEnd = dp(8) })
        row.addView(stopBtn, LayoutParams(btnSize, btnSize))
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        if (!lockScreen) {
            val handleWrap = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(2))
                setOnClickListener { collapse("user") }
            }
            val handle = View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(2).toFloat()
                    setColor(0x47FFFFFF)
                }
            }
            handleWrap.addView(handle, LayoutParams(dp(36), dp(4)))
            addView(handleWrap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            setOnClickListener {
                val act = current ?: return@setOnClickListener
                if (act.actions.containsKey("live_open")) {
                    command("action", act.key, JSONObject().put("id", "live_open").toString())
                } else {
                    command("open", act.key, null)
                }
            }
        }

        shareBtn.setOnClickListener { sendAction("live_share") }
        micBtn.setOnClickListener { sendAction("live_mute") }
        stopBtn.setOnClickListener { sendAction("live_stop") }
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

        val icon = activity.pics["taku"] ?: activity.pics[IslandActivity.APP_PIC]
        if (icon != null) avatar.setImageIcon(icon)

        if (lockScreen) {
            titleView.text = activity.title
            updateTimerText()
            mainHandler.removeCallbacks(tick)
            if (isAttachedToWindow && connectedAtMs > 0L) mainHandler.postDelayed(tick, 1_000L)
        } else {
            wave.setState(level, speaking, muted)
            shareBtn.visibility = View.VISIBLE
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
        if (connectedAtMs <= 0L) {
            timerView.text = "0:00"
            return
        }
        val elapsedSec = ((System.currentTimeMillis() - connectedAtMs) / 1_000L).coerceAtLeast(0L)
        val h = elapsedSec / 3600L
        val m = (elapsedSec % 3600L) / 60L
        val s = elapsedSec % 60L
        timerView.text = if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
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

    fun desiredHeight(): Int = dp(if (lockScreen) 74 else 76)

    fun state(): JSONObject = JSONObject()
        .put("lockScreen", lockScreen)
        .put("connectedAt", connectedAtMs)
        .put("muted", micBtn.inverted)
        .put("sharing", shareBtn.inverted)

    private fun dp(value: Int) = (value * d).toInt()

    /** Compact 5-bar waveform drawn directly on Canvas; pure visual with zero text status. */
    private class LiveWaveView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private var level = 0f
        private var active = false
        private var phase = 0f

        fun setState(level: Float, speaking: Boolean, muted: Boolean) {
            this.level = if (muted && !speaking) 0f else level.coerceIn(0f, 1f)
            this.active = speaking || (!muted && level > 0.04f)
            phase += 0.45f
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val bars = 5
            val gap = width / (bars * 2f)
            val barW = gap * 0.85f
            val totalW = bars * barW + (bars - 1) * gap
            var x = (width - totalW) * 0.5f
            val cy = height * 0.5f
            val weights = floatArrayOf(0.45f, 0.85f, 1.0f, 0.80f, 0.45f)
            paint.alpha = if (active) 235 else 110
            for (i in 0 until bars) {
                val wobble = if (active) (0.5f + 0.5f * sin(phase + i * 0.9f)).toFloat() else 0.12f
                val amp = (0.18f + (0.25f + 0.75f * level) * wobble) * weights[i]
                val h = (height * amp).coerceIn(barW, height * 0.86f)
                canvas.drawRoundRect(RectF(x, cy - h * 0.5f, x + barW, cy + h * 0.5f), barW * 0.5f, barW * 0.5f, paint)
                x += barW + gap
            }
        }
    }

    /** Crisp vector circular call button matching Figma 297:447 (glass/inverted/red). */
    private class CircleCallButton(context: Context, private val kind: Kind) : View(context) {
        enum class Kind { SHARE, MIC, HANGUP }
        var inverted = false
            private set
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density
            color = 0x33FFFFFF
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = resources.displayMetrics.density * 1.8f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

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
                kind == Kind.HANGUP -> 0xFFF14E42.toInt()
                inverted -> Color.WHITE
                else -> 0x1AFFFFFF
            }
            canvas.drawCircle(cx, cy, r - 1f, bgPaint)
            if (kind != Kind.HANGUP && !inverted) {
                canvas.drawCircle(cx, cy, r - 1f, borderPaint)
            }
            val fg = if (inverted && kind != Kind.HANGUP) 0xFF111214.toInt() else Color.WHITE
            iconPaint.color = fg
            fillPaint.color = fg
            val s = r * 0.44f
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
                    // Phone receiver bar rotated down.
                    val p = Path().apply {
                        moveTo(cx - s * 1.05f, cy + s * 0.15f)
                        quadTo(cx, cy - s * 0.55f, cx + s * 1.05f, cy + s * 0.15f)
                        lineTo(cx + s * 0.85f, cy + s * 0.55f)
                        quadTo(cx, cy + s * 0.05f, cx - s * 0.85f, cy + s * 0.55f)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
            }
        }
    }
}
