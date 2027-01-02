package org.agentos.design

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Checkable
import android.widget.ImageButton
import android.widget.TextView

/** Button hierarchies from Figma Buttons, plus the dialogs' destructive confirmation. */
enum class TakuButtonHierarchy { ATTENTION, PRIMARY, SECONDARY, TERTIARY, DESTRUCTIVE }

/** Button heights: 32, 40 and 48. */
enum class TakuButtonSize(internal val height: Float, internal val icon: Float, internal val iconButton: Float, internal val iconButtonIcon: Float) {
    COMPACT(TakuSize.BUTTON_COMPACT, TakuSize.BUTTON_ICON_COMPACT, TakuSize.ICON_BUTTON_COMPACT, TakuSize.ICON_BUTTON_ICON_COMPACT),
    DEFAULT(TakuSize.BUTTON_DEFAULT, TakuSize.BUTTON_ICON_DEFAULT, TakuSize.ICON_BUTTON_DEFAULT, TakuSize.ICON_BUTTON_ICON_DEFAULT),
    COMFORTABLE(TakuSize.BUTTON_COMFORTABLE, TakuSize.BUTTON_ICON_COMFORTABLE, TakuSize.ICON_BUTTON_COMFORTABLE, TakuSize.ICON_BUTTON_ICON_COMFORTABLE),
}

/** Container, label and icon colors of a hierarchy (Figma Buttons, Icon Context). */
class TakuButtonPaint internal constructor(@JvmField val fill: Int, @JvmField val label: Int, @JvmField val icon: Int) {
    companion object {
        @JvmStatic
        @JvmOverloads
        fun of(colors: TakuColors, hierarchy: TakuButtonHierarchy, enabled: Boolean, iconButton: Boolean = false): TakuButtonPaint {
            if (!enabled && hierarchy != TakuButtonHierarchy.DESTRUCTIVE) {
                val placeholder = if (iconButton) colors.labelsPlaceholder else colors.iconsPlaceholder
                return TakuButtonPaint(if (hierarchy == TakuButtonHierarchy.TERTIARY) 0 else colors.fillsTagBackground, colors.labelsPlaceholder, placeholder)
            }
            return when (hierarchy) {
                TakuButtonHierarchy.ATTENTION -> TakuButtonPaint(colors.actionsAttentionBackground, colors.actionsAttentionForeground, colors.iconsOnAttention)
                TakuButtonHierarchy.PRIMARY -> TakuButtonPaint(colors.actionsPrimaryBackground, colors.actionsPrimaryForeground, colors.iconsOnPrimary)
                TakuButtonHierarchy.DESTRUCTIVE -> TakuButtonPaint(colors.actionsDestructiveBackground, colors.labelsOnDestructive, colors.labelsOnDestructive)
                TakuButtonHierarchy.SECONDARY -> TakuButtonPaint(colors.fillsControlBackground, colors.labelsPrimary, if (iconButton) colors.labelsSolid else colors.iconsPrimary)
                TakuButtonHierarchy.TERTIARY -> TakuButtonPaint(0, colors.labelsPrimary, if (iconButton) colors.labelsSolid else colors.iconsPrimary)
            }
        }
    }
}

/** A pill text button: Attention, Primary, Secondary or Tertiary at 32, 40 or 48dp, with an optional icon. */
class TakuButton @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    TextView(context, attrs, defStyleAttr) {
    var hierarchy = TakuButtonHierarchy.PRIMARY
        set(value) { field = value; refresh() }
    var size = TakuButtonSize.DEFAULT
        set(value) { field = value; refresh() }
    var icon: TakuIcon? = null
        set(value) { field = value; refresh() }
    var iconAtEnd = false
        set(value) { field = value; refresh() }
    internal var wrapLabel = false
        set(value) {
            field = value
            maxLines = if (value) Int.MAX_VALUE else 1
            requestLayout()
        }

    init {
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        maxLines = 1
        refresh()
    }

