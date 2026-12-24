package org.agentos.design

import android.content.Context
import android.content.res.Configuration
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** A 1dp separator in the separator color; it stretches with its parent. */
class TakuDivider @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    View(context, attrs, defStyleAttr) {
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), TakuTheme.dpInt(context, TakuSize.DIVIDER).coerceAtLeast(1))

    override fun onAttachedToWindow() { super.onAttachedToWindow(); setBackgroundColor(TakuTheme.colors(this).separatorsDefault) }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); setBackgroundColor(TakuTheme.colors(this).separatorsDefault) }
}

enum class TakuStatusTone { ACTIVE, IDLE, ERROR }

/** A connection status: a 6dp dot (green, tertiary or red) and a caption. */
class TakuStatusIndicator @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    private val dot = View(context)
    private val label = TextView(context)
    var tone = TakuStatusTone.ACTIVE
        set(value) { field = value; refresh() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val size = TakuTheme.dpInt(context, TakuSize.STATUS_DOT)
        addView(dot, LayoutParams(size, size).apply { marginEnd = TakuTheme.dpInt(context, TakuSpace.SMALL) })
        addView(label)
        refresh()
    }

    fun setText(text: CharSequence) { label.text = text; refresh() }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        val color = when (tone) {
            TakuStatusTone.ACTIVE -> colors.accentsGreen
            TakuStatusTone.ERROR -> colors.accentsRed
            TakuStatusTone.IDLE -> colors.labelsTertiary
        }
        dot.background = TakuShapes.fill(context, color, TakuRadius.FULL)
        TakuTheme.text(label, TakuText.CAPTION_12_COMPACT, colors.labelsTertiary)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}

/**
 * A titled settings card: rows on the tag-background fill, 24dp radius, 12dp inner side padding and a
 * divider between rows (never above the first or below the last). Add rows with [addRow].
 */
