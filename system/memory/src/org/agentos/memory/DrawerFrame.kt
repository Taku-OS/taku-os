package org.agentos.memory

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs
import org.agentos.design.TakuTheme

/** [content] with a left drawer over it: a horizontal swipe anywhere, or [open] and [close], move [panel]. */
internal class DrawerFrame(context: Context, private val content: View, private val panel: View) : FrameLayout(context) {
    private val scrim = View(context)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var settling: ValueAnimator? = null
    private var velocity: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var downPosition = 0f
    private var dragging = false

    /** 0 closed, 1 open. */
    private var position = 0f

    var isOpen = false
        private set

    init {
        addView(content)
        addView(scrim)
        addView(panel, LayoutParams(0, LayoutParams.MATCH_PARENT))
        scrim.setBackgroundColor(TakuTheme.colors(context).overlaysScrim)
        scrim.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        scrim.setOnClickListener { close() }
        // Touches between the panel's controls must not reach the page below.
        panel.isClickable = true
        move(0f)
    }

    fun open(animate: Boolean = true) = settle(true, animate)

    fun close(animate: Boolean = true) = settle(false, animate)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        panel.layoutParams.width = minOf(TakuTheme.dpInt(context, PANEL_WIDTH), (width * PANEL_MAX_SHARE).toInt())
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        move(position)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        track(event)
        return dragging
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val wasDragging = dragging
        track(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_UP -> if (wasDragging) release()
            MotionEvent.ACTION_CANCEL -> if (wasDragging) settle(isOpen, true)
        }
        return true
    }

    private fun track(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                velocity?.recycle()
                velocity = VelocityTracker.obtain()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val toward = if (isOpen) dx < 0 else dx > 0
                if (!dragging && toward && abs(dx) > touchSlop && abs(dx) > abs(event.y - downY) * 1.5f) {
                    dragging = true
                    settling?.cancel()
                    downX = event.x
                    downPosition = position
                }
                if (dragging && panel.width > 0) move(downPosition + (event.x - downX) / panel.width)
            }
        }
        velocity?.addMovement(event)
    }

    private fun release() {
        dragging = false
        val speed = velocity?.run { computeCurrentVelocity(1000); xVelocity } ?: 0f
        val fling = ViewConfiguration.get(context).scaledMinimumFlingVelocity * 4
        settle(if (abs(speed) > fling) speed > 0 else position > 0.5f, true)
    }

    private fun settle(open: Boolean, animate: Boolean) {
        dragging = false
        settling?.cancel()
        isOpen = open
        // Only the layer on top takes focus and screen-reader navigation.
        content.importantForAccessibility =
            if (open) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        val target = if (open) 1f else 0f
        if (!animate || !isLaidOut) return move(target)
        settling = ValueAnimator.ofFloat(position, target).apply {
            duration = SETTLE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { move(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { settling = null }
            })
            start()
        }
    }

    private fun move(to: Float) {
        position = to.coerceIn(0f, 1f)
        val visible = if (position > 0f) VISIBLE else INVISIBLE
        scrim.visibility = visible
        panel.visibility = visible
        scrim.alpha = position
        panel.translationX = (position - 1f) * panel.width
    }

    override fun onDetachedFromWindow() {
        settling?.cancel()
        // A page opened from the drawer interrupts its closing; it must be closed on return.
        move(if (isOpen) 1f else 0f)
        velocity?.recycle()
        velocity = null
        super.onDetachedFromWindow()
    }

    private companion object {
        const val PANEL_WIDTH = 320f
        const val PANEL_MAX_SHARE = 0.88f
        const val SETTLE_MS = 200L
    }
}
