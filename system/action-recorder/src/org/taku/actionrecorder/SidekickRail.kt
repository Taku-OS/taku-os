package org.taku.actionrecorder

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.transition.ChangeBounds
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** One action on the AI Sidekick edge rail. */
internal data class RailAction(val key: String, val label: String, val icon: Drawable)

/** Edge rail geometry from Figma "Edge shortcuts" (1064:1370 resting, 1064:1309 pressed), in dp. */
internal object RailGeometry {
    const val WIDTH = 72
    const val CAP = 48
    const val CAP_PRESSED = 52
    const val ROW = 56
    const val ROW_PRESSED = 72
    const val ICON = 24
    const val ICON_PRESSED = 32
    /** Icon left edge: centred in the 40dp touch area right of the 32dp inset (24dp inset pressed). */
    const val ICON_START = 40
    const val ICON_START_PRESSED = 32

    fun restingHeight(count: Int) = CAP * 2 + ROW * count
    /** The window always has room for the pressed rail, which grows 12dp up and down. */
    fun pressedHeight(count: Int) = if (count == 0) 0 else CAP_PRESSED * 2 + ROW_PRESSED + ROW * (count - 1)
}

/**
 * The AI Sidekick edge rail: a black shape that grows out of the right screen edge with one
 * icon per action. Touch and hold an action to see its name, slide to another one, and lift to
 * run it; lifting away from the actions does nothing. Dragging from the rounded ends moves the
 * rail up or down. With TalkBack each action is a button.
 */
internal class SidekickRail(context: Context, private val listener: Listener) : FrameLayout(context) {
    interface Listener {
        fun onPressedChanged(index: Int)
        fun onActivate(index: Int)
        fun onDrag(dy: Int)
        fun onDismiss(outside: Boolean)
    }

