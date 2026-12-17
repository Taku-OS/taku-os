package org.agentos.design

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView

/**
 * Menu Divider Rules (Figma 4144:540): "Two items use no divider. With more than two items insert
 * one divider before Delete or other destructive actions." Ordinary items never get dividers.
 */
object TakuMenuRules {
    /** The index of the item the single divider goes before, or -1 for none. Destructive items go last. */
    @JvmStatic
    fun dividerBefore(destructive: BooleanArray): Int {
        if (destructive.size <= 2) return -1
        val first = destructive.indexOf(true)
        return if (first > 0) first else -1
    }
}

/** A drawer navigation item: control-background fill when selected or pressed, 0.4 opacity when disabled. */
class TakuMenuItem @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    private val iconView = ImageView(context)
    private val label = TextView(context)
    var icon: TakuIcon? = null
        set(value) { field = value; refresh() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        val size = TakuTheme.dpInt(context, TakuSize.MENU_ITEM_ICON)
        addView(iconView, LayoutParams(size, size).apply { marginEnd = TakuTheme.dpInt(context, TakuSpace.SMALL) })
        addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        refresh()
    }

    fun setText(text: CharSequence) { label.text = text; refresh() }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        minimumHeight = TakuTheme.dpInt(context, TakuSize.MENU_ITEM_MIN_HEIGHT)
        val side = TakuTheme.dpInt(context, TakuSpace.SMALL)
        val vertical = TakuTheme.dpInt(context, TakuSpace.REGULAR)
        setPadding(side, vertical, side, vertical)
        background = TakuShapes.fill(context, if (isSelected || isPressed) colors.fillsControlBackground else 0, TakuRadius.COMPACT_CARDS)
        TakuTheme.text(label, TakuText.BODY_16_24, colors.labelsPrimary)
        iconView.visibility = if (icon == null) GONE else VISIBLE
        icon?.let { TakuIcons.apply(iconView, it, colors.iconsPrimary, TakuSize.MENU_ITEM_ICON) }
        alpha = if (isEnabled) 1f else TakuOpacity.DISABLED
    }

    override fun setSelected(selected: Boolean) { super.setSelected(selected); refresh() }
    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); refresh() }
    override fun drawableStateChanged() { super.drawableStateChanged(); if (label.parent != null) refresh() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}

/** One popup menu action. */
class TakuMenuAction @JvmOverloads constructor(
    @JvmField val label: CharSequence,
    @JvmField val icon: TakuIcon?,
    @JvmField val destructive: Boolean = false,
    @JvmField val onClick: Runnable,
)

/**
 * A contextual menu on Glass/Popup Menu. Destructive actions go last; the menu inserts the one divider
 * the design allows ([TakuMenuRules]). [content] placed in the host's own window (an overlay over the
 * conversation) frosts and bends what is behind it. [show] opens a popup window, which cannot read
 * the app behind it and has no region-limited window blur, so there the glass keeps its fill and rim.
 */
object TakuPopupMenu {
    /** The menu's content view, for hosts that place it themselves. */
    @JvmStatic
    fun content(context: Context, actions: List<TakuMenuAction>, colors: TakuColors, dismiss: Runnable?): View {
        val menu = LinearLayout(context)
        menu.orientation = LinearLayout.VERTICAL
        val padding = TakuTheme.dpInt(context, TakuSpace.SMALL)
        val gap = TakuTheme.dpInt(context, TakuSpace.TIGHT)
        menu.setPadding(padding, padding, padding, padding)
        menu.background = TakuGlassDrawable(menu, TakuGlassPreset.POPUP_MENU, colors.overlaysPopupSurface, colors, TakuRadius.CARDS_AND_MENUS)
        val divider = TakuMenuRules.dividerBefore(BooleanArray(actions.size) { actions[it].destructive })
        actions.forEachIndexed { index, action ->
            if (index == divider) {
                menu.addView(View(context).apply { setBackgroundColor(colors.separatorsDefault) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, TakuTheme.dpInt(context, TakuSize.DIVIDER).coerceAtLeast(1))
                        .apply { topMargin = gap })
            }
            val row = LinearLayout(context)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.minimumHeight = TakuTheme.dpInt(context, TakuSize.POPUP_MENU_ITEM_MIN_HEIGHT)
            row.setPadding(padding, padding, padding, padding)
            row.isClickable = true
            row.isFocusable = true
            val foreground = if (action.destructive) colors.labelsDestructive else colors.labelsPrimary
            action.icon?.let {
                val icon = ImageView(context)
                TakuIcons.apply(icon, it, if (action.destructive) colors.iconsDestructive else colors.iconsPrimary, TakuSize.POPUP_MENU_ICON)
                val size = TakuTheme.dpInt(context, TakuSize.POPUP_MENU_ICON)
                row.addView(icon, LinearLayout.LayoutParams(size, size).apply { marginEnd = padding })
            }
            val label = TextView(context)
            label.text = action.label
            TakuTheme.text(label, TakuText.BODY_18_TALL, foreground)
            row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.setOnClickListener { dismiss?.run(); action.onClick.run() }
            row.setOnTouchListener { view, event ->
                view.alpha = if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) TakuOpacity.PRESSED else 1f
                false
            }
            menu.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { if (menu.childCount > 0) topMargin = gap })
        }
        return menu
    }

    /** Shows the menu below [anchor] and returns its window. */
    @JvmStatic
    fun show(anchor: View, actions: List<TakuMenuAction>): PopupWindow {
        val context = anchor.context
        val window = PopupWindow(context)
        window.contentView = content(context, actions, TakuTheme.colors(anchor)) { window.dismiss() }
        window.width = TakuTheme.dpInt(context, TakuSize.POPUP_MENU_WIDTH)
        window.height = ViewGroup.LayoutParams.WRAP_CONTENT
        window.setBackgroundDrawable(ColorDrawable(0))
        window.isFocusable = true
        window.isOutsideTouchable = true
        window.showAsDropDown(anchor, 0, TakuTheme.dpInt(context, TakuSpace.SMALL))
        return window
    }
}
