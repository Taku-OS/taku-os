package com.android.systemui.taku.lockscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.math.abs

/**
 * The lock screen's notification list: one flat column of notification groups, 8 dp apart,
 * scrolling under the bottom bar. The part under the bar is drawn through the same blur and edge
 * refraction as [TakuLockscreenBackgroundDrawable]'s bar, so items pass beneath it as in the design.
 *
 * Collapsed and expanded, like an iPhone ([TakuLockscreenExpansion], progress 0…1):
 * - collapsed: the first item rests [STACK_BOTTOM_DP] above the bottom, over the shortcuts; the
 *   others are hidden behind it, slightly smaller and lower, as a stack;
 * - while the user drags up the stack fans out, each item moving to its place in the column;
 * - expanded: the plain column under the compact clock, scrollable.
 * The column is always laid out expanded; collapsing is translation, scale and alpha only.
 *
 * Touch, when there is anything to show: the list takes vertical drags starting anywhere in its area
 * except the [UNLOCK_ZONE_DP] above the navigation bar. Up opens, down closes. A drag down on the
 * collapsed list goes back to the window root, which pulls the shade. The expanded list scrolls; a
 * drag down at its top closes it, and a drag up at its end does nothing (no accidental unlock).
 * Swipes from the gesture bar go to the shade's own touch handler (`LauncherProxyService` →
 * `handleExternalTouch`), never through here, so they stay the system unlock. An empty list takes
 * no touches: a swipe up anywhere is the stock unlock.
 */
class TakuNotificationListView(context: Context, private val expansion: TakuLockscreenExpansion) : ScrollView(context) {
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    /**
     * While the stack is not fully open the first item is drawn last, on top of the items behind it,
     * and so it also gets touches first (touch dispatch follows the drawing order).
     */
    private val column = object : LinearLayout(context) {
        init { isChildrenDrawingOrderEnabled = true }
        // Earlier items on top: the stack, and the cards bunched at the bottom, peek out below.
        override fun getChildDrawingOrder(childCount: Int, drawingPosition: Int): Int = childCount - 1 - drawingPosition
    }.apply {
        orientation = LinearLayout.VERTICAL
        val side = dp(16f)
        setPadding(side, 0, side, dp(BOTTOM_LINE_DP))
        clipChildren = false
        // Padding reserves scroll space; translated stacks are allowed to draw into that space.
        clipToPadding = false
    }
    private val groups = LinkedHashMap<String, TakuNotificationGroupView>()
    /** Groups the user opened; forgotten when the list collapses. */
    private val expandedGroups = HashSet<String>()
    private var lastGroups: List<TakuNotificationGroup> = emptyList()
    private var lastCards: List<TakuNotificationCard> = emptyList()
    /** AI runs by card ([TakuLockscreenAi]); a change rebinds the cards. */
    var aiRuns: Map<String, TakuAiRun> = emptyMap()
        set(value) {
            if (field == value) return
            field = value
            submit(lastCards)
        }

    /** Cards the user long-pressed open; forgotten when the list collapses or the card leaves. */
    private val expandedCards = HashSet<String>()

    /**
     * Where the content starts: under the compact clock (its bottom plus the design's gap), set by
     * [TakuNotificationSection]. The list itself spans the whole screen, so scrolling carries the cards
     * up over the clock's place and under the status bar without a clipped edge.
     */
    var contentTop = 0
        set(value) {
            if (field == value) return
            field = value
            column.setPadding(column.paddingLeft, value, column.paddingRight, column.paddingBottom)
        }

    /** How far the content is scrolled while open (0 collapsed): the clock moves up by as much. */
    var onScrolled: ((Int) -> Unit)? = null

