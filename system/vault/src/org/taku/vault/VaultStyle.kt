package org.taku.vault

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

internal class VaultStyle(private val context: Context) {
    val wall = Color.parseColor("#F1F1F3")
    val card = Color.parseColor("#FFFFFF")
    val ink = Color.parseColor("#1B1B1B")
    val muted = Color.parseColor("#686870")
    val accent = Color.parseColor("#FF5A1F")
    val accentSoft = Color.parseColor("#FFF0EA")
    val border = Color.parseColor("#E3E3E7")
    val chipBg = Color.parseColor("#ECECEF")
    val success = Color.parseColor("#1D7A46")
    val successSoft = Color.parseColor("#E8F5EE")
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
        padH: Int = 12,
        padV: Int = 6,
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
        background = rounded(card, 18f, border, 1f)
        setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp))
    }

    fun divider(): View = View(context).apply {
        setBackgroundColor(border)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
    }

    fun policyLabel(mode: String): String = when (mode) {
        VaultPolicyMode.NEVER_AGENT -> context.getString(R.string.vault_policy_never)
        VaultPolicyMode.CONFIRM_ALWAYS -> context.getString(R.string.vault_policy_confirm_always)
        VaultPolicyMode.CONFIRM_PER_ORIGIN -> context.getString(R.string.vault_policy_confirm_origin)
        VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> context.getString(R.string.vault_policy_auto)
        else -> mode
    }

    fun policyDescription(mode: String): String = when (mode) {
        VaultPolicyMode.NEVER_AGENT -> context.getString(R.string.vault_policy_never_desc)
        VaultPolicyMode.CONFIRM_ALWAYS -> context.getString(R.string.vault_policy_confirm_always_desc)
        VaultPolicyMode.CONFIRM_PER_ORIGIN -> context.getString(R.string.vault_policy_confirm_origin_desc)
        VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> context.getString(R.string.vault_policy_auto_desc)
        else -> ""
    }

    fun policyColors(mode: String): Pair<Int, Int> = when (mode) {
        VaultPolicyMode.NEVER_AGENT -> chipBg to muted
        VaultPolicyMode.CONFIRM_ALWAYS -> accentSoft to accent
        VaultPolicyMode.CONFIRM_PER_ORIGIN -> warnSoft to warn
        VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> successSoft to success
        else -> chipBg to muted
    }

    fun kindBadge(kind: String): Pair<String, Int> = when (kind) {
        VaultKind.LOGIN -> "KEY" to ink
        VaultKind.CARD -> "CARD" to accent
        VaultKind.TOTP -> "2FA" to success
        VaultKind.API_KEY -> "API" to Color.parseColor("#3949AB")
        VaultKind.IDENTITY -> "ID" to warn
        VaultKind.EPHEMERAL_OTP -> "OTP" to accent
        else -> "SEC" to ink
    }

    private fun loadFont(path: String): Typeface? = try {
        val file = File(path)
        if (file.isFile) Typeface.createFromFile(file) else null
    } catch (_: Exception) {
        null
    }
}
