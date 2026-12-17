package org.agentos.design

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.util.AttributeSet
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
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
 * conversation) frosts and bends what is behind it, and so does [show], which places it there itself.
 * Where the glass cannot frost (before Android 13, software drawing, or a window [show] cannot place
 * it in) the menu's surface is opaque instead ([frosted]), so the content behind never shows through.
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
     * Whether the menu's surface may be translucent: only where its glass frosts what is behind it,
     * which is in the host's own window with hardware drawing on Android 13 and later. Anywhere else
     * the surface is opaque, so nothing behind shows through the labels.
     */
    @JvmStatic
    fun frosted(inHostWindow: Boolean, sdk: Int, hardwareAccelerated: Boolean): Boolean =
        inHostWindow && sdk >= Build.VERSION_CODES.TIRAMISU && hardwareAccelerated

    /**
     * Shows the menu below [anchor] (above it when there is no room below), kept clear of the window's
     * edges, and returns it; `dismiss()` closes it. Touching outside or Back closes it too. [anchor]
     * must be attached to a window.
     *
     * The menu goes into the anchor's own window, over its content, where the glass frosts and bends
     * what is behind it. A separate panel window's background blur did not reliably take effect (on
     * an emulator with cross-window blur on, the labels behind showed through the menu), so a window
     * whose root cannot hold the menu gets a panel window with an opaque surface instead.
     */
    @JvmStatic
    fun show(anchor: View, actions: List<TakuMenuAction>): TakuShownMenu {
        val root = anchor.rootView as? FrameLayout
        return if (root != null) inWindow(anchor, root, actions) else inPanel(anchor, actions)
    }

    /** Left and top of a [width] × [height] menu at [anchor], in [root]'s coordinates. */
    private fun place(anchor: View, root: View, width: Int, height: Int): IntArray {
        val context = anchor.context
        val gap = TakuTheme.dpInt(context, TakuSpace.SMALL)
        val margin = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        val at = IntArray(2).also { anchor.getLocationInWindow(it) }
        val origin = IntArray(2).also { root.getLocationInWindow(it) }
        val left = at[0] - origin[0]
        val top = at[1] - origin[1]
        val below = top + anchor.height + gap
        val fitsBelow = below + height <= root.height - margin
        val above = top - gap - height
        return intArrayOf(left.coerceIn(margin, maxOf(margin, root.width - width - margin)), if (fitsBelow || above < margin) below else above)
    }

    private fun inWindow(anchor: View, root: FrameLayout, actions: List<TakuMenuAction>): TakuShownMenu {
        val context = anchor.context
        val colors = TakuTheme.colors(anchor)
        val layer = FrameLayout(context)
        val hidden = ArrayList<Pair<View, Int>>()
        var back: Any? = null
        val shown = TakuShownMenu {
            (back as? OnBackInvokedCallback)?.let { root.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(it) }
            hidden.forEach { (view, importance) -> view.importantForAccessibility = importance }
            root.removeView(layer)
        }
        val surface = if (frosted(true, Build.VERSION.SDK_INT, root.isHardwareAccelerated)) colors.overlaysPopupSurface else opaqueSurface(colors)
        val menu = build(context, actions, colors, surface) { shown.dismiss() }
        // A tap on the menu's own padding is not a tap outside it.
        menu.isClickable = true
        val width = TakuTheme.dpInt(context, TakuSize.POPUP_MENU_WIDTH)
        menu.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val (left, top) = place(anchor, root, width, menu.measuredHeight).let { it[0] to it[1] }
        layer.addView(menu, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = left; topMargin = top })
        layer.isClickable = true
        layer.isFocusable = true
        layer.isFocusableInTouchMode = true
        layer.setOnClickListener { shown.dismiss() }
        layer.setOnKeyListener { _, code, event ->
            if (code != KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP) shown.dismiss()
            true
        }
        layer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {}
            override fun onViewDetachedFromWindow(view: View) = shown.dismiss()
        })
        // Above everything else in the window, the system bar backgrounds included.
        layer.translationZ = TakuTheme.dp(context, OVERLAY_Z_DP)
        // Modal for accessibility, as the dialog it replaces was: what is behind is hidden while it shows.
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            hidden.add(child to child.importantForAccessibility)
            child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback { shown.dismiss() }
            root.findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
            back = callback
        }
        root.addView(layer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        layer.requestFocus()
        // Faded in: the glass has its backdrop from the second frame, and the first would show the fill alone.
        menu.alpha = 0f
        menu.animate().alpha(1f).setDuration(FADE_MS).withEndAction {
            (menu as? ViewGroup)?.getChildAt(0)?.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }.start()
        return shown
    }

    /** A root that cannot hold the menu: a panel window over the anchor's, with an opaque surface. */
    private fun inPanel(anchor: View, actions: List<TakuMenuAction>): TakuShownMenu {
        val context = anchor.context
        val colors = TakuTheme.colors(anchor)
        val dialog = Dialog(context)
        val shown = TakuShownMenu { dialog.dismiss() }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { shown.dismiss() }
        val menu = build(context, actions, colors, opaqueSurface(colors)) { shown.dismiss() }
        dialog.setContentView(menu)
        val window = dialog.window ?: return shown
        val width = TakuTheme.dpInt(context, TakuSize.POPUP_MENU_WIDTH)
        menu.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        // Coordinates in the anchor's window, which a panel window is laid out in (as PopupWindow does).
        val (left, top) = place(anchor, anchor.rootView, width, menu.measuredHeight).let { it[0] to it[1] }
        window.attributes = window.attributes.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
            token = anchor.windowToken
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            this.width = width
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            x = left
            y = top
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setBackgroundDrawable(ColorDrawable(0))
        dialog.show()
        return shown
    }

    private const val FADE_MS = 120L
    private const val OVERLAY_Z_DP = 64f
}

/** A popup menu on screen ([TakuPopupMenu.show]). [dismiss] closes it; closing twice does nothing. */
class TakuShownMenu internal constructor(private val close: () -> Unit) {
    var isShowing = true
        private set

    fun dismiss() {
        if (!isShowing) return
        isShowing = false
        close()
    }
}