    /**
     * A view pinned above the cards (the Dynamic Island's card). It stays the column's first child;
     * while it is GONE the first card starts the column as before.
     */
    var header: View? = null
        set(value) {
            if (field === value) return
            field?.let(column::removeView)
            field = value
            if (value != null) column.addView(value, 0, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

    /** Recorded children, drawn once clipped above the bar and once through the bar effect. */
    private val content = RenderNode("TakuNotificationList")
    private val bar = RenderNode("TakuNotificationListBar")
    private var barEffectSize = 0L

    var callbacks: TakuNotificationCardView.Callbacks? = null
        set(value) {
            field = value
            groups.values.forEach { it.callbacks = value }
        }

    init {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        // Collapsed groups translate toward the bottom of the viewport. A short column must still
        // cover that area, otherwise ScrollView clips the stack outside the column's measured bounds.
        isFillViewport = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** Shows [cards] (newest first) grouped by app ([TakuNotificationGroups]), reusing views by group. */
    fun submit(cards: List<TakuNotificationCard>) {
        val grouped = TakuNotificationGroups.group(cards)
        lastGroups = grouped
        lastCards = cards
        expandedCards.retainAll(cards.filter { it.expandable }.mapTo(HashSet()) { it.key })
        val keys = grouped.mapTo(HashSet()) { it.key }
        groups.keys.filter { it !in keys }.forEach { key -> groups.remove(key)?.let(column::removeView) }
        expandedGroups.retainAll(keys)
        val pinned = header
        val offset = if (pinned != null) 1 else 0
        grouped.forEachIndexed { index, group ->
            val position = index + offset
            val view = groups.getOrPut(group.key) {
                TakuNotificationGroupView(context).also {
                    it.callbacks = callbacks
                    it.onExpandedChange = { key, open -> if (open) expandedGroups += key else expandedGroups -= key }
                }
            }
            view.bind(group, group.key in expandedGroups, expandedCards, aiRuns)
            if (column.getChildAt(position) !== view) {
                (view.parent as? LinearLayout)?.removeView(view)
                column.addView(view, position, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ))
            }
            (view.layoutParams as LinearLayout.LayoutParams).let { params ->
                // The group includes its peeking edges. Keep only a compact gap after that edge.
                val margin = when {
                    index > 0 -> dp(TakuNotificationGroupView.GAP_DP)
                    pinned?.visibility == View.VISIBLE -> dp(16f)
                    else -> 0
                }
                if (params.topMargin != margin) {
                    params.topMargin = margin
                    view.layoutParams = params
                }
            }
        }
    }

    /** A dismissal the notification refused: put its card back. */
    fun restore(key: String) {
        groups.values.firstOrNull { it.restore(key) }
    }

    val cardCount: Int get() = lastGroups.sumOf { it.count }

    /** Opens or closes the group [key] (a tap on its stack, or `cmd statusbar lockscreen group`). */
    fun setGroupExpanded(key: String, open: Boolean): Boolean {
        val view = groups[key] ?: return false
        view.setExpanded(open)
        return true
    }

    /** Long press on an expandable card: open or close it, the change animated. */
    fun toggleCard(key: String) {
        setCardExpanded(key, key !in expandedCards)
    }

    /**
     * Opens or closes one card's expanded form (long press, or `cmd statusbar lockscreen card`).
     * False when the card is not shown or its app defined no expanded form.
     */
    fun setCardExpanded(key: String, open: Boolean): Boolean {
        val card = lastCards.firstOrNull { it.key == key } ?: return false
        if (open && !card.expandable) return false
        val changed = if (open) expandedCards.add(key) else expandedCards.remove(key)
        if (changed) {
            android.transition.TransitionManager.beginDelayedTransition(column,
                android.transition.ChangeBounds().setDuration(CARD_EXPAND_MS)
                    .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)))
            submit(lastCards)
        }
        return true
    }

    fun isCardExpanded(key: String): Boolean = key in expandedCards

    /**
     * Brings card [key] into view, open: its group is opened when the card is not in front, and the
     * list scrolls so the card starts just under the top (an AI shortcut opens its card this way).
     */
    fun reveal(key: String) {
        val group = groups.values.firstOrNull { it.contains(key) } ?: return
        if (!group.isFront(key)) group.key?.let { setGroupExpanded(it, true) }
        post { smoothScrollTo(0, (column.top + group.top - contentTop).coerceAtLeast(0)) }
    }

    /** `cmd statusbar lockscreen notifications` → groups. */
    fun groupsJson() = TakuNotificationGroups.json(lastGroups, expandedGroups)

    // region Drawing

    override fun dispatchDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (!canvas.isHardwareAccelerated || w == 0 || h == 0) return super.dispatchDraw(canvas)
        val barHeight = dp(TakuLockscreenBackgroundDrawable.BAR_HEIGHT_DP).coerceAtMost(h)
        // The canvas is already translated by -scrollY: these are content coordinates.
        val barTop = scrollY + h - barHeight
        val contentHeight = maxOf(column.bottom, scrollY + h)

        content.setPosition(0, 0, w, contentHeight)
        val recording = content.beginRecording(w, contentHeight)
        super.dispatchDraw(recording)
        content.endRecording()

        canvas.save()
        canvas.clipRect(0, scrollY, w, barTop)
        canvas.drawRenderNode(content)
        canvas.restore()

