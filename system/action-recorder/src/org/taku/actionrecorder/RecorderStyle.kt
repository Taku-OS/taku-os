package org.taku.actionrecorder

import android.content.Context
import android.content.res.Configuration
import android.graphics.PorterDuff
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonPaint
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColor
import org.agentos.design.TakuColors
import org.agentos.design.TakuDivider
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIconButton
import org.agentos.design.TakuIcons
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTextField
import org.agentos.design.TakuTextStyle
import org.agentos.design.TakuTheme
import org.agentos.design.TakuViews

/**
 * Action Recorder's glyphs: the design system's [TakuIcon] wherever one fits. The library has no
 * play, stop, refresh, undo, check-circle, hand, warning, tune, numbered-list or drag-grip glyph,
 * so those keep the app's own Material Symbols vectors (`res/drawable/ic_taku_*`).
 */
internal enum class RecorderGlyph(val icon: TakuIcon?, val resource: Int = 0) {
    ADD(TakuIcon.PLUS),
    PLAY(null, R.drawable.ic_taku_play),
    PAUSE(TakuIcon.PAUSE),
    STOP(null, R.drawable.ic_taku_stop),
    CHEVRON_UP(TakuIcon.CHEVRON_UP),
    CHEVRON_DOWN(TakuIcon.CHEVRON_DOWN),
    EDIT(TakuIcon.EDIT),
    TRASH(TakuIcon.TRASH),
    REFRESH(null, R.drawable.ic_taku_refresh),
    COPY(TakuIcon.COPY),
    CLOSE(TakuIcon.CLOSE),
    BACK(TakuIcon.ARROW_LEFT),
    DRAG_HANDLE(null, R.drawable.ic_taku_drag_handle),
    UNDO(null, R.drawable.ic_taku_undo),
    CHECK(TakuIcon.CHECK),
    PAGE_CHECK(null, R.drawable.ic_taku_check_circle),
    EYE(TakuIcon.EYE_ON),
    HAND(null, R.drawable.ic_taku_hand),
    GUARD(null, R.drawable.ic_taku_error),
    TUNE(null, R.drawable.ic_taku_tune),
    CHEVRON_RIGHT(TakuIcon.CHEVRON_RIGHT),
    MORE_VERT(TakuIcon.MORE),
    STEPS(null, R.drawable.ic_taku_list_number),
    EXTERNAL(TakuIcon.ARROW_TOP_RIGHT),
    AI(TakuIcon.AI),
    SEND(TakuIcon.ARROW_UP),
    ;

    /** The glyph tinted [color] at [sizeDp]: the library's drawable, else the app's vector. */
    fun drawable(context: Context, color: Int, sizeDp: Float): Drawable? {
        icon?.let { return TakuIcons.drawable(context, it, color, sizeDp) }
        val drawable = context.getDrawable(resource)?.mutate() ?: return null
        drawable.setTint(color)
        val size = TakuTheme.dpInt(context, sizeDp)
        drawable.setBounds(0, 0, size, size)
        return drawable
    }
}

/** Icon-button extent and glyph size per [TakuButtonSize] (Figma Icon Button 32 / 40 / 48). */
private fun TakuButtonSize.extentDp(): Float = when (this) {
    TakuButtonSize.COMPACT -> TakuSize.ICON_BUTTON_COMPACT
    TakuButtonSize.DEFAULT -> TakuSize.ICON_BUTTON_DEFAULT
    TakuButtonSize.COMFORTABLE -> TakuSize.ICON_BUTTON_COMFORTABLE
}

private fun TakuButtonSize.glyphDp(): Float = when (this) {
    TakuButtonSize.COMPACT -> TakuSize.ICON_BUTTON_ICON_COMPACT
    TakuButtonSize.DEFAULT -> TakuSize.ICON_BUTTON_ICON_DEFAULT
    TakuButtonSize.COMFORTABLE -> TakuSize.ICON_BUTTON_ICON_COMFORTABLE
}

/**
 * The library's icon button for any [RecorderGlyph]. [TakuIconButton] only draws [TakuIcon]
 * glyphs, so app glyphs (and a button that switches between both, such as pause and resume) use
 * this: the same [TakuButtonPaint] hierarchy colors, smoothed circle, sizes and pressed opacity.
 */
