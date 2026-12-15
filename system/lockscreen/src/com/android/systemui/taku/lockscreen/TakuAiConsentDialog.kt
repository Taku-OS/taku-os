package com.android.systemui.taku.lockscreen

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The consent question of an AI action, as a centred alert over the lock screen, like an iPhone's
 * permission alert: the title naming the app and what is allowed, what is sent and what else Allow
 * changes, then "Don't allow" and "Allow" side by side. It is modal: the lock screen behind is dimmed
 * and takes no touches until the user answers. The card it belongs to waits with a still AI box.
 *
 * Colours are the lock screen's own tokens (the cards' Figma variables): surface `surface/900`
 * (white 92 %), title `content/900`, message `content/700`, secondary button `content/200` with
 * `main/foreground` text, primary button `main/foreground` with white text; corners `rounded/3xl`.
 */
class TakuAiConsentDialog(context: Context) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val title = text(TakuLockscreenFonts.hankenGroteskMedium, 18f, 1.55f, INK_900)
    private val message = text(TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_700)
    private val deny = button(primary = false)
    private val allow = button(primary = true)
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(SURFACE)
            cornerRadius = dp(CORNER_DP)
        }
        val pad = dp(24f).toInt()
        setPadding(pad, pad, pad, dp(20f).toInt())
        elevation = dp(8f)
        isClickable = true
    }

    /** The notification key of the run being asked about, or null when hidden. */
    var key: String? = null
        private set

    init {
        background = ColorDrawable(SCRIM)
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        accessibilityPaneTitle = ""
        panel.addView(title)
        panel.addView(message, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f).toInt() })
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(deny, LinearLayout.LayoutParams(0, dp(BUTTON_DP).toInt(), 1f))
        row.addView(allow, LinearLayout.LayoutParams(0, dp(BUTTON_DP).toInt(), 1f).apply { marginStart = dp(8f).toInt() })
        panel.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20f).toInt() })
        addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            val side = dp(SIDE_DP).toInt()
            marginStart = side
            marginEnd = side
        })
    }

    /** Asks about run [runKey]; [onAnswer] gets true for Allow. Showing the same run again keeps it as is. */
    fun show(runKey: String, titleText: CharSequence, messageText: CharSequence, onAnswer: (Boolean) -> Unit) {
        title.text = titleText
        message.text = messageText
        deny.text = TakuAiStrings.dontAllow(context)
        allow.text = TakuAiStrings.allow(context)
        deny.setOnClickListener { onAnswer(false) }
        allow.setOnClickListener { onAnswer(true) }
        accessibilityPaneTitle = titleText
        if (key == runKey && visibility == VISIBLE) return
        key = runKey
        bringToFront()
        visibility = VISIBLE
        // The iPhone alert's entrance: from slightly larger and transparent to rest.
        alpha = 0f
        panel.scaleX = ENTER_SCALE
        panel.scaleY = ENTER_SCALE
        animate().alpha(1f).setDuration(ENTER_MS).setInterpolator(EASE).start()
        panel.animate().scaleX(1f).scaleY(1f).setDuration(ENTER_MS).setInterpolator(EASE).start()
        announceForAccessibility(titleText)
    }

    fun dismiss() {
        if (visibility != VISIBLE) return
        key = null
        animate().alpha(0f).setDuration(EXIT_MS).setInterpolator(EASE).withEndAction {
            if (key == null) visibility = GONE
        }.start()
    }

    /** Modal: touches outside the panel do nothing, as with an iPhone alert. */
    override fun onTouchEvent(event: MotionEvent): Boolean = true

    private fun text(face: android.graphics.Typeface, sizeSp: Float, lineHeight: Float, color: Int) =
        TextView(context).apply {
            typeface = face
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setLineHeight(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp * lineHeight,
                resources.displayMetrics).toInt())
            letterSpacing = -0.01f
            includeFontPadding = false
            setTextColor(color)
            gravity = Gravity.START
        }

    private fun button(primary: Boolean) = TextView(context).apply {
        typeface = TakuLockscreenFonts.hankenGrotesk
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(if (primary) Color.WHITE else FOREGROUND)
        gravity = Gravity.CENTER
        setSingleLine(true)
        val shape = GradientDrawable().apply {
            setColor(if (primary) FOREGROUND else BUTTON_FILL)
            cornerRadius = dp(BUTTON_DP / 2f)
        }
        background = RippleDrawable(ColorStateList.valueOf(if (primary) PRESSED_ON_DARK else PRESSED), shape, null)
        isClickable = true
    }

    private fun dp(value: Float) = value * density

    companion object {
        const val CORNER_DP = 24f
        const val SIDE_DP = 40f
        const val BUTTON_DP = 48f
        const val ENTER_SCALE = 1.08f
        const val ENTER_MS = 220L
        const val EXIT_MS = 160L
        private val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
        private val SCRIM = Color.argb(0.32f, 0f, 0f, 0f)
        private val SURFACE = Color.argb(0.92f, 1f, 1f, 1f)
        private val INK_900 = Color.argb(0.92f, 0f, 0f, 0f)
        private val INK_700 = Color.argb(0.64f, 0f, 0f, 0f)
        private val BUTTON_FILL = Color.argb(0.08f, 0f, 0f, 0f)
        private val FOREGROUND = Color.rgb(0x1B, 0x1B, 0x1B)
        private val PRESSED = Color.argb(0.12f, 0f, 0f, 0f)
        private val PRESSED_ON_DARK = Color.argb(0.16f, 1f, 1f, 1f)
    }
}
