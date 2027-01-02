package org.agentos.design

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Checkable
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Which options are on after a tap: one always stays on in a single choice, any number in a multiple one. */
internal object SelectionRules {
    fun valid(selected: Set<Int>, count: Int, multiple: Boolean): Set<Int> {
        val present = selected.filter { it in 0 until count }.toSortedSet()
        return if (multiple) present else present.take(1).toSet()
    }

    fun tapped(selected: Set<Int>, index: Int, multiple: Boolean): Set<Int> = when {
        !multiple -> setOf(index)
        index in selected -> selected - index
        else -> selected + index
    }
}

/** Segments and filter chips are 36dp high in every language (raw in Figma, Memory / 01 Timeline); larger text makes them grow. */
private const val PILL_HEIGHT = TakuSpace.LARGE + TakuSpace.TIGHT

/**
 * Two to four views of the same place, one showing at a time ("Timeline / Collections"). The thumb slides
 * to the tapped segment and can be sent elsewhere midway. Segments share the width equally.
 */
class TakuSegmentedControl @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    fun interface OnSelectListener { fun onSelect(control: TakuSegmentedControl, index: Int) }

    /** Hears taps on another segment, not [select]. */
    var onSelectListener: OnSelectListener? = null
    var selectedIndex = 0
        private set
    private var thumb = TakuShapes.fill(context, 0, TakuRadius.FULL)
    private val position = EasedValue(this, EasedValue.TRAVEL_MS) { tintLabels(); invalidate() }

    init {
        orientation = HORIZONTAL
        setWillNotDraw(false)
        val inset = TakuTheme.dpInt(context, TakuSpace.TIGHT)
        setPadding(inset, inset, inset, inset)
        refresh()
    }

    @JvmOverloads
    fun setSegments(labels: List<CharSequence>, selected: Int = 0) {
        removeAllViews()
        labels.forEachIndexed { index, label ->
            addView(Segment(context, index, labels.size).apply {
                text = label
                isEnabled = this@TakuSegmentedControl.isEnabled
                setOnClickListener {
                    if (index == selectedIndex) return@setOnClickListener
                    select(index)
                    onSelectListener?.onSelect(this@TakuSegmentedControl, index)
                }
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = TakuTheme.dpInt(context, TakuSpace.TIGHT)
            })
        }
        select(selected.coerceIn(0, maxOf(0, labels.lastIndex)), animate = false)
        refresh()
    }

    /** Shows segment [index] without telling the listener. */
    @JvmOverloads
    fun select(index: Int, animate: Boolean = true) {
        require(index in 0 until maxOf(1, childCount)) { "No segment $index of $childCount" }
        selectedIndex = index
        for (i in 0 until childCount) getChildAt(i).isSelected = i == index
        position.moveTo(index.toFloat(), animate)
    }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        background = TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.FULL)
        // Like a card, the thumb has nearly the track's color in the dark and is told apart by its lit edge.
        thumb = TakuShapes.fill(context, colors.backgroundsPrimary, TakuRadius.FULL, colors.separatorsCardEdge, TakuSize.DIVIDER)
        for (i in 0 until childCount) TakuTheme.text(getChildAt(i) as TextView, TakuText.LABEL_14)
        tintLabels()
    }

    /** Each label is as strong as the thumb is near it. */
    private fun tintLabels() {
        val colors = TakuTheme.colors(this)
        for (i in 0 until childCount) {
            val near = (1f - Math.abs(position.value - i)).coerceIn(0f, 1f)
            (getChildAt(i) as TextView).setTextColor(TakuColor.blend(colors.labelsSecondary, colors.labelsSolid, near))
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val from = getChildAt(floor(position.value).toInt()) ?: return
        val to = getChildAt(ceil(position.value).toInt()) ?: return
        val between = position.value - floor(position.value)
        thumb.setBounds(0, 0, from.width + ((to.width - from.width) * between).roundToInt(), from.height)
        val save = canvas.save()
        canvas.translate(from.left + (to.left - from.left) * between, from.top.toFloat())
        thumb.draw(canvas)
        canvas.restoreToCount(save)
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        for (i in 0 until childCount) getChildAt(i).isEnabled = enabled
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onDetachedFromWindow() { position.finish(); super.onDetachedFromWindow() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.collectionInfo = AccessibilityNodeInfo.CollectionInfo(1, childCount, false,
            AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_SINGLE)
    }

    private class Segment(context: Context, private val index: Int, private val count: Int) : TextView(context) {
        init {
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            minimumHeight = TakuTheme.dpInt(context, PILL_HEIGHT)
            val side = TakuTheme.dpInt(context, TakuSpace.SMALL)
            val vertical = TakuTheme.dpInt(context, TakuSpace.COMPACT)
            setPadding(side, vertical, side, vertical)
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); TakuViews.expandTouchTarget(this) }
        override fun drawableStateChanged() { super.drawableStateChanged(); TakuViews.stateAlpha(this) }
        override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            if (count > 1) info.collectionItemInfo = AccessibilityNodeInfo.CollectionItemInfo(0, 1, index, 1, false, isSelected)
        }
    }
}