internal class RecorderIconButton(context: Context) : ImageButton(context) {
    var hierarchy = TakuButtonHierarchy.SECONDARY
        set(value) { field = value; refresh() }
    var size = TakuButtonSize.DEFAULT
        set(value) { field = value; refresh() }
    var glyph = RecorderGlyph.PLAY
        set(value) { field = value; refresh() }

    init { refresh() }

    fun refresh() {
        val paint = TakuButtonPaint.of(TakuTheme.colors(this), hierarchy, isEnabled, true)
        background = TakuShapes.fill(context, paint.fill, TakuRadius.FULL)
        setImageDrawable(glyph.drawable(context, paint.icon, size.glyphDp()))
        scaleType = ImageView.ScaleType.CENTER
        setPadding(0, 0, 0, 0)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val extent = MeasureSpec.makeMeasureSpec(TakuTheme.dpInt(context, size.extentDp()), MeasureSpec.EXACTLY)
        super.onMeasure(extent, extent)
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); refresh() }
    override fun drawableStateChanged() { super.drawableStateChanged(); TakuViews.stateAlpha(this, 1f) }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh(); TakuViews.expandTouchTarget(this) }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}

/** A tappable row or tile with the design system's pressed feedback (whole-control 0.8 opacity). */
internal open class PressableLayout(context: Context) : LinearLayout(context) {
    override fun drawableStateChanged() {
        super.drawableStateChanged()
        TakuViews.stateAlpha(this)
    }
}

/** Reads a [TakuTextField] like the plain EditText it replaced. */
internal val TakuTextField.text: Editable get() = editText.text

/**
 * Action Recorder's view helpers over the Taku design system (`org.agentos.design`): semantic
 * colors for the current appearance, text styles, spacing, radii, icon buttons and fields come
 * from the library. The few pieces it has no component for (status tags, the segmented mode
 * switch, multi-line fields, the dock tools) are composed here from its tokens.
 */
internal class RecorderStyle(private val context: Context) {
    /** Colors for the context's appearance; rebuild the style when night mode changes. */
    val colors: TakuColors = TakuTheme.colors(context)
    val dark: Boolean = TakuTheme.isDark(context)

    /** The live screen viewer stage stays dark in both appearances, like a video surface. */
    val stage: TakuColors = TakuColors.DARK

    enum class Tone { NEUTRAL, MUTED, BRAND, POSITIVE, CRITICAL, WARNING }

    fun dp(value: Float): Int = TakuTheme.dpInt(context, value)

    fun dp(value: Int): Int = dp(value.toFloat())

    fun text(value: CharSequence, style: TakuTextStyle, color: Int) = TextView(context).apply {
        text = value
        TakuTheme.text(this, style, color)
    }

    /** The launcher page title (Labels/Solid). */
    fun pageTitle(value: CharSequence) = text(value, TakuText.TITLE_28, colors.labelsSolid)

    /** Space Grotesk display text for recording and countdown states; no title-casing of dynamic text. */
    fun displayTitle(value: CharSequence, style: TakuTextStyle = TakuText.TITLE_24_COMPACT) =
        text(value, style, colors.labelsSolid)

    /** A section header, as a settings group title (Label/16, Labels/Primary). */
    fun sectionLabel(value: CharSequence) = text(value, TakuText.LABEL_16, colors.labelsPrimary).apply {
        isAccessibilityHeading = true
    }

    fun titleText(value: CharSequence, style: TakuTextStyle = TakuText.LABEL_16) =
        text(value, style, colors.labelsPrimary)

    fun bodyText(value: CharSequence, style: TakuTextStyle = TakuText.BODY_16_24, color: Int = colors.labelsPrimary) =
        text(value, style, color)

    fun metaText(value: CharSequence, color: Int = colors.labelsSecondary) =
        text(value, TakuText.BODY_14_COMPACT, color)

    /**
     * Structured values (JSON) in the bundled JetBrains Mono at Body/12: the library ships the face
     * but has no monospaced text style.
     */
    fun monoText(value: CharSequence, color: Int = colors.labelsPrimary) = text(value, TakuText.BODY_12, color).apply {
        typeface = context.resources.getFont(R.font.jetbrains_mono_regular)
    }