    private val density = resources.displayMetrics.density
    private val stack = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
    }
    private val top = cap()
    private val bottom = cap()
    private val rows = ArrayList<FrameLayout>()
    private val icons = ArrayList<ImageView>()
    private var actions: List<RailAction> = emptyList()
    private var pressedIndex = -1
    private var dragging = false
    private var lastRawY = 0f

    init {
        clipChildren = false
        clipToPadding = false
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(stack, LayoutParams(dp(RailGeometry.WIDTH), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END))
        stack.addView(top)
        stack.addView(bottom)
        applyPressed()
    }

    private fun cap() = View(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun mirror(left: Boolean) {
        scaleX = if (left) -1f else 1f
        icons.forEach { it.scaleX = scaleX }
    }

    fun setActions(next: List<RailAction>) {
        val sameShape = next.size == actions.size && next.map { it.key } == actions.map { it.key }
        actions = next
        if (!sameShape) {
            pressedIndex = -1
            listener.onPressedChanged(-1)
            rows.forEach { stack.removeView(it) }
            rows.clear()
            icons.clear()
            next.forEachIndexed { index, action ->
                val icon = ImageView(context).apply {
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val row = FrameLayout(context).apply {
                    contentDescription = action.label
                    isFocusable = true
                    // TalkBack activates through the row; touches go through the rail itself.
                    setOnClickListener { listener.onActivate(index) }
                    addView(icon)
                }
                rows.add(row)
                icons.add(icon)
                stack.addView(row, stack.childCount - 1)
            }
            requestLayout()
        }
        next.forEachIndexed { index, action ->
            icons[index].scaleX = scaleX
            icons[index].setImageDrawable(action.icon)
            rows[index].contentDescription = action.label
        }
        applyPressed()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(dp(RailGeometry.WIDTH), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dp(RailGeometry.pressedHeight(actions.size)), MeasureSpec.EXACTLY),
        )
    }

    /** Hit test on the resting layout, so the growing pressed row never shifts the targets. */
    private fun indexAt(y: Float): Int {
        if (actions.isEmpty()) return -1
        val restingTop = (height - dp(RailGeometry.restingHeight(actions.size))) / 2f
        val offset = y - restingTop - dp(RailGeometry.CAP)
        if (offset < 0f || offset >= dp(RailGeometry.ROW) * actions.size) return -1
        return (offset / dp(RailGeometry.ROW)).toInt()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    private var manual = false
    private val back = OnBackInvokedCallback { listener.onDismiss(outside = false) }

    fun handleBack(enabled: Boolean) {
        manual = enabled
        val dispatcher = findOnBackInvokedDispatcher() ?: return
        if (enabled) dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        else dispatcher.unregisterOnBackInvokedCallback(back)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!manual || event.keyCode != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) listener.onDismiss(outside = false)
        return true
    }

    private var cancelled = false

    fun cancelPress() {
        cancelled = true
        dragging = false
        setPressedIndex(-1)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (manual && ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            listener.onDismiss(outside = true)
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) cancelled = false
        if (cancelled) return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val index = indexAt(ev.y)
                dragging = index < 0
                lastRawY = ev.rawY
                if (!dragging) setPressedIndex(index)
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                val dy = (ev.rawY - lastRawY).roundToInt()
                if (dy != 0) {
                    listener.onDrag(dy)
                    lastRawY = ev.rawY
                }
            } else {
                // Sliding well past the label lets go without running anything.
                setPressedIndex(if (ev.x < -dp(CANCEL_DISTANCE)) -1 else indexAt(ev.y))
            }
            MotionEvent.ACTION_UP -> {
                val index = pressedIndex
                setPressedIndex(-1)
                if (!dragging && index >= 0) listener.onActivate(index)
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                setPressedIndex(-1)
                dragging = false
            }
        }
        return true
    }

    private fun setPressedIndex(index: Int) {
        if (index == pressedIndex) return
        pressedIndex = index
        if (ValueAnimator.areAnimatorsEnabled()) {
            TransitionManager.beginDelayedTransition(stack, ChangeBounds().setDuration(PRESS_MS))
        }
        applyPressed()
        if (index >= 0) performHapticFeedback(HapticFeedbackConstants.SEGMENT_TICK)
        listener.onPressedChanged(index)
    }

    private fun applyPressed() {
        val anyPressed = pressedIndex >= 0
        val capHeight = dp(if (anyPressed) RailGeometry.CAP_PRESSED else RailGeometry.CAP)
        top.setBackgroundResource(if (anyPressed) R.drawable.sidekick_morph_top_pressed else R.drawable.sidekick_morph_top)
        bottom.setBackgroundResource(if (anyPressed) R.drawable.sidekick_morph_bottom_pressed else R.drawable.sidekick_morph_bottom)
        top.layoutParams = LinearLayout.LayoutParams(dp(RailGeometry.WIDTH), capHeight)
        bottom.layoutParams = LinearLayout.LayoutParams(dp(RailGeometry.WIDTH), capHeight)
        rows.forEachIndexed { index, row ->
            val pressed = index == pressedIndex
            row.setBackgroundResource(if (pressed) R.drawable.sidekick_morph_surface_pressed else R.drawable.sidekick_morph_surface)
            row.layoutParams = LinearLayout.LayoutParams(
                dp(RailGeometry.WIDTH),
                dp(if (pressed) RailGeometry.ROW_PRESSED else RailGeometry.ROW),
            )
            val size = dp(if (pressed) RailGeometry.ICON_PRESSED else RailGeometry.ICON)
            icons[index].layoutParams = LayoutParams(size, size, Gravity.CENTER_VERTICAL or Gravity.START).apply {
                marginStart = dp(if (pressed) RailGeometry.ICON_START_PRESSED else RailGeometry.ICON_START)
            }
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private companion object {
        const val PRESS_MS = 140L
        const val CANCEL_DISTANCE = 160
    }
}

/**
 * What appears left of the rail while an action is pressed (Figma 1064:1304): the action's name
 * over a feathered white backdrop that follows the rail's silhouette. Never touchable.
 *
 * The frame is 176dp wide and 24dp taller than the pressed rail at each end, with the rail at
 * its right edge. The Figma backdrop also blurs what is behind it; an overlay window cannot blur
 * a feathered region of another app, so only the feathered white (82%) is drawn.
 */
internal class SidekickPressHint(context: Context, style: RecorderStyle) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val feather = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_XY
        alpha = FEATHER_ALPHA
        // Figma: feGaussianBlur stdDeviation 12. Android's blur radius r gives sigma 0.57735r + 0.5.
        val radius = (12f * density - 0.5f) / 0.57735f
        setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val label = TextView(context).apply {
        // Hanken Grotesk/Label/16 Tall, Labels/Primary (light).
        typeface = style.medium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(context.getColor(R.color.taku_content_900))
        letterSpacing = -0.01f
        setLineHeight(TypedValue.COMPLEX_UNIT_SP, 24f)
        maxLines = 1
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private var actionCount = 0

    init {
        clipChildren = true
        layoutDirection = LAYOUT_DIRECTION_LTR
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(feather, LayoutParams(dp(FEATHER_WIDTH), dp(FEATHER_HEIGHT)))
        addView(label, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(RailGeometry.ROW_PRESSED), Gravity.TOP or Gravity.END))
    }

    fun mirror(left: Boolean) {
        scaleX = if (left) -1f else 1f
        label.scaleX = scaleX
        label.gravity = Gravity.CENTER_VERTICAL or (if (left) Gravity.LEFT else Gravity.RIGHT)
    }

    fun setActionCount(count: Int) {
        if (count == actionCount) return
        actionCount = count
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(dp(WIDTH), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dp(RailGeometry.pressedHeight(actionCount) + OUTSET * 2), MeasureSpec.EXACTLY),
        )
    }

    /** Shows [text] beside pressed action [index], or hides the hint for -1. */
    fun show(index: Int, text: String) {
        if (index < 0) {
            visibility = INVISIBLE
            return
        }
        // Figma draws the backdrop for the first (Save) and second (Translate) rows. Later rows
        // of a longer Shortcuts rail reuse the second one, moved down by whole rows.
        feather.setImageResource(if (index == 0) R.drawable.sidekick_feather_save else R.drawable.sidekick_feather_translate)
        feather.translationY = (FEATHER_OFFSET_Y + RailGeometry.ROW * maxOf(0, index - 1)) * density
        label.text = text
        label.layoutParams = (label.layoutParams as LayoutParams).apply {
            marginEnd = dp(LABEL_END)
            topMargin = dp(OUTSET + RailGeometry.CAP_PRESSED + RailGeometry.ROW * index)
        }
        visibility = VISIBLE
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    companion object {
        const val WIDTH = 176
        /** The frame extends this far above and below the pressed rail. */
        const val OUTSET = 24
        private const val FEATHER_WIDTH = 200
        private const val FEATHER_HEIGHT = 347
        private const val FEATHER_OFFSET_Y = -5.333f
        private const val FEATHER_ALPHA = 0.82f
        /** The label ends 20dp into the rail (52dp from the frame's right edge), left of the pressed bulge. */
        private const val LABEL_END = RailGeometry.WIDTH - 20
    }
}

