package org.taku.actionrecorder

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Official Taku OS 24dp vector glyphs used by Action Recorder. */
internal enum class RecorderGlyph(val resource: Int) {
    ADD(R.drawable.ic_taku_plus),
    PLAY(R.drawable.ic_taku_play),
    PAUSE(R.drawable.ic_taku_pause),
    STOP(R.drawable.ic_taku_stop),
    CHEVRON_UP(R.drawable.ic_taku_chevron_up),
    CHEVRON_DOWN(R.drawable.ic_taku_chevron_down),
    EDIT(R.drawable.ic_taku_edit),
    TRASH(R.drawable.ic_taku_trash),
    REFRESH(R.drawable.ic_taku_refresh),
    COPY(R.drawable.ic_taku_copy),
    CLOSE(R.drawable.ic_taku_close),
    BACK(R.drawable.ic_taku_arrow_left),
    DRAG_HANDLE(R.drawable.ic_taku_drag_handle),
    UNDO(R.drawable.ic_taku_undo),
    CHECK(R.drawable.ic_taku_check),
    PAGE_CHECK(R.drawable.ic_taku_check_circle),
    EYE(R.drawable.ic_taku_eye),
    HAND(R.drawable.ic_taku_hand),
    GUARD(R.drawable.ic_taku_error),
    TUNE(R.drawable.ic_taku_tune),
    CHEVRON_RIGHT(R.drawable.ic_taku_chevron_right),
    MORE_VERT(R.drawable.ic_taku_more_vert),
    STEPS(R.drawable.ic_taku_list_number),
    EXTERNAL(R.drawable.ic_taku_arrow_up_right_from_square),
    AI(R.drawable.ic_taku_ai_edit),
    SEND(R.drawable.ic_taku_send),
}

/**
 * Taku OS design tokens (`taku_colors.xml` + Space Grotesk / Hanken Grotesk) and refined
 * icon-button primitives for Action Recorder.
 */
internal class RecorderStyle(private val context: Context) {
    val ink = context.getColor(R.color.taku_text_primary)
    val muted = context.getColor(R.color.taku_text_secondary)
    val subtle = context.getColor(R.color.taku_content_600)
    val disabled = context.getColor(R.color.taku_content_400)
    val wall = context.getColor(R.color.taku_surface_page)
    val surface = context.getColor(R.color.taku_surface_card)
    val control = context.getColor(R.color.taku_surface_control)
    val controlHover = context.getColor(R.color.taku_surface_control_hover)
    val border = context.getColor(R.color.taku_border)
    val brand = context.getColor(R.color.taku_brand)
    val brandPressed = context.getColor(R.color.taku_brand_pressed)
    val success = context.getColor(R.color.taku_status_success)
    val successStrong = context.getColor(R.color.taku_status_success_strong)
    val successSurface = context.getColor(R.color.taku_status_success_surface)
    val sage = context.getColor(R.color.taku_sage)
    val peach = context.getColor(R.color.taku_peach)
    val error = context.getColor(R.color.taku_status_error)
    val errorSurface = context.getColor(R.color.taku_status_error_surface)

    val heading: Typeface = context.resources.getFont(R.font.space_grotesk_regular)
    val body: Typeface = context.resources.getFont(R.font.hanken_grotesk_regular)
    val medium: Typeface = context.resources.getFont(R.font.hanken_grotesk_medium)