    /** A content card: the settings-group card (Fills/Tag Background, radius 24, no border). */
    fun card(padding: Float = TakuSpace.STANDARD): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBackground()
        val p = dp(padding)
        setPadding(p, p, p, p)
    }

    /** The card fill; a failing step is outlined in Labels/Destructive. */
    fun cardBackground(highlighted: Boolean = false): Drawable = TakuShapes.fill(
        context,
        colors.fillsTagBackground,
        TakuRadius.CARDS_AND_MENUS,
        if (highlighted) colors.labelsDestructive else 0,
        if (highlighted) TakuSize.DIVIDER else 0f,
    )

    /** A card lifted while it is dragged: the same fill made opaque over the page, outlined. */
    fun liftedCardBackground(highlighted: Boolean): Drawable = TakuShapes.fill(
        context,
        TakuColor.over(colors.fillsTagBackground, colors.backgroundsPrimary),
        TakuRadius.CARDS_AND_MENUS,
        if (highlighted) colors.labelsDestructive else colors.labelsPrimary,
        2 * TakuSize.DIVIDER,
    )

    /** Inset content inside a card (traces, nested flow blocks, structured values). */
    fun insetBackground(): Drawable =
        TakuShapes.fill(context, colors.fillsInsetContentBackground, TakuRadius.MEDIUM_ELEMENTS)

    fun divider(): View = TakuDivider(context)

    fun dividerParams(top: Float = 0f, bottom: Float = 0f) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }

    /** A status dot (Status Indicator dot: 6dp, accent colors). */
    fun dot(color: Int): View = View(context).apply {
        background = TakuShapes.fill(context, color, TakuRadius.FULL)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun dotParams(marginEnd: Float = TakuSpace.SMALL) =
        LinearLayout.LayoutParams(dp(TakuSize.STATUS_DOT), dp(TakuSize.STATUS_DOT)).apply { this.marginEnd = dp(marginEnd) }

    fun toneColor(tone: Tone): Int? = when (tone) {
        Tone.BRAND -> colors.accentsBrand
        Tone.POSITIVE -> colors.accentsGreen
        Tone.CRITICAL -> colors.accentsRed
        Tone.WARNING -> colors.accentsYellow
        Tone.NEUTRAL, Tone.MUTED -> null
    }

    /**
     * A small status or kind tag: control-fill pill, optional tone dot and Label/12. The library has
     * no tag or badge component, so it is composed from the Status Indicator dot and tokens.
     */
    fun tag(label: CharSequence, tone: Tone = Tone.NEUTRAL): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.FULL)
        setPadding(dp(TakuSpace.SMALL), dp(TakuSpace.TIGHT), dp(TakuSpace.SMALL), dp(TakuSpace.TIGHT))
        toneColor(tone)?.let { addView(dot(it), dotParams(TakuSpace.COMPACT)) }
        val fg = when (tone) {
            Tone.CRITICAL -> colors.labelsDestructive
            Tone.MUTED -> colors.labelsTertiary
            else -> colors.labelsPrimary
        }
        addView(text(label, TakuText.LABEL_12, fg))
    }

    /**
     * The library's icon button ([TakuIconButton], or [RecorderIconButton] for app glyphs). With
     * [destructiveGlyph] a tertiary button draws its glyph in Icons/Destructive (the same in both
     * appearances): the library has no destructive tertiary icon button.
     */
    fun iconButton(
        glyph: RecorderGlyph,
        label: CharSequence,
        hierarchy: TakuButtonHierarchy = TakuButtonHierarchy.TERTIARY,
        destructiveGlyph: Boolean = false,
        size: TakuButtonSize = TakuButtonSize.DEFAULT,
        onClick: (() -> Unit)? = null,
    ): ImageButton {
        val icon = glyph.icon
        val button: ImageButton = if (icon != null) {
            TakuIconButton(context).apply {
                this.hierarchy = hierarchy
                this.size = size
                this.icon = icon
            }
        } else {
            RecorderIconButton(context).apply {
                this.hierarchy = hierarchy
                this.size = size
                this.glyph = glyph
            }
        }
        if (destructiveGlyph) button.setColorFilter(colors.iconsDestructive, PorterDuff.Mode.SRC_IN)
        button.contentDescription = label
        button.tooltipText = label
        if (onClick != null) button.setOnClickListener { onClick() }
        return button
    }

    /**
     * Holds [view] centered in a [sizeDp] square that forwards its touches to it: the library
     * extends a control's touch target through its parent, so each control gets its own parent
     * and keeps the touch area it had (48dp in the app, the overlay's own sizes there).
     */
    fun slot(view: View, sizeDp: Float = TakuSize.TOUCH_TARGET): FrameLayout = FrameLayout(context).apply {
        addView(view, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    /** An icon button in its 48dp touch slot. */
    fun action(
        glyph: RecorderGlyph,
        label: CharSequence,
        hierarchy: TakuButtonHierarchy = TakuButtonHierarchy.TERTIARY,
        destructiveGlyph: Boolean = false,
        onClick: () -> Unit,
    ): FrameLayout = slot(iconButton(glyph, label, hierarchy, destructiveGlyph, onClick = onClick))

    /** A decorative icon in the icon-button style, inside a row that takes the tap itself. */
    fun iconBadge(glyph: RecorderGlyph, label: CharSequence?, hierarchy: TakuButtonHierarchy): ImageButton =
        iconButton(glyph, label ?: "", hierarchy).apply {
            isClickable = false
            isFocusable = false
            tooltipText = null
            if (label == null) {
                contentDescription = null
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }

    /** A pill text button ([TakuButton]). */
    fun button(
        label: CharSequence,
        hierarchy: TakuButtonHierarchy,
        size: TakuButtonSize = TakuButtonSize.COMPACT,
        onClick: () -> Unit,
    ): TakuButton = TakuButton(context).apply {
        text = label
        this.hierarchy = hierarchy
        this.size = size
        setOnClickListener { onClick() }
    }

    /**
     * Compact icon + caption tool for the Record screen's dock: the library's icon button with a
     * Label/12 caption; the library has no toolbar item.
     */
    fun dockTool(
        glyph: RecorderGlyph,
        shortLabel: CharSequence,
        accessibilityLabel: CharSequence,
        hierarchy: TakuButtonHierarchy = TakuButtonHierarchy.SECONDARY,
        onClick: () -> Unit,
    ): LinearLayout = PressableLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = true
        isFocusable = true
        minimumWidth = dp(TakuSize.TOUCH_TARGET)
        setPadding(dp(TakuSpace.EXTRA_TIGHT), dp(TakuSpace.COMPACT), dp(TakuSpace.EXTRA_TIGHT), dp(TakuSpace.COMPACT))
        contentDescription = accessibilityLabel
        tooltipText = accessibilityLabel
        addView(iconBadge(glyph, null, hierarchy), LinearLayout.LayoutParams(-2, -2))
        val emphasized = hierarchy == TakuButtonHierarchy.PRIMARY || hierarchy == TakuButtonHierarchy.ATTENTION
        addView(
            text(shortLabel, TakuText.LABEL_12, if (emphasized) colors.labelsPrimary else colors.labelsSecondary).apply {
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(TakuSpace.TIGHT), 0, 0)
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        setOnClickListener { onClick() }
    }

    /**
     * The Record / Explore switch: the library has no segmented control, so its track is the
     * control fill and the selected segment a Primary button, the other Tertiary.
     */
    fun segmentTrack(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.FULL)
        val p = dp(TakuSpace.TIGHT)
        setPadding(p, p, p, p)
    }

    fun segment(label: String, active: Boolean, onClick: () -> Unit): TakuButton =
        button(label, if (active) TakuButtonHierarchy.PRIMARY else TakuButtonHierarchy.TERTIARY, TakuButtonSize.DEFAULT, onClick).apply {
            isSelected = active
        }

    /**
     * A single-line [TakuTextField]. Without an [inputType] the field keeps a plain EditText's
     * multi-line typing (Enter inserts a newline), as the dialogs' fields did.
     */
    fun textField(hint: CharSequence, value: CharSequence? = null, inputType: Int? = null): TakuTextField =
        TakuTextField(context).apply {
            if (inputType != null) editText.inputType = inputType else editText.setSingleLine(false)
            editText.hint = hint
            if (value != null) editText.setText(value)
        }

    /**
     * A multi-line text area for prompts and pasted JSON. The library's text field is single-line;
     * this uses its fill, type and colors with the multiline composer radius.
     */
    fun multilineField(hint: CharSequence, minLines: Int, maxLines: Int): EditText = EditText(context).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        this.minLines = minLines
        this.maxLines = maxLines
        gravity = Gravity.TOP or Gravity.START
        TakuTheme.text(this, TakuText.BODY_16_24, colors.labelsPrimary)
        setHintTextColor(colors.labelsPlaceholder)
        background = TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.MULTILINE_COMPOSER)
        val p = dp(TakuSpace.STANDARD)
        setPadding(p, dp(TakuSpace.REGULAR), p, dp(TakuSpace.REGULAR))
    }
}