/**
 * Line glyphs for Shortcut icons that have no Taku drawable (`search`, `bolt`, `sparkles`;
 * `share` and `chat` keep the sparkle, as before), drawn in [color] with no background.
 */
internal class SidekickGlyphDrawable(private val icon: String, color: Int) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val s = minOf(b.width(), b.height()) / 2f * 0.9f
        stroke.strokeWidth = (s * 0.17f).coerceAtLeast(2f)
        when (icon) {
            "search" -> {
                canvas.drawCircle(cx - s * 0.15f, cy - s * 0.15f, s * 0.55f, stroke)
                canvas.drawLine(cx + s * 0.25f, cy + s * 0.25f, cx + s * 0.75f, cy + s * 0.75f, stroke)
            }
            "chat" -> {
                canvas.drawRoundRect(cx - s, cy - s * .8f, cx + s * .7f, cy + s * .55f, s * .35f, s * .35f, stroke)
                canvas.drawLine(cx - s * .45f, cy + s * .55f, cx - s * .78f, cy + s, stroke)
                canvas.drawLine(cx - s * .5f, cy - s * .12f, cx + s * .2f, cy - s * .12f, stroke)
                canvas.drawLine(cx - s * .15f, cy - s * .47f, cx - s * .15f, cy + s * .23f, stroke)
            }
            "share" -> {
                for (dy in listOf(-.72f, .72f)) {
                    canvas.drawCircle(cx + s * .6f, cy + s * dy, s * .24f, stroke)
                    canvas.drawLine(cx - s * .45f, cy + s * dy / 6, cx + s * .38f, cy + s * dy * .82f, stroke)
                }
                canvas.drawCircle(cx - s * .67f, cy, s * .24f, stroke)
            }
            "bolt" -> canvas.drawPath(Path().apply {
                moveTo(cx + s * 0.1f, cy - s * 0.85f)
                lineTo(cx - s * 0.55f, cy + s * 0.1f)
                lineTo(cx, cy + s * 0.1f)
                lineTo(cx - s * 0.15f, cy + s * 0.85f)
                lineTo(cx + s * 0.55f, cy - s * 0.1f)
                lineTo(cx, cy - s * 0.1f)
                close()
            }, fill)
            else -> canvas.drawPath(Path().apply {
                moveTo(cx, cy - s * 0.9f)
                quadTo(cx + s * 0.14f, cy - s * 0.14f, cx + s * 0.9f, cy)
                quadTo(cx + s * 0.14f, cy + s * 0.14f, cx, cy + s * 0.9f)
                quadTo(cx - s * 0.14f, cy + s * 0.14f, cx - s * 0.9f, cy)
                quadTo(cx - s * 0.14f, cy - s * 0.14f, cx, cy - s * 0.9f)
                close()
            }, fill)
        }
    }

    override fun setAlpha(alpha: Int) {
        stroke.alpha = alpha
        fill.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        stroke.colorFilter = colorFilter
        fill.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicWidth(): Int = -1
    override fun getIntrinsicHeight(): Int = -1
}