/** A pill that is on or off, with an optional icon: the control fill when off, the primary action's when on. */
class TakuFilterChip @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    TextView(context, attrs, defStyleAttr), Checkable {
    fun interface OnCheckedChangeListener { fun onCheckedChanged(chip: TakuFilterChip, checked: Boolean) }

    var onCheckedChangeListener: OnCheckedChangeListener? = null
    var icon: TakuIcon? = null
        set(value) { field = value; refresh() }
    /** One of several that exclude each other; only changes what accessibility calls it. */
    internal var exclusive = false
    private var checked = false
    private val shape = TakuShapes.fill(context, 0, TakuRadius.FULL)
    private val emphasis = EasedValue(this, EasedValue.STATE_MS) { tint() }

    init {
        gravity = Gravity.CENTER
        isSingleLine = true
        isFocusable = true
        background = shape
        minimumHeight = TakuTheme.dpInt(context, PILL_HEIGHT)
        val side = TakuTheme.dpInt(context, TakuSpace.REGULAR)
        val vertical = TakuTheme.dpInt(context, TakuSpace.COMPACT)
        setPadding(side, vertical, side, vertical)
        compoundDrawablePadding = TakuTheme.dpInt(context, TakuSpace.COMPACT)
        setOnClickListener { toggle() }
        refresh()
    }

    override fun isChecked() = checked
    override fun toggle() = setChecked(!checked)
    override fun setChecked(value: Boolean) = setChecked(value, animate = true)

    fun setChecked(value: Boolean, animate: Boolean) {
        if (checked == value) return
        sync(value, animate)
        onCheckedChangeListener?.onCheckedChanged(this, value)
    }

    /** Shows [value] without telling the listener: for an owner bringing the chip in line with its own state. */
    internal fun sync(value: Boolean, animate: Boolean) {
        checked = value
        emphasis.moveTo(if (value) 1f else 0f, animate)
    }

    fun refresh() {
        TakuTheme.text(this, TakuText.LABEL_14)
        val glyph = icon?.let { TakuIcons.drawable(context, it, 0, TakuSize.BUTTON_ICON_COMPACT) }
        setCompoundDrawablesRelative(glyph, null, null, null)
        tint()
        updateAlpha()
    }

    private fun tint() {
        val colors = TakuTheme.colors(this)
        val foreground = TakuColor.blend(colors.labelsSecondary, colors.actionsPrimaryForeground, emphasis.value)
        shape.color = TakuColor.blend(colors.fillsControlBackground, colors.actionsPrimaryBackground, emphasis.value)
        setTextColor(foreground)
        compoundDrawablesRelative[0]?.setTint(foreground)
    }

    private fun updateAlpha() = TakuViews.stateAlpha(this)

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); updateAlpha() }
    override fun drawableStateChanged() { super.drawableStateChanged(); updateAlpha() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh(); TakuViews.expandTouchTarget(this) }
    override fun onDetachedFromWindow() { emphasis.finish(); super.onDetachedFromWindow() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }

    override fun getAccessibilityClassName(): CharSequence = (if (exclusive) RadioButton::class.java else CheckBox::class.java).name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        @Suppress("DEPRECATION") // setChecked(Int) needs API 36; the library supports 33.
        info.isChecked = checked
    }
}