    enum class IconTone { GHOST, SUBTLE, PRIMARY_INK, BRAND, DANGER, DANGER_GHOST }

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    fun shape(color: Int, radiusDp: Int, strokeColor: Int? = null, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(strokeDp), strokeColor)
        }

    fun ripple(fill: Int, radiusDp: Int, strokeColor: Int? = null): RippleDrawable {
        val highlight = when (fill) {
            ink, brand -> 0x33FFFFFF
            else -> border
        }
        return RippleDrawable(
            ColorStateList.valueOf(highlight),
            shape(fill, radiusDp, strokeColor),
            shape(Color.WHITE, radiusDp),
        )
    }

    fun displayTitle(value: CharSequence, sizeSp: Float = 26f) = TextView(context).apply {
        text = value
        textSize = sizeSp
        typeface = heading
        letterSpacing = -0.01f
        setTextColor(ink)
    }

    fun sectionLabel(value: CharSequence) = TextView(context).apply {
        text = value
        textSize = 13f
        typeface = medium
        setTextColor(subtle)
        isAccessibilityHeading = true
    }

    fun titleText(value: CharSequence, sizeSp: Float = 17f) = TextView(context).apply {
        text = value
        textSize = sizeSp
        typeface = medium
        setTextColor(ink)
    }

    fun bodyText(value: CharSequence, sizeSp: Float = 15f, color: Int = ink) = TextView(context).apply {
        text = value
        textSize = sizeSp
        typeface = body
        setTextColor(color)
    }

    fun metaText(value: CharSequence, color: Int = muted) = TextView(context).apply {
        text = value
        textSize = 13f
        typeface = body
        setTextColor(color)
    }

    fun card(paddingDp: Int = 16): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(surface, 16, border)
        val p = dp(paddingDp)
        setPadding(p, p, p, p)
    }

    fun hairline(): View = View(context).apply {
        setBackgroundColor(border)
    }

    fun dot(color: Int, sizeDp: Int = 8): View = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    fun pillBadge(label: CharSequence, fill: Int, fg: Int): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        typeface = medium
        setTextColor(fg)
        background = shape(fill, 999)
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }

    /**
     * Refined minimalist Taku OS icon button: 48dp accessible touch target with a visually
     * delicate 36dp circular/squircle surface (via 6dp inset) and a centered 18dp tinted glyph.
     */
    fun iconButton(
        glyph: RecorderGlyph,
        label: CharSequence,
        tone: IconTone = IconTone.GHOST,
        onClick: () -> Unit,
    ): ImageButton {
        val (bg, fg, stroke) = when (tone) {
            IconTone.GHOST -> Triple(Color.TRANSPARENT, muted, null)
            IconTone.SUBTLE -> Triple(control, ink, border)
            IconTone.PRIMARY_INK -> Triple(ink, surface, null)
            IconTone.BRAND -> Triple(brand, surface, null)
            IconTone.DANGER -> Triple(errorSurface, error, null)
            IconTone.DANGER_GHOST -> Triple(Color.TRANSPARENT, error, null)
        }
        val radiusDp = when (tone) {
            IconTone.GHOST, IconTone.DANGER_GHOST -> 12
            else -> 18
        }
        val inset = dp(6)
        return ImageButton(context).apply {
            setImageResource(glyph.resource)
            imageTintList = ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(disabled, fg),
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = InsetDrawable(ripple(bg, radiusDp, stroke), inset)
            // Must be set AFTER background so InsetDrawable padding does not override icon inset.
            val pad = dp(15)
            setPadding(pad, pad, pad, pad)
            contentDescription = label
            tooltipText = label
            setOnClickListener { onClick() }
        }
    }

    /**
     * Compact icon + caption toolbar item for the Record screen's bottom dock.
     */
    fun dockTool(
        glyph: RecorderGlyph,
        shortLabel: CharSequence,
        accessibilityLabel: CharSequence,
        tone: IconTone = IconTone.GHOST,
        onClick: () -> Unit,
    ): LinearLayout {
        val (circleFill, iconTint, labelColor) = when (tone) {
            IconTone.PRIMARY_INK -> Triple(ink, surface, ink)
            IconTone.BRAND -> Triple(brand, surface, brand)
            IconTone.DANGER -> Triple(errorSurface, error, error)
            IconTone.SUBTLE -> Triple(control, ink, muted)
            else -> Triple(control, ink, muted)
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            minimumWidth = dp(48)
            minimumHeight = dp(56)
            background = ripple(Color.TRANSPARENT, 12)
            setPadding(dp(2), dp(6), dp(2), dp(6))
            contentDescription = accessibilityLabel
            tooltipText = accessibilityLabel

            val iconBox = ImageView(context).apply {
                setImageResource(glyph.resource)
                imageTintList = ColorStateList.valueOf(iconTint)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = shape(circleFill, 18)
                val p = dp(9)
                setPadding(p, p, p, p)
            }
            addView(iconBox, LinearLayout.LayoutParams(dp(36), dp(36)))

            val caption = TextView(context).apply {
                text = shortLabel
                textSize = 11f
                typeface = medium
                setTextColor(labelColor)
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, 0)
            }
            addView(caption, LinearLayout.LayoutParams(-2, -2))
            setOnClickListener { onClick() }
        }
    }
}