class TakuListGroup @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    private val title = TextView(context)
    private val card = LinearLayout(context)

    /** Overrides the card's single fill layer. Null follows the current theme. */
    var cardFillColor: Int? = null
        set(value) { field = value; refresh() }

    init {
        orientation = VERTICAL
        card.orientation = VERTICAL
        addView(title, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        })
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        title.visibility = GONE
        title.isAccessibilityHeading = true
        card.clipToOutline = true
        refresh()
    }

    fun setTitle(text: CharSequence?) {
        title.text = text
        title.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
    }

    /** Appends [row], preceded by a divider unless it is the first. */
    fun addRow(row: View) {
        if (card.childCount > 0) card.addView(TakuDivider(context), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun removeAllRows() = card.removeAllViews()

    fun refresh() {
        val colors = TakuTheme.colors(this)
        TakuTheme.text(title, TakuText.LABEL_16, colors.labelsPrimary)
        card.background = TakuShapes.fill(context, cardFillColor ?: colors.fillsTagBackground, TakuRadius.CARDS_AND_MENUS)
        val side = TakuTheme.dpInt(context, TakuSpace.REGULAR)
        card.setPadding(side, 0, side, 0)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}

/** Settings row types (Figma Mobile / Settings Row). */
enum class TakuListRowType { NAV, INFO, TOGGLE, SELECT, SECRET, ACTION, DESTRUCTIVE, EXTERNAL }

/**
 * One settings row: label and optional note on the left, the type's trailing content on the right
 * (value and chevron, toggle, check, masked value and eye, external arrow). Toggle rows take the
 * tap on the whole row; listen on [toggle].
 */
class TakuListRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    private val texts = LinearLayout(context)
    private val label = TextView(context)
    private val note = TextView(context)
    private val trailing = LinearLayout(context)
    private val value = TextView(context)
    private val icon = ImageView(context)
    @JvmField val toggle = TakuToggle(context)

    /** Optional minimum for rows that have supporting text. Long translations still expand. */
    var detailedMinimumHeightDp = TakuSize.LIST_ROW_MIN_HEIGHT
        set(value) { field = value; updateMinimumHeight() }

    private fun updateMinimumHeight() {
        val minimum = if (note.visibility == VISIBLE) detailedMinimumHeightDp else TakuSize.LIST_ROW_MIN_HEIGHT
        minimumHeight = TakuTheme.dpInt(context, maxOf(TakuSize.LIST_ROW_MIN_HEIGHT, minimum))
    }

    var type = TakuListRowType.NAV
        set(value) {
            field = value
            // A row that becomes a toggle shows the checked state it already has; no one switched it.
            if (value == TakuListRowType.TOGGLE) toggle.sync(checked)
            refresh()
        }
    /** Toggle rows: on or off. Select rows: whether this is the selected row. Secret rows: whether the value shows. */
    var checked = false
        set(value) { field = value; if (type == TakuListRowType.TOGGLE) toggle.setChecked(value, isAttachedToWindow); refresh() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        texts.orientation = VERTICAL
        texts.addView(label)
        texts.addView(note)
        note.visibility = GONE
        trailing.orientation = HORIZONTAL
        trailing.gravity = Gravity.CENTER_VERTICAL
        trailing.addView(value)
        trailing.addView(icon)
        trailing.addView(toggle)
        toggle.isClickable = false
        toggle.isFocusable = false
        toggle.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(trailing, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = TakuTheme.dpInt(context, TakuSpace.REGULAR)
        })
        super.setOnClickListener { if (type == TakuListRowType.TOGGLE) checked = !checked; click?.onClick(this) }
        refresh()
    }

    private var click: OnClickListener? = null
    override fun setOnClickListener(listener: OnClickListener?) { click = listener }

    fun setLabel(text: CharSequence) { label.text = text; refresh() }

    /** Changes only the trailing glyph, preserving the row's checked state and label. */
    fun setTrailingIconAlpha(alpha: Float) { icon.alpha = alpha }

    /** Supporting text under the label; it wraps and grows the row. */
    fun setNote(text: CharSequence?) {
        note.text = text
        note.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
        updateMinimumHeight()
    }

    /** The trailing value (nav, info, secret). Mask a secret before passing it. */
    fun setValue(text: CharSequence?) { value.text = text; refresh() }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        val vertical = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        setPadding(0, vertical, 0, vertical)
        updateMinimumHeight()
        TakuTheme.text(label, TakuText.BODY_16_24, if (type == TakuListRowType.DESTRUCTIVE) colors.labelsDestructive else colors.labelsPrimary)
        TakuTheme.text(note, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary)
        (note.layoutParams as LayoutParams?)?.topMargin = TakuTheme.dpInt(context, TakuSpace.TIGHT)
        TakuTheme.text(value, TakuText.BODY_16_24, if (type == TakuListRowType.SECRET) colors.labelsTertiary else colors.labelsSecondary)
        value.isSingleLine = true
        val showValue = !value.text.isNullOrEmpty() && type in setOf(TakuListRowType.NAV, TakuListRowType.INFO, TakuListRowType.SECRET)
        value.visibility = if (showValue) VISIBLE else GONE
        (value.layoutParams as LayoutParams?)?.marginEnd = TakuTheme.dpInt(context, TakuSpace.TIGHT)
        toggle.visibility = if (type == TakuListRowType.TOGGLE) VISIBLE else GONE
        toggle.size = TakuToggleSize.MEDIUM
        icon.visibility = VISIBLE
        when (type) {
            TakuListRowType.NAV -> TakuIcons.apply(icon, TakuIcon.CHEVRON_RIGHT, colors.iconsSecondary, TakuSize.LIST_ROW_NAV_ICON)
            TakuListRowType.EXTERNAL -> TakuIcons.apply(icon, TakuIcon.ARROW_TOP_RIGHT, colors.iconsPrimary, TakuSize.LIST_ROW_NAV_ICON)
            TakuListRowType.SELECT -> if (checked) TakuIcons.apply(icon, TakuIcon.CHECK, colors.iconsPrimary, TakuSize.LIST_ROW_SELECT_ICON)
                else icon.setImageDrawable(null)
            TakuListRowType.SECRET -> TakuIcons.apply(icon, if (checked) TakuIcon.EYE_ON else TakuIcon.EYE_OFF, colors.iconsTertiary, TakuSize.LIST_ROW_SELECT_ICON)
            else -> icon.visibility = GONE
        }
        val iconSize = TakuTheme.dpInt(context, if (type == TakuListRowType.SELECT || type == TakuListRowType.SECRET) TakuSize.LIST_ROW_SELECT_ICON else TakuSize.LIST_ROW_NAV_ICON)
        icon.layoutParams = (icon.layoutParams as LayoutParams? ?: LayoutParams(iconSize, iconSize)).apply { width = iconSize; height = iconSize }
        alpha = if (isEnabled) 1f else TakuOpacity.DISABLED
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); refresh() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }

    override fun getAccessibilityClassName(): CharSequence = when (type) {
        TakuListRowType.TOGGLE -> android.widget.Switch::class.java.name
        TakuListRowType.SELECT -> android.widget.RadioButton::class.java.name
        else -> android.widget.Button::class.java.name
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (type == TakuListRowType.TOGGLE || type == TakuListRowType.SELECT) {
            info.isCheckable = true
            @Suppress("DEPRECATION") // setChecked(Int) needs API 36; the library supports 33.
            info.isChecked = checked
        }
    }
}