    /** Restyles for the current appearance and state; components call it on attach and configuration change. */
    fun refresh() {
        val colors = TakuTheme.colors(this)
        val paint = TakuButtonPaint.of(colors, hierarchy, isEnabled)
        background = TakuShapes.fill(context, paint.fill, TakuRadius.FULL)
        TakuTheme.text(this, if (size == TakuButtonSize.COMPACT) TakuText.LABEL_14 else TakuText.LABEL_16_TALL, paint.label)
        val height = TakuTheme.dpInt(context, size.height)
        minHeight = height
        minimumHeight = height
        val padding = TakuTheme.dpInt(context, TakuSpace.REGULAR)
        setPadding(padding, 0, padding, 0)
        val glyph = icon?.let { TakuIcons.drawable(context, it, paint.icon, size.icon) }
        setCompoundDrawablesRelative(if (iconAtEnd) null else glyph, null, if (iconAtEnd) glyph else null, null)
        compoundDrawablePadding = TakuTheme.dpInt(context, TakuSpace.TIGHT)
        updateAlpha()
    }

    private fun updateAlpha() {
        alpha = when {
            !isEnabled && hierarchy == TakuButtonHierarchy.DESTRUCTIVE -> TakuOpacity.DISABLED
            isPressed -> TakuOpacity.PRESSED
            else -> 1f
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = TakuTheme.dpInt(context, size.height)
        super.onMeasure(widthMeasureSpec, if (wrapLabel) heightMeasureSpec
            else MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); refresh() }
    override fun drawableStateChanged() { super.drawableStateChanged(); updateAlpha() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh(); TakuViews.expandTouchTarget(this) }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
    override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name
}

/** A circular icon-only button in the same hierarchies and sizes as [TakuButton]. Set a content description. */
class TakuIconButton @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    ImageButton(context, attrs, defStyleAttr) {
    var hierarchy = TakuButtonHierarchy.SECONDARY
        set(value) { field = value; refresh() }
    var size = TakuButtonSize.DEFAULT
        set(value) { field = value; refresh() }
    var icon: TakuIcon = TakuIcon.ARROW_RIGHT
        set(value) { field = value; refresh() }
    /** Draws the icon at the size [size] gives it. Without it the icon is 24dp, which the screens already using this button are laid out for. */
    internal var fitsIcon = false
        set(value) { field = value; refresh() }

    init { refresh() }

    fun refresh() {
        val paint = TakuButtonPaint.of(TakuTheme.colors(this), hierarchy, isEnabled, iconButton = true)
        background = TakuShapes.fill(context, paint.fill, TakuRadius.FULL)
        if (fitsIcon) TakuIcons.fit(this, icon, paint.icon, size.iconButtonIcon, size.iconButton) else {
            TakuIcons.apply(this, icon, paint.icon, size.iconButtonIcon)
            setPadding(0, 0, 0, 0)
        }
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val extent = MeasureSpec.makeMeasureSpec(TakuTheme.dpInt(context, size.iconButton), MeasureSpec.EXACTLY)
        super.onMeasure(extent, extent)
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); refresh() }
    override fun drawableStateChanged() { super.drawableStateChanged(); alpha = if (isPressed) TakuOpacity.PRESSED else 1f }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh(); TakuViews.expandTouchTarget(this) }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}

/** Floating control sizes: 32, 40 and 50dp. */
enum class TakuFloatingSize(internal val extent: Float, internal val icon: Float) {
    SMALL(TakuSize.FLOATING_CONTROL_SMALL, TakuSize.FLOATING_CONTROL_ICON_SMALL),
    MEDIUM(TakuSize.FLOATING_CONTROL_MEDIUM, TakuSize.FLOATING_CONTROL_ICON_MEDIUM),
    LARGE(TakuSize.FLOATING_CONTROL_LARGE, TakuSize.FLOATING_CONTROL_ICON_LARGE),
}

/**
 * How a floating control is filled. GLASS follows the appearance; SOLID is a near-white disc in both
 * appearances, as Figma pins it to light; PRIMARY is the opaque primary action (the "+" over a list):
 * dark with a light glyph, and the reverse in the dark appearance.
 */