        val size = (w.toLong() shl 32) or barHeight.toLong()
        if (size != barEffectSize) {
            barEffectSize = size
            bar.setRenderEffect(barEffect(w, barHeight))
        }
        bar.setPosition(0, 0, w, barHeight)
        val barRecording = bar.beginRecording(w, barHeight)
        barRecording.translate(0f, -barTop.toFloat())
        barRecording.drawRenderNode(content)
        bar.endRecording()
        canvas.save()
        canvas.translate(0f, barTop.toFloat())
        canvas.drawRenderNode(bar)
        canvas.restore()
    }

    private fun barEffect(w: Int, barHeight: Int): RenderEffect =
        TakuLockscreenBackgroundDrawable.barEffect(w, barHeight, dp(TakuLockscreenBackgroundDrawable.BAR_BLUR_DP).toFloat())

    // endregion

    // region Collapse and expand

    private var progress = 0f

    /** Items that take part: the island's card when shown, then the notification cards. */
    private fun items(): List<View> = (0 until column.childCount).map(column::getChildAt).filter { it.visibility != View.GONE }

    /** Where the first item's top rests when collapsed, in column coordinates. */
    private fun stackTop(first: View): Float =
        (height - dp(STACK_BOTTOM_DP) - first.height - column.top + scrollY).toFloat()

    /** How far the first item travels between collapsed and expanded: the drag that opens the list. */
    private fun travel(): Float {
        val first = items().firstOrNull() ?: return dp(MIN_TRAVEL_DP).toFloat()
        return maxOf(stackTop(first) - first.top, dp(MIN_TRAVEL_DP).toFloat())
    }

    /** From [TakuLockscreenExpansion.progress]. */
    fun setProgress(value: Float) {
        progress = value
        if (value < 1f && scrollY != 0) scrollTo(0, 0)
        if (value <= 0f && expandedGroups.isNotEmpty()) {
            expandedGroups.toList().forEach { setGroupExpanded(it, false) }
        }
        if (value <= 0f && expandedCards.isNotEmpty()) {
            expandedCards.clear()
            submit(lastCards)
        }
        applyProgress()
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        applyProgress()
    }

    /**
     * Every item's place, from the collapse progress and the scroll, the iPhone way:
     * - collapsed: the first item rests above the shortcuts, the others behind it as a stack; dragging
     *   up fans them out to their places in the column;
     * - open, near the top: an item passing under the status bar shrinks a little and fades out, so the
     *   content leaves the screen smoothly instead of being cut;
     * - open, near the bottom: items whose top is below [BOTTOM_LINE_DP] are pulled up under the item
     *   above them (keeping [COMPRESS] of their distance), a little smaller, at most [BOTTOM_EDGES] edges
     *   deep: a stack that spreads apart as scrolling brings them up.
     * All of it is translation, scale and alpha; the column keeps its layout and scroll range.
     */
    private fun applyProgress() {
        val shown = items()
        val first = shown.firstOrNull()
        if (first == null) {
            onScrolled?.invoke(0)
            return
        }
        val eased = progress
        val restBottom = stackTop(first) + first.height
        val topEdge = (rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0).toFloat()
        val bottomLine = (height - dp(BOTTOM_LINE_DP)).toFloat()
        val step = dp(STACK_OFFSET_DP).toFloat()
        shown.forEachIndexed { index, item ->
            // Collapsed: bottom-aligned behind the first item, each a little lower and smaller.
            val depth = minOf(index, STACK_DEPTH)
            val collapsedScale = 1f - STACK_SCALE_STEP * depth
            val collapsedY = restBottom + step * depth - item.height - item.top

            // Open: where it is on screen, then the top fade and the bottom stack.
            val screenTop = column.top + item.top - scrollY.toFloat()
            var openY = 0f
            var openScale = 1f
            var openAlpha = 1f
            if (screenTop < topEdge && item.height > 0) {
                val gone = ((topEdge - screenTop) / item.height).coerceIn(0f, 1f)
                openScale = 1f - TOP_SHRINK * gone
                openAlpha = 1f - gone
            }
            if (bottomLine > topEdge && screenTop > bottomLine) {
                val below = screenTop - bottomLine
                val pulled = below * COMPRESS
                openY = pulled - below
                openScale = 1f - (pulled / step * STACK_SCALE_STEP).coerceAtMost(MAX_BOTTOM_SHRINK)
                openAlpha = (1f - (pulled - step * BOTTOM_EDGES) / step).coerceIn(0f, 1f)
            }

            item.pivotX = item.width / 2f
            item.pivotY = item.height.toFloat()
            item.translationY = collapsedY + (openY - collapsedY) * eased
            val scale = collapsedScale + (openScale - collapsedScale) * eased
            item.scaleX = scale
            item.scaleY = scale
            // Only the first item shows when collapsed; the rest fade in as the stack fans out. A fully
            // hidden item is INVISIBLE so it takes no touches behind the others.
            item.alpha = if (index == 0) 1f + (openAlpha - 1f) * eased
            else openAlpha * (eased / FAN_IN).coerceIn(0f, 1f)
            val visibility = if (item.alpha > 0f) View.VISIBLE else View.INVISIBLE
            if (item.visibility != visibility) item.visibility = visibility
        }
        onScrolled?.invoke(if (eased >= 1f) scrollY else 0)
        column.invalidate()
        invalidate()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        applyProgress()
    }

    // endregion

    // region Touch

    private enum class Mode { NONE, UNDECIDED, DRAG, SCROLL, CHILD }

    private var mode = Mode.NONE
    private var downY = 0f
    private var downX = 0f
    private var dragStart = 0f
    private var velocity: VelocityTracker? = null

    /** Height above the bottom left to the stock gestures: the navigation bar plus [UNLOCK_ZONE_DP]. */
    private fun unlockZone(): Int =
        (rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0) + dp(UNLOCK_ZONE_DP)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            mode = Mode.NONE
            if (items().isEmpty() || event.y >= height - unlockZone()) return false
            mode = Mode.UNDECIDED
            downX = event.x
            downY = event.y
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
            // Keep the window root from taking the drag before the list knows its direction.
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (mode == Mode.NONE) return false
        velocity?.addMovement(event)
        if (mode == Mode.UNDECIDED && event.actionMasked == MotionEvent.ACTION_MOVE) decide(event)
        val handled = when (mode) {
            Mode.DRAG -> { drag(event); true }
            Mode.NONE -> false
            // Taps and sideways swipes on cards; the expanded list's own scrolling.
            else -> super.dispatchTouchEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (mode == Mode.DRAG) release(event.actionMasked == MotionEvent.ACTION_CANCEL)
            mode = Mode.NONE
            velocity?.recycle()
            velocity = null
        }
        return handled
    }

    private fun decide(event: MotionEvent) {
        val dx = event.x - downX
        val dy = event.y - downY
        if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
            mode = Mode.CHILD
            return
        }
        if (abs(dy) <= touchSlop || abs(dy) <= abs(dx)) return
        val open = progress >= 1f
        mode = when {
            // Collapsed, finger down: the shade's pull-down, as before.
            progress <= 0f && dy > 0 -> Mode.NONE
            // Open and scrolled: the list scrolls; at its top, a drag down closes it.
            open && (dy < 0 || canScrollVertically(-1)) -> Mode.SCROLL
            else -> Mode.DRAG
        }
        when (mode) {
            Mode.NONE -> {
                cancelChildren(event)
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            Mode.DRAG -> {
                cancelChildren(event)
                dragStart = progress
                downY = event.y
                expansion.beginDrag()
            }
            else -> {}
        }
    }

    private fun drag(event: MotionEvent) {
        if (event.actionMasked != MotionEvent.ACTION_MOVE) return
        expansion.drag(dragStart + (downY - event.y) / travel())
    }

    /** Fling or past halfway opens, else it closes; a cancelled gesture goes back to where it began. */
    private fun release(canceled: Boolean) {
        val tracker = velocity
        tracker?.computeCurrentVelocity(1000)
        val speed = tracker?.yVelocity ?: 0f
        val fling = dp(FLING_DP_PER_S)
        val open = when {
            canceled -> dragStart >= 1f
            speed < -fling -> true
            speed > fling -> false
            else -> progress >= OPEN_THRESHOLD
        }
        expansion.settle(open)
    }

    private fun cancelChildren(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    // endregion

    private fun dp(value: Float) = (value * density).toInt()

    companion object {
        /** Keep the complete collapsed stack above the glass bar, even without an extra count row. */
        const val STACK_BOTTOM_DP = TakuLockscreenBackgroundDrawable.BAR_HEIGHT_DP +
            TakuNotificationGroupView.GAP_DP
        const val CARD_EXPAND_MS = 300L
        /** Open, items whose top is below this line (above the bottom) bunch up into a stack. */
        const val BOTTOM_LINE_DP = 200f
        /** In that stack, items keep this share of their distance below the line. */
        const val COMPRESS = 0.12f
        /** At most this many edges peek out of the bottom stack; deeper items fade. */
        const val BOTTOM_EDGES = 3
        const val MAX_BOTTOM_SHRINK = 0.15f
        /** An item passing under the status bar shrinks by up to this much while it fades. */
        const val TOP_SHRINK = 0.08f
        /** Each item behind it sits this much lower and 5 % smaller, at most two deep. */
        const val STACK_OFFSET_DP = 8f
        const val STACK_SCALE_STEP = 0.05f
        const val STACK_DEPTH = 2
        /** The hidden items are fully visible once the list is this far open. */
        const val FAN_IN = 0.35f
        /** Above the navigation bar, a drag starting this low is left to the stock unlock. */
        const val UNLOCK_ZONE_DP = 40f
        const val MIN_TRAVEL_DP = 160f
        const val OPEN_THRESHOLD = 0.4f
        const val FLING_DP_PER_S = 600f
    }
}
