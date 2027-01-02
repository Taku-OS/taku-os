package org.agentos.design

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs

/** A place in a [TakuDrawer]; [dividerBefore] starts a new group. */
class TakuDrawerItem @JvmOverloads constructor(
    @JvmField val label: CharSequence,
    @JvmField val icon: TakuIcon?,
    @JvmField val dividerBefore: Boolean = false,
    @JvmField val onClick: Runnable,
)

/**
 * The app's navigation, sliding in from the start edge over the scrim: a title with a close button,
 * [TakuMenuItem]s with the current place filled, and a note at the bottom. Back, the scrim, the close
 * button, a choice or a drag toward that edge slides it out the way it came, from wherever it is; the app
 * takes touches again at once. Its cancel and dismiss listeners run once it is gone; [show] before that turns
 * it around, and neither runs.
 */
class TakuDrawer(context: Context) : Dialog(context, android.R.style.Theme_DeviceDefault_NoActionBar) {
    private val colors = TakuTheme.colors(context)
    private val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
    private val root = DragLayout(context)
    private val scrim = View(context)
    private val panel = LinearLayout(context)
    private val title = TextView(context)
    private val items = LinearLayout(context)
    private val footer = TextView(context)
    /** Describe it in the app's language; "Close" until then. */
    @JvmField val closeButton = TakuIconButton(context)
    private val openness = EasedValue(root, EasedValue.TRAVEL_MS) { open ->
        scrim.alpha = open
        panel.translationX = travel * (1f - open)
    }
    /** How far the panel moves to be gone: left in a left-to-right layout (negative), right in a right-to-left one. */
    private val travel: Float
        get() = (if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) root.width - panel.left else -panel.right).toFloat()
    private var closing = false
    /** A cancel the listener has yet to hear of. Android reports one per opening, so it waits until the window is gone. */
    private var pendingCancel = false
    /** Android took the window away, as it does with its activity's; there is nothing left to remove. */
    private var windowGone = false

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        scrim.setBackgroundColor(colors.overlaysScrim)
        scrim.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scrim.setOnClickListener { cancel() }
        root.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        panel.orientation = LinearLayout.VERTICAL
        panel.background = TakuShapes.fill(context, colors.backgroundsPrimary, TakuRadius.CARDS_AND_MENUS)
        panel.isClickable = true
        val room = context.resources.displayMetrics.widthPixels - TakuTheme.dpInt(context, TakuSize.TOUCH_TARGET)
        val width = minOf(TakuTheme.dpInt(context, WIDTH_DP), room)
        root.addView(panel, FrameLayout.LayoutParams(width + bleed, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START).apply { marginStart = -bleed })
        pad(0, 0, 0)

        val gap = TakuTheme.dpInt(context, TakuSpace.SMALL)
        title.isSingleLine = true
        title.isAccessibilityHeading = true
        closeButton.size = TakuButtonSize.COMPACT
        closeButton.fitsIcon = true
        closeButton.icon = TakuIcon.CLOSE
        closeButton.contentDescription = "Close"
        closeButton.setOnClickListener { cancel() }
        val heading = LinearLayout(context)
        heading.gravity = Gravity.CENTER_VERTICAL
        // The button passes its parent the touches around it, so the parent is as large as a touch target. The
        // heading is as tall, and reaches into the space around it to leave everything where the design has it.
        val target = TakuTheme.dpInt(context, TakuSize.TOUCH_TARGET)
        val closeArea = FrameLayout(context)
        closeArea.addView(closeButton, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        val aroundButton = TakuTheme.dpInt(context, (TakuSize.TOUCH_TARGET - closeButton.size.iconButton) / 2f)
        heading.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap - aroundButton })
        heading.addView(closeArea, LinearLayout.LayoutParams(target, target))
        panel.addView(heading, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginEnd = -aroundButton })
        panel.addView(TakuDivider(context), dividerLayout(gap).apply { topMargin -= headingReach })

        items.orientation = LinearLayout.VERTICAL
        val scroll = ScrollView(context)
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        scroll.addView(items, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        footer.gravity = Gravity.CENTER
        footer.visibility = View.GONE
        panel.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = gap })
        setContentView(root)
    }

    /** How far the panel reaches past the screen's edge, so only its inner corners are round. */
    private val bleed: Int get() = TakuTheme.dpInt(context, TakuRadius.CARDS_AND_MENUS * (1f + TakuShape.CORNER_SMOOTHING))

    /** How far the heading, as tall as a touch target, reaches above and below the 40dp the design gives it. */
    private val headingReach: Int get() = TakuTheme.dpInt(context, (TakuSize.TOUCH_TARGET - TakuSize.HEADER_CONTROL) / 2f)

    private fun pad(startInset: Int, topInset: Int, bottomInset: Int) {
        val side = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        panel.setPaddingRelative(bleed + startInset + side, topInset + TakuTheme.dpInt(context, TakuSpace.REGULAR) - headingReach, side, bottomInset + side)
    }

    private fun dividerLayout(gap: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = gap; bottomMargin = gap }

    override fun setTitle(text: CharSequence?) {
        super.setTitle(text)
        title.text = text
        TakuTheme.text(title, TakuText.TITLE_20, colors.labelsSolid)
    }

    /**
     * The places, with the one at [selected] filled (-1 for none). A choice closes the drawer and runs the
     * item's action while it slides away; the current place only closes it.
     */
    fun setItems(places: List<TakuDrawerItem>, selected: Int) {
        items.removeAllViews()
        val gap = TakuTheme.dpInt(context, TakuSpace.SMALL)
        places.forEachIndexed { index, place ->
            val divided = place.dividerBefore && index > 0
            if (divided) items.addView(TakuDivider(context), dividerLayout(gap))
            items.addView(TakuMenuItem(context).apply {
                setText(place.label)
                icon = place.icon
                isSelected = index == selected
                setOnClickListener {
                    if (closing) return@setOnClickListener
                    dismiss()
                    if (index != selected) place.onClick.run()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { if (index > 0 && !divided) topMargin = gap })
        }
    }

    /** A note at the bottom, such as where the data is kept; null hides it. */
    fun setFooter(text: CharSequence?) {
        footer.text = text
        footer.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        TakuTheme.text(footer, TakuText.BODY_12, colors.labelsTertiary)
    }

    override fun onStart() {
        super.onStart()
        windowGone = false
        val window = window ?: return
        window.setBackgroundDrawable(ColorDrawable(0))
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        window.setWindowAnimations(0)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND or PASS_THROUGH)
        edgeToEdge(window)
        openness.moveTo(0f, animate = false)
        // The slide starts from the first laid-out frame, when the panel has its width.
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                if (!closing) openness.moveTo(1f)
                return true
            }
        })
    }

    @Suppress("DEPRECATION") // Edge to edge is the default from API 35; the library supports 33.
    private fun edgeToEdge(window: Window) {
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = 0
        window.navigationBarColor = 0
        window.isNavigationBarContrastEnforced = false
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        val darkIcons = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (TakuTheme.isDark(context)) 0 else darkIcons, darkIcons)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            pad(if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) bars.right else bars.left, bars.top, bars.bottom)
            insets
        }
    }

    override fun show() {
        if (!closing) return super.show()
        // Asked back while it was leaving: it turns around.
        closing = false
        pendingCancel = false
        window?.clearFlags(PASS_THROUGH)
        openness.moveTo(1f)
    }

    override fun cancel() {
        if (!isShowing || windowGone) return super.cancel()
        pendingCancel = true
        dismiss()
    }

    override fun dismiss() {
        if (windowGone) return
        // A window must be gone before its activity is, even one already on its way out.
        if (!isShowing || activity?.isDestroyed == true || activity?.isFinishing == true) return remove()
        if (closing) return
        closing = true
        window?.addFlags(PASS_THROUGH)
        openness.moveTo(0f) { remove() }
    }

    private fun remove() {
        stopLeaving()
        super.dismiss()
    }

    /** Ends the slide where it is, and with it the removal that waits for its end. */
    private fun stopLeaving() {
        closing = false
        openness.follow(openness.value)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopLeaving()
        windowGone = true
        if (pendingCancel) {
            pendingCancel = false
            super.cancel()
        }
    }

    /**
     * Moves the panel with a finger that goes toward the edge it came from, wherever in the window it starts.
     * The finger takes the panel over as it is, opening or settling included, and may turn back. Let go past
     * halfway, or flung, it leaves; otherwise it settles open. Scrolling the places keeps its touch.
     */
    private inner class DragLayout(context: Context) : FrameLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val speed = VelocityTracker.obtain()
        private var dragging = false
        private var finger = 0
        private var heldX = 0f
        private var heldY = 0f
        private var heldOpenness = 0f

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            track(event)
            return dragging
        }

        @SuppressLint("ClickableViewAccessibility") // Every click belongs to a child; this only drags.
        override fun onTouchEvent(event: MotionEvent): Boolean {
            track(event)
            return true
        }

        private fun track(event: MotionEvent) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                dragging = false
                speed.clear()
                hold(event, 0)
            }
            // Back, or the app, closes it under the finger: the finger no longer leads.
            if (closing) {
                dragging = false
                return
            }
            speed.addMovement(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> move(event)
                MotionEvent.ACTION_POINTER_UP ->
                    if (event.getPointerId(event.actionIndex) == finger) hold(event, if (event.actionIndex == 0) 1 else 0)
                MotionEvent.ACTION_UP -> if (dragging) letGo()
                MotionEvent.ACTION_CANCEL -> if (dragging) openness.moveTo(1f)
            }
        }

        private fun hold(event: MotionEvent, pointer: Int) {
            finger = event.getPointerId(pointer)
            heldX = event.getX(pointer)
            heldY = event.getY(pointer)
            heldOpenness = openness.value
        }

        private fun move(event: MotionEvent) {
            val pointer = event.findPointerIndex(finger)
            if (pointer < 0) return
            val moved = event.getX(pointer) - heldX
            if (dragging) return openness.follow((heldOpenness - moved / travel).coerceIn(0f, 1f))
            if (moved * travel <= 0f || abs(moved) <= slop || abs(moved) <= abs(event.getY(pointer) - heldY)) return
            dragging = true
            openness.follow(openness.value)
            hold(event, pointer)
        }

        private fun letGo() {
            speed.computeCurrentVelocity(1)
            val velocity = speed.getXVelocity(finger)
            val opening = -velocity / travel
            openness.follow(openness.value, opening)
            val flung = abs(velocity) * 1000f >= TakuTheme.dp(context, FLING_DP_PER_SECOND)
            val leaves = if (flung) opening < 0f else openness.value < 0.5f
            if (leaves) cancel() else openness.moveTo(1f)
        }
    }

    private companion object {
        /** Let go slower than this, where the panel is decides. AndroidX's drawers use the same speed. */
        const val FLING_DP_PER_SECOND = 400f
        /** Raw in Figma (Memory / 06 Menu), like the library's other panel widths. */
        const val WIDTH_DP = 320f
        /** While it slides away, touches and Back already belong to the app behind it. */
        const val PASS_THROUGH = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    }
}