/** One filter of a [TakuFilterBar]. */
class TakuFilter @JvmOverloads constructor(@JvmField val label: CharSequence, @JvmField val icon: TakuIcon? = null)

/**
 * A row of [TakuFilterChip]s that scrolls sideways when they do not fit, and brings a tapped one fully into
 * view. One filter is on at a time, or any number with [multiple]. The bar is as tall as a touch target,
 * so the pills have room above and below them; its side padding scrolls with the pills.
 */
class TakuFilterBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    HorizontalScrollView(context, attrs, defStyleAttr) {
    fun interface OnFilterChangeListener { fun onFilterChanged(bar: TakuFilterBar, selected: Set<Int>) }

    /** Hears taps that change the selection, not [select]. */
    var onFilterChangeListener: OnFilterChangeListener? = null
    var multiple = false
        set(value) { field = value; select(selected) }
    /** The indices of the filters that are on, in ascending order. */
    var selected: Set<Int> = emptySet()
        private set
    private val row = LinearLayout(context)

    init {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        clipToPadding = false
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.minimumHeight = TakuTheme.dpInt(context, TakuSize.TOUCH_TARGET)
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    fun setFilters(filters: List<TakuFilter>, selected: Set<Int>) {
        row.removeAllViews()
        filters.forEachIndexed { index, filter ->
            row.addView(TakuFilterChip(context).apply {
                text = filter.label
                icon = filter.icon
                isEnabled = this@TakuFilterBar.isEnabled
                setOnClickListener { tap(index) }
            }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) marginStart = TakuTheme.dpInt(context, TakuSpace.COMPACT)
            })
        }
        select(selected, animate = false)
    }

    /** Turns on exactly these filters without telling the listener; a single choice keeps the first. */
    @JvmOverloads
    fun select(indices: Set<Int>, animate: Boolean = true) {
        selected = SelectionRules.valid(indices, row.childCount, multiple)
        for (i in 0 until row.childCount) (row.getChildAt(i) as TakuFilterChip).apply {
            exclusive = !multiple
            sync(i in selected, animate)
        }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        for (i in 0 until row.childCount) row.getChildAt(i).isEnabled = enabled
    }

    private fun tap(index: Int) {
        reveal(row.getChildAt(index))
        val next = SelectionRules.tapped(selected, index, multiple)
        if (next == selected) return
        select(next)
        onFilterChangeListener?.onFilterChanged(this, selected)
    }

    /** Scrolls just enough to show [chip] and the edge of its neighbor, which says there is more. */
    private fun reveal(chip: View) {
        val peek = TakuTheme.dpInt(context, TakuSpace.LARGE)
        val view = width - paddingLeft - paddingRight
        val target = scrollX.coerceIn(minOf(chip.right + peek - view, chip.left - peek), chip.left - peek)
            .coerceIn(0, maxOf(0, row.width - view))
        if (ValueAnimator.areAnimatorsEnabled()) smoothScrollTo(target, 0) else scrollTo(target, 0)
    }
}

/** What [TakuCheckBox] and [TakuRadioButton] share: a 24dp mark that eases between off and on. */
abstract class TakuCheckMark internal constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) :
    View(context, attrs, defStyleAttr), Checkable {
    fun interface OnCheckedChangeListener { fun onCheckedChanged(mark: TakuCheckMark, checked: Boolean) }

    /** Hears every change, from a tap or from code. */
    var onCheckedChangeListener: OnCheckedChangeListener? = null
    private var checked = false
    private val progress = EasedValue(this, EasedValue.STATE_MS) { invalidate() }

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener { toggle() }
    }

    override fun isChecked() = checked
    override fun toggle() = setChecked(!checked)
    override fun setChecked(value: Boolean) = setChecked(value, animate = true)

    fun setChecked(value: Boolean, animate: Boolean) {
        if (checked == value) return
        checked = value
        progress.moveTo(if (value) 1f else 0f, animate)
        updateAlpha()
        onCheckedChangeListener?.onCheckedChanged(this, value)
    }

    /** Draws the mark [on] of the way from off (0) to on (1) in a square of [size] pixels. */
    internal abstract fun drawMark(canvas: Canvas, colors: TakuColors, size: Float, on: Float)

    override fun onDraw(canvas: Canvas) = drawMark(canvas, TakuTheme.colors(this), width.toFloat(), progress.value)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = TakuTheme.dpInt(context, TakuSize.ICON)
        setMeasuredDimension(size, size)
    }

    internal open fun updateAlpha() = TakuViews.stateAlpha(this)

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); updateAlpha(); invalidate() }
    override fun drawableStateChanged() { super.drawableStateChanged(); updateAlpha() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); TakuViews.expandTouchTarget(this) }
    override fun onDetachedFromWindow() { progress.finish(); super.onDetachedFromWindow() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); invalidate() }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        @Suppress("DEPRECATION") // setChecked(Int) needs API 36; the library supports 33.
        info.isChecked = checked
    }
}

