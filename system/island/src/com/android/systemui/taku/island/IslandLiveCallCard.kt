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
import org.json.JSONObject
import kotlin.math.sin

/**
 * Native SystemUI Live Talk call card for `template = "call"` (Spec B 2.4 & 2.5). Zero text status:
 * mute and sharing show only as button states.
 *
 * - Expanded island (`lockScreen = false`), laid out like the iPhone's in-call Dynamic Island on the
 *   island's black card: a top row with the Bot avatar, the call's name and its running duration, and
 *   the live waveform at the right; below it the round Share screen (when supported), Mic and Hang up
 *   buttons spread across the card's width, the first under the avatar and the last at the right
 *   edge. A tap on the blank card opens the chat in full-screen Live; the grabber collapses it.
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
    private val ink = if (lockScreen) LOCK_INK else IslandStyle.TEXT_PRIMARY

    private val avatar = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (lockScreen) 0x14000000 else IslandStyle.CHIP)
        }
        clipToOutline = true
    }

    private val wave = LiveWaveView(context)
    private val titleView = IslandStyle.label(context, 18f, ink, IslandStyle.medium(context)).apply { maxLines = 1 }
    private val timerView = IslandStyle.label(context, 14f, if (lockScreen) LOCK_SECONDARY else IslandStyle.TEXT_SECONDARY).apply {
        maxLines = 1
        fontFeatureSettings = "tnum"
    }

    private val shareBtn = CircleCallButton(context, CircleCallButton.Kind.SHARE, lockScreen)
    private val micBtn = CircleCallButton(context, CircleCallButton.Kind.MIC, lockScreen)
    private val stopBtn = CircleCallButton(context, CircleCallButton.Kind.HANGUP, lockScreen)

    /** The duration ticks once a second while the card is shown, in both forms. */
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

    /** One horizontal row: avatar, name over duration, and [trailing] buttons at the right. */
    private fun infoRow(avatarDp: Int, vararg trailing: Pair<View, Int>): LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(avatar, LayoutParams(dp(avatarDp), dp(avatarDp)).apply { marginEnd = dp(INFO_GAP_DP) })
        val info = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleView)
            addView(timerView)
        }
        addView(info, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        trailing.forEachIndexed { index, (view, size) ->
            addView(view, LayoutParams(dp(size), dp(size)).apply { if (index > 0) marginStart = dp(BUTTON_GAP_DP) })
        }
    }

    private fun buildLockScreen() {
        setPadding(dp(LOCK_PADDING_DP), dp(LOCK_PADDING_DP), dp(LOCK_PADDING_DP), dp(LOCK_PADDING_DP))
        addView(infoRow(LOCK_AVATAR_DP, micBtn to LOCK_BUTTON_DP, stopBtn to LOCK_BUTTON_DP),
            LayoutParams(LayoutParams.MATCH_PARENT, dp(LOCK_AVATAR_DP)))
    }

    private fun buildIsland() {
        val pad = dp(IslandStyle.PADDING_DP)
        setPadding(pad, pad, pad, 0)
        // The waveform takes the iPhone card's top-right place (its info button).
        val top = infoRow(ISLAND_AVATAR_DP)
        top.addView(wave, LayoutParams(dp(WAVE_WIDTH_DP), dp(WAVE_HEIGHT_DP)))
        addView(top, LayoutParams(LayoutParams.MATCH_PARENT, dp(ISLAND_AVATAR_DP)))

        // The buttons spread across the card, as the iPhone's row does: first and last on the edges.
        val buttons = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        listOf(shareBtn, micBtn, stopBtn).forEachIndexed { index, button ->
            if (index > 0) buttons.addView(View(context), LayoutParams(0, 1, 1f))
            buttons.addView(button, LayoutParams(dp(ISLAND_BUTTON_DP), dp(ISLAND_BUTTON_DP)))
        }
        addView(buttons, LayoutParams(LayoutParams.MATCH_PARENT, dp(ISLAND_BUTTON_DP)).apply { topMargin = dp(ROW_GAP_DP) })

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

        val icon = activity.pics["taku"] ?: activity.pics[IslandActivity.APP_PIC]
        if (icon != null) avatar.setImageIcon(icon)

        titleView.text = activity.title
        updateTimerText()
        mainHandler.removeCallbacks(tick)
        if (isAttachedToWindow && connectedAtMs > 0L) mainHandler.postDelayed(tick, 1_000L)

        if (!lockScreen) {
            wave.setState(level, speaking, muted)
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
        timerView.text = formatDuration(connectedAtMs, System.currentTimeMillis())
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (connectedAtMs > 0L) {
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
        else IslandStyle.PADDING_DP + ISLAND_AVATAR_DP + ROW_GAP_DP + ISLAND_BUTTON_DP + HANDLE_AREA_DP)

    fun state(): JSONObject = JSONObject()
        .put("lockScreen", lockScreen)
        .put("connectedAt", connectedAtMs)
        .put("title", titleView.text.toString())
        .put("duration", timerView.text.toString())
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
        private const val LOCK_BUTTON_DP = 44
        private const val ISLAND_AVATAR_DP = 48
        private const val ISLAND_BUTTON_DP = 52
        private const val INFO_GAP_DP = 12
        private const val BUTTON_GAP_DP = 12
        private const val ROW_GAP_DP = 16
        private const val HANDLE_AREA_DP = 20
        private const val WAVE_WIDTH_DP = 44
        private const val WAVE_HEIGHT_DP = 24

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
                val wobble = if (active) (0.5f + 0.5f * sin(phase + i * 0.9f)) else 0.12f
                val amp = (0.18f + (0.25f + 0.75f * level) * wobble) * weights[i]
                val h = (height * amp).coerceIn(barW, height * 0.86f)
                canvas.drawRoundRect(RectF(x, cy - h * 0.5f, x + barW, cy + h * 0.5f), barW * 0.5f, barW * 0.5f, paint)
                x += barW + gap
            }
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
            fillPaint.color = fg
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

        private companion object {
            const val HANGUP = 0xFFF14E42.toInt()
            /** main/foreground. */
            const val FOREGROUND = 0xFF1B1B1B.toInt()
        }
    }
}
