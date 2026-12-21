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
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONObject

/**
 * Native SystemUI Live Talk call card for `template = "call"` (Spec B 2.4 & 2.5). Zero text status:
 * mute and sharing show only as button states.
 *
 * - Expanded island: Bot, live waveform and the three call controls share a single glass row.
 *   Tap the card to reopen Live or the bottom handle to collapse it.
 * - Lock screen (`lockScreen = true`), drawn like the lock screen's notification cards (Figma 979:835
 *   "Slack Card": a 24 dp rounded rect of white at 64 %, 12 dp padding, a 48 dp picture, Label/18 title
 *   over a Body/14 line): avatar, name, duration, then Mic and Hang up only (no Share, no transcript).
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
    private val avatar = if (lockScreen) ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x14000000) }
        clipToOutline = true
    } else null
    private val wave = if (lockScreen) null else LiveWaveView(context)
    private val titleView = if (lockScreen) IslandStyle.label(context, 18f, LOCK_INK, IslandStyle.medium(context)).apply {
        maxLines = 1
    } else null
    private val timerView = if (lockScreen) IslandStyle.label(context, 14f, LOCK_SECONDARY).apply {
        maxLines = 1
        fontFeatureSettings = "tnum"
    } else null

    private val shareBtn = CircleCallButton(context, CircleCallButton.Kind.SHARE, lockScreen)
    private val micBtn = CircleCallButton(context, CircleCallButton.Kind.MIC, lockScreen)
    private val stopBtn = CircleCallButton(context, CircleCallButton.Kind.HANGUP, lockScreen)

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
        val pad = dp(LOCK_PADDING_DP)
        setPadding(pad, pad, pad, pad)
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(avatar, LayoutParams(dp(LOCK_AVATAR_DP), dp(LOCK_AVATAR_DP)).apply { marginEnd = dp(12) })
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
            avatar?.setImageIcon(activity.pics["taku"] ?: activity.pics[IslandActivity.APP_PIC])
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
        if (lockScreen) LOCK_PADDING_DP * 2 + LOCK_AVATAR_DP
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
        /** The lock screen's notification card (Figma 979:835): surface/700, white at 64 %, 24 dp corners. */
        val LOCK_FILL = Color.argb(0.64f, 1f, 1f, 1f)
        const val LOCK_CORNER_DP = 24
        /** content/900 and /700 on the light card. */
        private const val LOCK_INK = 0xeb000000.toInt()
        private const val LOCK_SECONDARY = 0xa3000000.toInt()
        private const val LOCK_PADDING_DP = 12
        private const val LOCK_AVATAR_DP = 48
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

    /** Small Taku Bot face on the expanded island, independent of the publisher app icon. */
    private class BotFace(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val r = width / 2f
            paint.color = Color.WHITE
            canvas.drawCircle(r, r, r, paint)
            paint.color = 0xff1b1b1b.toInt()
            val eye = r * 0.12f
            for (side in intArrayOf(-1, 1)) {
                val x = r + side * r * 0.28f
                canvas.drawRoundRect(x - eye, r * 0.76f, x + eye, r * 1.24f, eye, eye, paint)
            }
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

    /**
     * A round call button (Figma 297:447): on the island's dark card a white-8 % glass disc with a white
     * glyph, inverted to white with a dark glyph when on; on the light lock-screen card a black-8 % disc
     * with a dark glyph, inverted to main/foreground with a white glyph. Hang up is the red #F14E42.
     */
    private class CircleCallButton(context: Context, private val kind: Kind, private val light: Boolean) : View(context) {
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
                inverted -> if (light) FOREGROUND else Color.WHITE
                light -> 0x14000000
                else -> 0x14FFFFFF
            }
            canvas.drawCircle(cx, cy, r, bgPaint)
            val fg = when {
                kind == Kind.HANGUP -> Color.WHITE
                inverted -> if (light) Color.WHITE else FOREGROUND
                light -> FOREGROUND
                else -> Color.WHITE
            }
            iconPaint.color = fg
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
