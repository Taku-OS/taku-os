// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** Index arithmetic for a wheel of [count] values, wrapping (hours, minutes) or clamped (AM/PM). */
internal fun wheelIndex(position: Float, count: Int, wrap: Boolean): Int {
    val index = position.roundToInt()
    return if (wrap) Math.floorMod(index, count) else index.coerceIn(0, count - 1)
}

/**
 * 05.12: one drum column. Five rows on a 52 dp pitch; the selected row is 28 sp, its neighbours
 * 20 sp and fading with distance. Drag, fling and snap; keyboard and TalkBack step one value.
 * Without motion it snaps at once.
 */
internal class SetupWheel(
    context: Context,
    private val values: List<String>,
    private val wrap: Boolean,
    private val describe: (String) -> String,
    private val ink: Int,
    private val motion: () -> Boolean,
    private val changed: (Int) -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val scaled = resources.displayMetrics.scaledDensity
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 28 * scaled; color = ink }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 20 * scaled; color = ink }
    // Row pitch grows with the font so large text never overlaps.
    private val pitch = maxOf(52 * density, big.fontSpacing * 1.25f)
    private val scroller = OverScroller(context)
    private var position = 0f
    private var snap: ValueAnimator? = null
    val selected: Int get() = wheelIndex(position, values.size, wrap)

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            snap?.cancel()
            scroller.forceFinished(true)
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            moveTo(position + dy / pitch)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (!motion()) return false
            scroller.fling(0, (position * pitch).roundToInt(), 0, -vy.roundToInt(), 0, 0,
                if (wrap) Int.MIN_VALUE / 2 else 0, if (wrap) Int.MAX_VALUE / 2 else ((values.size - 1) * pitch).roundToInt())
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            // Tapping a neighbour row selects it.
            val rows = ((e.y - height / 2f) / pitch).roundToInt()
            if (rows != 0) settle(position.roundToInt() + rows.toFloat())
            return true
        }
    })

    init {
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun select(index: Int) {
        position = index.toFloat()
        invalidate()
    }

    private fun moveTo(value: Float) {
        position = if (wrap) value else value.coerceIn(0f, values.size - 1f)
        invalidate()
    }

    private fun settle(target: Float) {
        snap?.cancel()
        val goal = if (wrap) target else target.coerceIn(0f, values.size - 1f)
        if (!motion() || abs(goal - position) < .001f) {
            moveTo(goal)
            done()
            return
        }
        snap = ValueAnimator.ofFloat(position, goal).apply {
            duration = 180
            addUpdateListener { moveTo(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = done()
            })
            start()
        }
    }

    private fun done() {
        changed(selected)
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        contentDescription = describe(values[selected])
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        moveTo(scroller.currY / pitch)
        if (scroller.isFinished) settle(position.roundToInt().toFloat()) else postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestures.onTouchEvent(event)
        if ((event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) &&
            scroller.isFinished) {
            settle(position.roundToInt().toFloat())
        }
        return handled || super.onTouchEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> { step(-1); true }
        KeyEvent.KEYCODE_DPAD_DOWN -> { step(1); true }
        else -> super.onKeyDown(keyCode, event)
    }

    private fun step(rows: Int) = settle(position.roundToInt() + rows.toFloat())

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widest = values.maxOf { big.measureText(it) }
        setMeasuredDimension(resolveSize((widest + 32 * density).roundToInt(), widthMeasureSpec),
            resolveSize((pitch * 5).roundToInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val center = height / 2f
        val first = floor(position).toInt() - 3
        for (i in first..first + 6) {
            if (!wrap && i !in values.indices) continue
            val offset = i - position
            if (abs(offset) > 2.6f) continue
            val text = values[Math.floorMod(i, values.size)]
            val paint = if (abs(offset) < .5f) big else small
            // Neighbours at 55%, the outer rows at 30% (Figma 05.12).
            paint.alpha = (255 * when {
                abs(offset) < .5f -> 1f
                abs(offset) < 1.5f -> .55f
                else -> .3f
            }).roundToInt()
            val y = center + offset * pitch - (paint.descent() + paint.ascent()) / 2
            canvas.drawText(text, width / 2f, y, paint)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.NumberPicker"
        info.contentDescription = describe(values[selected])
        info.isScrollable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { step(1); true }
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { step(-1); true }
        else -> super.performAccessibilityAction(action, arguments)
    }
}

/** Hour, minute and (12-hour) AM/PM drums with the colon between hour and minute. */
internal class SetupTimeWheels(
    context: Context,
    hour24: Int,
    minute: Int,
    private val is24: Boolean,
    ink: Int,
    labels: TimeLabels,
    motion: () -> Boolean,
    private val changed: (Int, Int) -> Unit,
) : LinearLayout(context) {
    class TimeLabels(val hour: (String) -> String, val minute: (String) -> String, val period: (String) -> String,
                     val am: String, val pm: String)

    private val hours = if (is24) (0..23).map { "%02d".format(it) } else (1..12).map { it.toString() }
    private val minutes = (0..59).map { "%02d".format(it) }
    private var h = hour24
    private var m = minute
    val hour get() = h
    val minuteValue get() = m

    private val hourWheel = SetupWheel(context, hours, true, labels.hour, ink, motion) { index ->
        h = if (is24) index else (index + 1) % 12 + if (h >= 12) 12 else 0
        changed(h, m)
    }
    private val minuteWheel = SetupWheel(context, minutes, true, labels.minute, ink, motion) { index ->
        m = index
        changed(h, m)
    }
    private val periodWheel = SetupWheel(context, listOf(labels.am, labels.pm), false, labels.period, ink, motion) { index ->
        h = h % 12 + if (index == 1) 12 else 0
        changed(h, m)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        layoutDirection = LAYOUT_DIRECTION_LTR // hh:mm reads the same in every locale here
        hourWheel.select(if (is24) h else (h + 11) % 12)
        minuteWheel.select(m)
        periodWheel.select(if (h >= 12) 1 else 0)
        val weight = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        addView(hourWheel, LayoutParams(weight))
        addView(TextView(context).apply {
            text = ":"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setTextColor(ink)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(minuteWheel, LayoutParams(weight))
        if (!is24) addView(periodWheel, LayoutParams(weight))
    }
}