enum class TakuFloatingStyle { GLASS, SOLID, PRIMARY }

/** A round floating action over content (voice input, header actions, new item), filled per [style]. */
class TakuFloatingControl @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    ImageButton(context, attrs, defStyleAttr) {
    var style = TakuFloatingStyle.GLASS
        set(value) { field = value; refresh() }
    /** Shorthand for [style]: SOLID when true, GLASS when false. */
    var solid: Boolean
        get() = style == TakuFloatingStyle.SOLID
        set(value) { style = if (value) TakuFloatingStyle.SOLID else TakuFloatingStyle.GLASS }
    var size = TakuFloatingSize.MEDIUM
        set(value) { field = value; refresh() }
    var icon: TakuIcon = TakuIcon.PLUS
        set(value) { field = value; refresh() }
    /** A brand dot at the top end: something behind this control is new. */
    internal var badged = false
        set(value) { field = value; invalidate() }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG)
    private var finish: FloatingControlFinish? = null

    init { refresh() }

    fun refresh() {
        val colors = if (solid) TakuColors.LIGHT else TakuTheme.colors(this)
        background = when (style) {
            TakuFloatingStyle.SOLID -> TakuShapes.fill(context, colors.backgroundsTranslucentPrimary, TakuRadius.FULL)
            TakuFloatingStyle.PRIMARY -> TakuShapes.fill(context, colors.actionsPrimaryBackground, TakuRadius.FULL)
            TakuFloatingStyle.GLASS -> TakuGlassDrawable(this, TakuGlassPreset.SOFT, colors.glassFloatingControlSurface, colors, TakuRadius.FULL).apply {
                // Keep the lens. The circular finish supplies the two reflections instead of panel lighting.
                glass.rim = 0
                glass.highlight = 0
                glass.rimWidth = 0f
            }
        }
        finish = if (style == TakuFloatingStyle.GLASS) FloatingControlFinish(context, colors) else null
        badge.color = colors.accentsBrand
        TakuIcons.fit(this, icon, if (style == TakuFloatingStyle.PRIMARY) colors.iconsOnPrimary else colors.labelsSolid, size.icon, size.extent)
        requestLayout()
    }

    override fun onDraw(canvas: Canvas) {
        finish?.draw(canvas, width, height)
        super.onDraw(canvas)
        if (badged) drawBadge(canvas)
    }

    private fun drawBadge(canvas: Canvas) {
        val radius = TakuTheme.dp(context, TakuSize.STATUS_DOT) / 2f
        val fromEnd = TakuTheme.dp(context, BADGE_END_DP) + radius
        val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) fromEnd else width - fromEnd
        canvas.drawCircle(x, TakuTheme.dp(context, BADGE_TOP_DP) + radius, radius, badge)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val extent = MeasureSpec.makeMeasureSpec(TakuTheme.dpInt(context, size.extent), MeasureSpec.EXACTLY)
        super.onMeasure(extent, extent)
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); alpha = if (isPressed) TakuOpacity.PRESSED else 1f }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh(); TakuViews.expandTouchTarget(this) }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }

    private companion object {
        /** Where the dot sits on a 40dp control, raw in Figma (Memory / Unread, `2930:7908`). */
        const val BADGE_END_DP = 2f
        const val BADGE_TOP_DP = 1f
    }
}

/** Toggle sizes: 32 x 20, 40 x 24 (settings rows) and 48 x 28dp. */
enum class TakuToggleSize(internal val width: Float, internal val height: Float, internal val thumb: Float) {
    SMALL(TakuSize.TOGGLE_SMALL_WIDTH, TakuSize.TOGGLE_SMALL_HEIGHT, TakuSize.TOGGLE_SMALL_THUMB),
    MEDIUM(TakuSize.TOGGLE_MEDIUM_WIDTH, TakuSize.TOGGLE_MEDIUM_HEIGHT, TakuSize.TOGGLE_MEDIUM_THUMB),
    LARGE(TakuSize.TOGGLE_LARGE_WIDTH, TakuSize.TOGGLE_LARGE_HEIGHT, TakuSize.TOGGLE_LARGE_THUMB),
}