/**
 * The square mark of a multiple choice (Figma Checkbox 1748:116): an outline when off, the primary icon
 * color with a check when on, and a dash on the control fill when it is off and cannot be changed.
 */
class TakuCheckBox @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    TakuCheckMark(context, attrs, defStyleAttr) {
    override fun drawMark(canvas: Canvas, colors: TakuColors, size: Float, on: Float) {
        val extent = size.toInt()
        if (!isEnabled && !isChecked) {
            box(canvas, extent, TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.SMALL))
            box(canvas, extent, TakuIcons.drawable(context, TakuIcon.CHECKBOX_DISABLED_GLYPH, colors.dotMatrixTrendOpacity24, TakuSize.ICON))
            return
        }
        if (on < 1f) faded(canvas, size, 1f - on) {
            box(canvas, extent, TakuShapes.fill(context, 0, TakuRadius.SMALL, colors.labelsQuaternary, TakuSpace.EXTRA_TIGHT))
        }
        if (on > 0f) faded(canvas, size, on) {
            val scale = START_SCALE + (1f - START_SCALE) * on
            canvas.scale(scale, scale, size / 2f, size / 2f)
            box(canvas, extent, TakuShapes.fill(context, colors.iconsPrimary, TakuRadius.SMALL))
            box(canvas, extent, TakuIcons.drawable(context, TakuIcon.CHECKBOX_CHECKED_GLYPH, colors.backgroundsPrimary, TakuSize.ICON))
        }
    }

    private fun box(canvas: Canvas, extent: Int, drawable: android.graphics.drawable.Drawable?) {
        drawable?.setBounds(0, 0, extent, extent)
        drawable?.draw(canvas)
    }

    private inline fun faded(canvas: Canvas, size: Float, opacity: Float, draw: () -> Unit) {
        val save = if (opacity < 1f) canvas.saveLayerAlpha(0f, 0f, size, size, (opacity * 255).roundToInt()) else canvas.save()
        draw()
        canvas.restoreToCount(save)
    }

    /** The dash already says it cannot be changed; only a checked box dims. */
    override fun updateAlpha() = TakuViews.stateAlpha(this, disabledAlpha = if (isChecked) TakuOpacity.DISABLED else 1f)

    override fun getAccessibilityClassName(): CharSequence = CheckBox::class.java.name

    private companion object { const val START_SCALE = 0.8f }
}

/**
 * The round mark of a single choice: its ring thickens into the brand color when chosen. A tap only turns
 * it on; the group that owns it turns the others off.
 */
class TakuRadioButton @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    TakuCheckMark(context, attrs, defStyleAttr) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun toggle() { if (!isChecked) setChecked(true) }

    override fun drawMark(canvas: Canvas, colors: TakuColors, size: Float, on: Float) {
        val off = TakuTheme.dp(context, TakuSpace.EXTRA_TIGHT)
        ring.strokeWidth = off + (TakuTheme.dp(context, TakuSpace.SMALL) - off) * on
        ring.color = TakuColor.blend(colors.labelsQuaternary, colors.accentsBrand, on)
        canvas.drawCircle(size / 2f, size / 2f, (size - ring.strokeWidth) / 2f, ring)
    }

    override fun getAccessibilityClassName(): CharSequence = RadioButton::class.java.name
}
