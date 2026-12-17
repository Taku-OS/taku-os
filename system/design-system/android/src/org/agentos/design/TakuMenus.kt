package org.agentos.design

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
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
 * conversation) frosts and bends what is behind it. [show] opens the menu in its own panel window over
 * the anchor's: the window frosts the app behind it inside the menu's rounded outline, as glass dialogs
 * and sheets do. Where cross-window blur is off (battery saver, the developer option, unsupported
 * hardware) the menu's surface is opaque instead, so the content behind never shows through its text.
 */
object TakuPopupMenu {
    /** The menu's content view, for hosts that place it themselves. */
    @JvmStatic
    fun content(context: Context, actions: List<TakuMenuAction>, colors: TakuColors, dismiss: Runnable?): View =
        build(context, actions, colors, colors.overlaysPopupSurface, dismiss)

    /** The popup surface over the primary background, fully opaque: the menu with no frosted backdrop. */
    @JvmStatic
    fun opaqueSurface(colors: TakuColors): Int =
        TakuColor.over(colors.overlaysPopupSurface, colors.backgroundsPrimary) or (0xFF shl 24)

    private fun build(context: Context, actions: List<TakuMenuAction>, colors: TakuColors, surface: Int, dismiss: Runnable?): View {
        val menu = LinearLayout(context)
        menu.orientation = LinearLayout.VERTICAL
        val padding = TakuTheme.dpInt(context, TakuSpace.SMALL)
        val gap = TakuTheme.dpInt(context, TakuSpace.TIGHT)
        menu.setPadding(padding, padding, padding, padding)
        menu.background = TakuGlassDrawable(menu, TakuGlassPreset.POPUP_MENU, surface, colors, TakuRadius.CARDS_AND_MENUS)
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

    /**
     * Shows the menu below [anchor] (above it when there is no room below), inside the anchor's window
     * and kept clear of its edges, and returns the window's dialog; `dismiss()` closes it. Touching
     * outside or Back closes it too. [anchor] must be attached to a window.
     */
    @JvmStatic
    fun show(anchor: View, actions: List<TakuMenuAction>): Dialog {
        val context = anchor.context
        val colors = TakuTheme.colors(anchor)
        val frosted = TakuWindows.crossWindowBlur(context)
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)
        val surface = if (frosted) colors.overlaysPopupSurface else opaqueSurface(colors)
        val menu = build(context, actions, colors, surface) { dialog.dismiss() }
        dialog.setContentView(menu)
        val window = dialog.window ?: return dialog

        val width = TakuTheme.dpInt(context, TakuSize.POPUP_MENU_WIDTH)
        menu.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val gap = TakuTheme.dpInt(context, TakuSpace.SMALL)
        val margin = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        // Coordinates in the anchor's window, which a panel window is laid out in (as PopupWindow does).
        val parent = anchor.rootView
        val at = IntArray(2).also { anchor.getLocationInWindow(it) }
        val below = at[1] + anchor.height + gap
        val fitsBelow = below + menu.measuredHeight <= parent.height - margin
        val above = at[1] - gap - menu.measuredHeight
        window.attributes = window.attributes.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
            token = anchor.windowToken
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            this.width = width
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            x = at[0].coerceIn(margin, maxOf(margin, parent.width - width - margin))
            y = if (fitsBelow || above < margin) below else above
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        if (frosted) TakuWindows.glass(window, TakuGlassPreset.POPUP_MENU.frost, TakuRadius.CARDS_AND_MENUS)
        else window.setBackgroundDrawable(ColorDrawable(0))
        dialog.show()
        return dialog
    }
}
