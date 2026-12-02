package com.android.systemui.taku.lockscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.TextView
import kotlin.math.abs

/**
 * One app's notifications ([TakuNotificationGroup]) on the lock screen, like an iPhone group.
 *
 * Collapsed: the newest card in front; the next [TakuNotificationGroup.stackVisible] − 1 cards peek
 * out below it, each [PEEK_DP] lower and inset [PEEK_INSET_DP] on each side (Figma 979:544).
 * Only their surface is drawn while stacked; content appears when the group opens. With more than one
 * notification, the front card's picture carries a badge with the group's count, and a `+N` pill under
 * the stack counts the ones that do not show. Opening or dismissing the front card (its own tap and
 * swipe) brings the next one forward. A tap on the peeking cards or the pill opens the group.
 *
 * Expanded: every card of the group (at most [TakuNotificationGroups.MAX_PER_GROUP]) as a column,
 * with a "Collapse" label above that closes it again.
 *
 * Only the cards' translation and scale are set here; [TakuNotificationListView] moves and fades the
 * whole group while scrolling.
 */
class TakuNotificationGroupView(context: Context) : ViewGroup(context) {
    private val density = resources.displayMetrics.density
    private val cards = LinkedHashMap<String, TakuNotificationCardView>()
    private var group: TakuNotificationGroup? = null
    private val showLess = TextView(context).apply {
        text = context.getString(SHOW_LESS)
        typeface = TakuLockscreenFonts.hankenGroteskMedium
        textSize = 14f
        setTextColor(Color.WHITE)
        val h = dp(12f).toInt()
        val v = dp(6f).toInt()
        setPadding(h, v, h, v)
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(PILL_FILL)
            cornerRadius = dp(16f)
        }
        visibility = GONE
        setOnClickListener { setExpanded(false) }
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BADGE_INK
        textAlign = Paint.Align.CENTER
        typeface = TakuLockscreenFonts.hankenGroteskMedium
        textSize = 12f * resources.displayMetrics.scaledDensity
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PILL_FILL }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = TakuLockscreenFonts.hankenGroteskMedium
        textSize = 13f * resources.displayMetrics.scaledDensity
    }
    private val pill = RectF()
    private val pictureRect = Rect()
    private val surfacePath = Path()
    private val surfaceBounds = RectF()
    private val peekPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PEEK_FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /** Open as a column. The list remembers it per group while the lock screen shows. */
    var expanded = false
        private set
    var onExpandedChange: ((String, Boolean) -> Unit)? = null
    var callbacks: TakuNotificationCardView.Callbacks? = null
        set(value) {
            field = value
            cards.values.forEach { it.callbacks = value }
        }

    init {
        isChildrenDrawingOrderEnabled = true
        clipChildren = false
        clipToPadding = false
        addView(showLess)
    }

    val key: String? get() = group?.key

    /** The cards in group order (newest first). */
    private fun ordered(): List<TakuNotificationCardView> = group?.cards?.mapNotNull { cards[it.key] }.orEmpty()

    fun bind(next: TakuNotificationGroup, expandedNow: Boolean, expandedCards: Set<String> = emptySet(),
             runs: Map<String, TakuAiRun> = emptyMap()) {
        val animate = group != null && isLaidOut
        group = next
        expanded = expandedNow && next.count > 1
        val keys = next.cards.mapTo(HashSet()) { it.key }
        cards.keys.filter { it !in keys }.forEach { key -> cards.remove(key)?.let(::removeView) }
        next.cards.forEach { card ->
            val view = cards.getOrPut(card.key) {
                TakuNotificationCardView(context).also {
                    it.callbacks = callbacks
                    addView(it)
                }
            }
            view.bind(card, card.key in expandedCards, runs[card.key])
        }
        showLess.visibility = if (expanded) VISIBLE else GONE
        pendingAnimation = animate
        requestLayout()
        invalidate()
    }

    fun contains(key: String): Boolean = key in cards

    /** Whether [key] is the front card (the only one fully shown while collapsed). */
    fun isFront(key: String): Boolean = group?.cards?.firstOrNull()?.key == key

    fun restore(key: String): Boolean {
        val view = cards[key] ?: return false
        view.resetSwipe()
        return true
    }

    fun setExpanded(value: Boolean) {
        val target = value && (group?.count ?: 0) > 1
        if (target == expanded) return
        expanded = target
        showLess.visibility = if (target) VISIBLE else GONE
        pendingAnimation = true
        group?.key?.let { onExpandedChange?.invoke(it, target) }
        requestLayout()
    }

    // region Layout

    private var pendingAnimation = false
    /** Where each card sits in this view, before the stack transform. */
    private val tops = HashMap<View, Int>()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val childWidth = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        showLess.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), unspecified)
        val ordered = ordered()
        ordered.forEach { it.measure(childWidth, unspecified) }
        val front = ordered.firstOrNull()?.measuredHeight ?: 0
        val g = group
        val height = when {
            ordered.isEmpty() || g == null -> 0
            expanded -> showLess.measuredHeight + dp(GAP_DP).toInt() +
                ordered.sumOf { it.measuredHeight } + dp(GAP_DP).toInt() * (ordered.size - 1)
            else -> front + dp(PEEK_DP).toInt() * (g.stackVisible - 1) +
                (if (g.hidden > 0) dp(PILL_ROW_DP).toInt() else 0)
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val ordered = ordered()
        val g = group ?: return
        val front = ordered.firstOrNull() ?: return
        var y = 0
        if (expanded) {
            showLess.layout(width - showLess.measuredWidth, 0, width, showLess.measuredHeight)
            y = showLess.measuredHeight + dp(GAP_DP).toInt()
        }
        ordered.forEachIndexed { index, card ->
            val top = if (expanded) y else 0
            card.layout(0, top, width, top + card.measuredHeight)
            if (expanded) y += card.measuredHeight + dp(GAP_DP).toInt()
            tops[card] = top
            place(card, index, g, front.measuredHeight)
        }
        pendingAnimation = false
    }

    /**
     * Expanded: in place. Collapsed: the front card in place; card [index] behind it, its bottom
     * [PEEK_DP] × index below the front card's bottom and a little smaller; cards past the stack sit at
     * its last step, invisible, ready to come forward.
     */
    private fun place(card: TakuNotificationCardView, index: Int, g: TakuNotificationGroup, frontHeight: Int) {
        val ty: Float
        val scale: Float
        val alpha: Float
        if (expanded || index == 0) {
            ty = 0f
            scale = 1f
            alpha = 1f
        } else {
            val step = minOf(index, g.stackVisible - 1).coerceAtLeast(1)
            ty = frontHeight + dp(PEEK_DP) * step - card.measuredHeight
            scale = (1f - dp(PEEK_INSET_DP) * 2f * step / card.measuredWidth.coerceAtLeast(1))
                .coerceAtLeast(0f)
            alpha = if (index < g.stackVisible) 1f else 0f
        }
        card.pivotX = card.measuredWidth / 2f
        card.pivotY = card.measuredHeight.toFloat()
        // Hidden cards take no touches; peeking ones are opened through the group (onInterceptTouchEvent).
        card.visibility = if (alpha > 0f) VISIBLE else INVISIBLE
        card.importantForAccessibility = if (expanded || index == 0) IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (pendingAnimation && card.isLaidOut && card.card != null) {
            card.animate().translationY(ty).scaleX(scale).scaleY(1f).alpha(alpha)
                .setUpdateListener { invalidate() }
                .setDuration(MOVE_MS).setInterpolator(EASE).start()
        } else {
            card.animate().cancel()
            card.translationY = ty
            card.scaleX = scale
            card.scaleY = 1f
            card.alpha = alpha
        }
    }

    /**
     * Collapsed, the front card is drawn last (on top, and first to get touches); each card behind it
     * earlier. Children are in arrival order, so the order comes from the group, not the child index.
     */
    override fun getChildDrawingOrder(childCount: Int, drawingPosition: Int): Int {
        if (expanded) return drawingPosition
        val back = ordered().asReversed().map(::indexOfChild).filter { it >= 0 }
        val rest = (0 until childCount).filter { it !in back }
        return (rest + back).getOrElse(drawingPosition) { drawingPosition }
    }

    // endregion

    /**
     * Glass surfaces must not composite another notification's text through the front card.
     * Exclude nearer rounded surfaces before drawing a rear card, including during the transition.
     * In the resting stack the rear layers are just surface/300 shells, not mini notifications.
     * Use parent coordinates so the corner radius stays 24 dp as the width changes.
     */
    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        val ordered = ordered()
        val index = ordered.indexOf(child)
        if (index < 0) return super.drawChild(canvas, child, drawingTime)
        val checkpoint = canvas.save()
        try {
            for (nearer in ordered.take(index)) {
                if (nearer.visibility != VISIBLE || nearer.alpha == 0f) continue
                outline(nearer)
                canvas.clipOutPath(surfacePath)
            }
            if (!expanded && index > 0) {
                outline(child)
                peekPaint.alpha = (255f * 0.16f * child.alpha).toInt()
                canvas.drawPath(surfacePath, peekPaint)
                drawRim(canvas, child, 0.24f)
                return false
            }
            val animating = super.drawChild(canvas, child, drawingTime)
            outline(child)
            drawRim(canvas, child, 1f)
            return animating
        } finally {
            canvas.restoreToCount(checkpoint)
        }
    }

    private fun outline(view: View) {
        surfaceBounds.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        view.matrix.mapRect(surfaceBounds)
        surfaceBounds.offset(view.left.toFloat(), view.top.toFloat())
        surfacePath.rewind()
        surfacePath.addRoundRect(surfaceBounds, dp(24f), dp(24f), Path.Direction.CW)
    }

    /** Figma's glass light is top-left (315 degrees), intensity 1 on the front and .24 behind.
     * Reuse the native lockscreen glass rim; keep it inside the surface so adjacent layers stay crisp.
     */
    private fun drawRim(canvas: Canvas, view: View, intensity: Float) {
        val stroke = dp(TakuGlass.RIM_DP)
        surfaceBounds.inset(stroke / 2f, stroke / 2f)
        rimPaint.strokeWidth = stroke
        rimPaint.alpha = (255f * intensity * view.alpha).toInt()
        rimPaint.shader = LinearGradient(surfaceBounds.left, surfaceBounds.top,
            surfaceBounds.right, surfaceBounds.bottom, TakuGlass.RIM_LIGHT, TakuGlass.RIM_DARK,
            Shader.TileMode.CLAMP)
        val radius = (dp(24f) - stroke / 2f).coerceAtLeast(0f)
        canvas.drawRoundRect(surfaceBounds, radius, radius, rimPaint)
    }

    // region Badge and +N

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val g = group ?: return
        if (expanded) return
        val front = ordered().firstOrNull() ?: return
        if (g.count > 1) drawBadge(canvas, front, g.count)
        if (g.hidden > 0) drawPill(canvas, g.hidden)
    }

    /** The count on the front card's picture, top right, as on an iPhone. */
    private fun drawBadge(canvas: Canvas, front: TakuNotificationCardView, count: Int) {
        val picture = front.findViewWithTag<View>(TakuNotificationCardView.PICTURE_TAG)
        val radius = dp(BADGE_RADIUS_DP)
        val (cx, cy) = if (picture != null && picture.isLaidOut) {
            picture.getDrawingRect(pictureRect)
            offsetDescendantRectToMyCoords(picture, pictureRect)
            pictureRect.right.toFloat() - radius * 0.4f to pictureRect.top.toFloat() + radius * 0.4f
        } else {
            front.left + dp(16f) to front.top + dp(16f)
        }
        val label = count.toString()
        val half = maxOf(radius, badgeText.measureText(label) / 2f + dp(5f))
        canvas.drawRoundRect(cx - half, cy - radius, cx + half, cy + radius, radius, radius, badgePaint)
        canvas.drawText(label, cx, cy - (badgeText.ascent() + badgeText.descent()) / 2f, badgeText)
    }

    private fun drawPill(canvas: Canvas, hidden: Int) {
        val label = "+$hidden"
        val w = pillText.measureText(label) + dp(20f)
        val h = dp(22f)
        val right = width - dp(8f)
        val bottom = height.toFloat()
        pill.set(right - w, bottom - h, right, bottom)
        canvas.drawRoundRect(pill, h / 2f, h / 2f, pillPaint)
        canvas.drawText(label, pill.centerX(), pill.centerY() - (pillText.ascent() + pillText.descent()) / 2f, pillText)
    }

    // endregion

    // region Touch: the peek and the pill open the group

    private var downY = 0f
    private var downX = 0f
    private var tapping = false

    /** Collapsed, below the front card: the peeking cards and the pill. */
    private fun inPeek(y: Float): Boolean {
        if (expanded) return false
        val front = ordered().firstOrNull() ?: return false
        return (group?.count ?: 0) > 1 && y > front.bottom
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
        event.actionMasked == MotionEvent.ACTION_DOWN && inPeek(event.y)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tapping = inPeek(event.y)
                downX = event.x
                downY = event.y
                return tapping
            }
            MotionEvent.ACTION_MOVE -> if (abs(event.x - downX) > dp(8f) || abs(event.y - downY) > dp(8f)) tapping = false
            MotionEvent.ACTION_UP -> if (tapping) {
                tapping = false
                performClick()
                setExpanded(true)
            }
            MotionEvent.ACTION_CANCEL -> tapping = false
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // endregion

    private fun dp(value: Float) = value * density

    companion object {
        const val PEEK_DP = 8f
        const val PEEK_INSET_DP = 12f
        const val GAP_DP = 8f
        const val PILL_ROW_DP = 28f
        const val BADGE_RADIUS_DP = 11f
        const val MOVE_MS = 320L
        private val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
        private val PILL_FILL = Color.argb(0.24f, 1f, 1f, 1f)
        private val PEEK_FILL = Color.argb(0.16f, 1f, 1f, 1f)
        private val BADGE_INK = Color.rgb(0x1B, 0x1B, 0x1B)
        /** "Collapse", the framework's own string for closing an expanded notification. */
        private val SHOW_LESS = com.android.internal.R.string.expand_button_content_description_expanded
    }
}
