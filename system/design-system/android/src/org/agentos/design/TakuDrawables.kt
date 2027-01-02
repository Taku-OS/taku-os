package org.agentos.design

import android.content.Context
import android.graphics.Rect
import android.graphics.Region
import android.graphics.drawable.Drawable
import android.text.method.ReplacementTransformationMethod
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import kotlin.math.hypot

/** Tinted design-system glyphs. The drawables ship in the library's res/drawable as white vectors. */
object TakuIcons {
    /** [icon] tinted [color], sized [sizeDp]; null when the resource is not packaged. */
    @JvmStatic
    fun drawable(context: Context, icon: TakuIcon, color: Int, sizeDp: Float): Drawable? {
        @Suppress("DiscouragedApi")
        val id = context.resources.getIdentifier(icon.resource, "drawable", context.packageName)
        if (id == 0) return null
        val drawable = context.getDrawable(id)?.mutate() ?: return null
        drawable.setTint(color)
        val size = TakuTheme.dpInt(context, sizeDp)
        drawable.setBounds(0, 0, size, size)
        return drawable
    }

    /** Shows [icon] in [view] at [sizeDp] in [color]. */
    @JvmStatic
    fun apply(view: ImageView, icon: TakuIcon, color: Int, sizeDp: Float) {
        view.setImageDrawable(drawable(view.context, icon, color, sizeDp))
        view.scaleType = ImageView.ScaleType.CENTER
    }

    /**
     * Shows [icon] at [sizeDp] in the middle of a [view] that is [extentDp] square. ImageView.CENTER, which
     * [apply] uses, draws the vector at its intrinsic 24 dp whatever size was asked for.
     */
    internal fun fit(view: ImageView, icon: TakuIcon, color: Int, sizeDp: Float, extentDp: Float = sizeDp) {
        view.setImageDrawable(drawable(view.context, icon, color, sizeDp))
        val padding = TakuTheme.dpInt(view.context, (extentDp - sizeDp) / 2f)
        view.setPadding(padding, padding, padding, padding)
        view.scaleType = ImageView.ScaleType.FIT_CENTER
    }
}

/** Small view helpers the components share. */
object TakuViews {
    /**
     * Extends [view]'s touch area to the 48dp target without changing its size, until it is detached: call
     * from every onAttachedToWindow. The parent delegates touches in the enlarged area to it. Several
     * controls can share a parent: a touch goes to the nearest one.
     */
    @JvmStatic
    fun expandTouchTarget(view: View) {
        val parent = view.parent as? View ?: return
        val targets = parent.touchDelegate as? TouchTargets ?: TouchTargets(parent).also { parent.touchDelegate = it }
        targets.add(view)
    }

    /** Pressed and disabled feedback as whole-control opacity (0.8 and the given disabled value). */
    @JvmStatic
    @JvmOverloads
    fun stateAlpha(view: View, disabledAlpha: Float = TakuOpacity.DISABLED, pressedAlpha: Float = TakuOpacity.PRESSED) {
        view.alpha = when {
            !view.isEnabled -> disabledAlpha
            view.isPressed -> pressedAlpha
            else -> 1f
        }
    }
}

/**
 * The enlarged touch areas of one parent's small controls. Android gives a parent a single delegate, so
 * its controls share this one. Areas are read from the layout when a touch starts, so they follow
 * controls that move, hide or appear later.
 */
private class TouchTargets(private val parent: View) : TouchDelegate(Rect(), parent), View.OnAttachStateChangeListener {
    private val controls = ArrayList<View>()
    private var touched: TouchDelegate? = null
    private var hovered: TouchDelegate? = null

    fun add(control: View) {
        if (control in controls) return
        controls.add(control)
        control.addOnAttachStateChangeListener(this)
    }

    override fun onViewAttachedToWindow(control: View) = Unit

    /** The parent can outlive its controls by far; it must not keep them. */
    override fun onViewDetachedFromWindow(control: View) {
        control.removeOnAttachStateChangeListener(this)
        controls.remove(control)
    }

    private fun areas(): Map<View, Rect> {
        val target = TakuTheme.dpInt(parent.context, TakuSize.TOUCH_TARGET)
        return controls.filter { it.parent === parent && it.visibility == View.VISIBLE && it.isClickable }.associateWith {
            Rect().apply {
                it.getHitRect(this)
                inset(-maxOf(0, (target - width()) / 2), -maxOf(0, (target - height()) / 2))
            }
        }
    }

    private fun at(event: MotionEvent): TouchDelegate? = areas()
        .filterValues { it.contains(event.x.toInt(), event.y.toInt()) }
        .minByOrNull { (_, area) -> hypot(area.exactCenterX() - event.x, area.exactCenterY() - event.y) }
        ?.let { (control, area) -> TouchDelegate(area, control) }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) touched = at(event)
        val handled = touched?.onTouchEvent(event) ?: false
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) touched = null
        return handled
    }

    override fun onTouchExplorationHoverEvent(event: MotionEvent): Boolean {
        if (hovered == null || event.actionMasked == MotionEvent.ACTION_HOVER_ENTER) hovered = at(event)
        val handled = hovered?.onTouchExplorationHoverEvent(event) ?: false
        if (!handled || event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) hovered = null
        return handled
    }

    override fun getTouchDelegateInfo(): AccessibilityNodeInfo.TouchDelegateInfo {
        val regions = areas().entries.associate { (control, area) -> Region(area) to control }
        return if (regions.isEmpty()) super.getTouchDelegateInfo() else AccessibilityNodeInfo.TouchDelegateInfo(regions)
    }
}

/** Title case for the Hanken titles (Figma textCase TITLE): every word starts with a capital. */
internal object TitleCase : ReplacementTransformationMethod() {
    override fun getOriginal(): CharArray = CharArray(0)
    override fun getReplacement(): CharArray = CharArray(0)

    override fun getTransformation(source: CharSequence, view: View): CharSequence {
        val out = StringBuilder(source.length)
        var start = true
        for (char in source) {
            out.append(if (start && char.isLetter()) char.titlecaseChar() else char)
            start = char.isWhitespace()
        }
        return out
    }
}