/** The settings switch: brand track with a solid thumb when on, separator track with a background thumb when off. */
class TakuToggle @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    View(context, attrs, defStyleAttr), Checkable {
    fun interface OnCheckedChangeListener { fun onCheckedChanged(toggle: TakuToggle, checked: Boolean) }

    /** Optional independent track and thumb timing. Other controls keep their standard cross-fade. */
    class Motion(
        val durationMs: Long,
        val offTrack: Int,
        val track: (Long) -> Float,
        val thumb: (Long) -> Float,
    )
    var motion: Motion? = null
    var size = TakuToggleSize.MEDIUM
        set(value) { field = value; requestLayout(); invalidate() }
    var onCheckedChangeListener: OnCheckedChangeListener? = null
    private var checked = false
    private var position = 0f
    private var trackPosition = 0f
    private var animator: ValueAnimator? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener { toggle() }
    }

    override fun isChecked() = checked

    override fun setChecked(value: Boolean) = setChecked(value, isAttachedToWindow && isLaidOut)

    fun setChecked(value: Boolean, animate: Boolean) = update(value, animate, notify = true)

    /** Shows [value] without telling the listener: for an owner bringing the switch in line with its own state. */
    internal fun sync(value: Boolean) = update(value, animate = false, notify = false)

    private fun update(value: Boolean, animate: Boolean, notify: Boolean) {
        if (checked == value) return
        checked = value
        animator?.cancel()
        val target = if (value) 1f else 0f
        val spec = motion
        if (animate && ValueAnimator.areAnimatorsEnabled()) {
            val startThumb = position
            val startTrack = trackPosition
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = spec?.durationMs ?: 150L
                if (spec != null) interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    val t = Math.round(it.animatedFraction * it.duration).toLong()
                    position = startThumb + (target - startThumb) * (spec?.thumb?.invoke(t) ?: it.animatedFraction)
                    trackPosition = startTrack + (target - startTrack) * (spec?.track?.invoke(t) ?: it.animatedFraction)
                    invalidate()
                }
                start()
            }
        } else {
            position = target
            trackPosition = target
            invalidate()
        }
        refreshDrawableState()
        if (notify) onCheckedChangeListener?.onCheckedChanged(this, value)
    }

    override fun toggle() = setChecked(!checked)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(TakuTheme.dpInt(context, size.width), TakuTheme.dpInt(context, size.height))
    }

    override fun onDraw(canvas: Canvas) {
        val colors = TakuTheme.colors(this)
        alpha = if (isEnabled) 1f else TakuOpacity.TOGGLE_DISABLED
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        paint.color = TakuColor.blend(motion?.offTrack ?: colors.separatorsDefault, colors.accentsBrand, trackPosition)
        canvas.drawRoundRect(rect, height / 2f, height / 2f, paint)
        val inset = TakuTheme.dp(context, TakuSpace.TIGHT)
        val thumb = TakuTheme.dp(context, size.thumb)
        val x = inset + (width - 2 * inset - thumb) * position
        paint.color = if (motion == null) TakuColor.blend(colors.backgroundsPrimary, colors.labelsSolid, position)
            else if (checked) colors.labelsSolid else colors.backgroundsPrimary
        canvas.drawOval(x, (height - thumb) / 2f, x + thumb, (height + thumb) / 2f, paint)
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); invalidate() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); TakuViews.expandTouchTarget(this) }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); invalidate() }
    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        position = if (checked) 1f else 0f
        trackPosition = position
        super.onDetachedFromWindow()
    }
    override fun getAccessibilityClassName(): CharSequence = android.widget.Switch::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        @Suppress("DEPRECATION") // setChecked(Int) needs API 36; the library supports 33.
        info.isChecked = checked
    }
}
