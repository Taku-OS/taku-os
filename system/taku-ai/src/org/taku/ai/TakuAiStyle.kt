package org.taku.ai

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

internal class TakuAiStyle(private val context: Context) {
    val wall = Color.parseColor("#F6F4EE")
    val card = Color.parseColor("#FFFFFF")
    val tabTrack = Color.parseColor("#EAE6DC")
    val obsidian = Color.parseColor("#161618")
    val obsidianElevated = Color.parseColor("#232327")
    val obsidianStroke = Color.parseColor("#2F2F35")
    val ink = Color.parseColor("#18181B")
    val muted = Color.parseColor("#67645E")
    val subtle = Color.parseColor("#8D8981")
    val accent = Color.parseColor("#FF5A1F")
    val accentSoft = Color.parseColor("#FFF0EA")
    val border = Color.parseColor("#E6E2D8")
    val chipBg = Color.parseColor("#EFECE4")
    val success = Color.parseColor("#1D7A46")
    val successSoft = Color.parseColor("#E7F5ED")
    val successBright = Color.parseColor("#34D399")
    val danger = Color.parseColor("#C62828")
    val dangerSoft = Color.parseColor("#FDECEC")
    val warn = Color.parseColor("#B45309")
    val warnSoft = Color.parseColor("#FEF3C7")

    val headingFont: Typeface = loadFont("/product/fonts/taku/SpaceGrotesk-Regular.ttf") ?: Typeface.DEFAULT_BOLD
    val bodyFont: Typeface = loadFont("/product/fonts/taku/HankenGrotesk-Regular.ttf") ?: Typeface.DEFAULT
    val mediumFont: Typeface = loadFont("/product/fonts/taku/HankenGrotesk-Medium.ttf") ?: Typeface.DEFAULT_BOLD

    fun dp(value: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics
    ).toInt()

    fun dp(value: Int): Int = dp(value.toFloat())

    fun rounded(fill: Int, radiusDp: Float, strokeColor: Int? = null, strokeWidthDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(strokeWidthDp).coerceAtLeast(1), strokeColor)
        }

    fun pill(
        label: String,
        bgColor: Int = chipBg,
        textColor: Int = ink,
        strokeColor: Int? = null,
        textSizeSp: Float = 12f,
        padH: Int = 11,
        padV: Int = 5,
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
        typeface = mediumFont
        gravity = Gravity.CENTER
        background = rounded(bgColor, 999f, strokeColor)
        setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

    fun cardContainer(padDp: Int = 16): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(card, 20f, border, 1f)
        setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp))
    }

    fun sectionLabel(title: String): TextView = TextView(context).apply {
        text = title.uppercase()
        setTextColor(muted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        letterSpacing = 0.08f
        typeface = mediumFont
        setPadding(dp(4), dp(14), dp(4), dp(8))
    }

    fun divider(): View = View(context).apply {
        setBackgroundColor(border)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
    }

    fun button(
        label: String,
        primary: Boolean = false,
        destructive: Boolean = false,
        compact: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 13f else 14f)
        typeface = mediumFont
        gravity = Gravity.CENTER
        val fill = when {
            primary -> accent
            destructive -> dangerSoft
            else -> chipBg
        }
        val fg = when {
            primary -> Color.WHITE
            destructive -> danger
            else -> ink
        }
        setTextColor(fg)
        background = rounded(fill, if (compact) 12f else 14f)
        setPadding(dp(if (compact) 13 else 16), dp(if (compact) 8 else 12), dp(if (compact) 13 else 16), dp(if (compact) 8 else 12))
        setOnClickListener { onClick() }
    }

    private fun loadFont(path: String): Typeface? {
        val file = File(path)
        return if (file.isFile) runCatching { Typeface.createFromFile(file) }.getOrNull() else null
    }
}
