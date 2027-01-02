package org.agentos.design

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.PathInterpolator

/**
 * A value that eases to its target from wherever it is, so a change midway turns around without a jump
 * and never blocks input. It lands at once while [view] is not on screen or animations are off (Reduce
 * Motion). [onFrame] draws the value; it must not lay out.
 */
internal class EasedValue(private val view: View, private val durationMs: Long, private val onFrame: (Float) -> Unit) {
    var value = 0f
        private set
    private var animator: ValueAnimator? = null
    private var velocity = 0f

    /**
     * Puts the value where a finger has it, ending a move underway. The next [moveTo] sets off at [velocity]
     * (per ms), so what the finger lets go of neither stalls nor jumps.
     */
    fun follow(at: Float, velocity: Float = 0f) {
        animator?.cancel()
        animator = null
        this.velocity = velocity
        value = at
        onFrame(value)
    }

    fun moveTo(target: Float, animate: Boolean = true, onArrive: (() -> Unit)? = null) {
        // The share of the way it already covers per ms; a velocity away from the target gives none.
        val headStart = if (value == target) 0f else maxOf(0f, velocity / (target - value))
        if (value == target || !animate || !view.isAttachedToWindow || !view.isLaidOut || !ValueAnimator.areAnimatorsEnabled()) {
            follow(target)
            onArrive?.invoke()
            return
        }
        animator?.cancel()
        velocity = 0f
        animator = ValueAnimator.ofFloat(value, target).apply {
            duration = if (headStart * durationMs > STEEPEST) (STEEPEST / headStart).toLong() else durationMs
            interpolator = if (headStart > 0f) easeOut(headStart * duration) else EASE_OUT
            addUpdateListener {
                val arrived = it.animatedFraction >= 1f
                value = if (arrived) target else it.animatedValue as Float
                onFrame(value)
                if (arrived) onArrive?.invoke()
            }
            start()
        }
    }

    /** Lands on the target now; call when the view leaves the window. */
    fun finish() {
        animator?.end()
        animator = null
    }

    companion object {
        /** A control's own state: checked, selected. */
        const val STATE_MS = 150L
        /** Something that travels: a segment's thumb, a drawer. */
        const val TRAVEL_MS = 220L
        private const val EASE_IN_X = 0.2f
        /** The steepest start the curve can take; anything faster arrives sooner instead. */
        private const val STEEPEST = 1f / EASE_IN_X
        private val EASE_OUT = easeOut(0f)

        /** The library's ease-out, leaving at [slope] times its average speed. */
        private fun easeOut(slope: Float) = PathInterpolator(EASE_IN_X, EASE_IN_X * slope, 0f, 1f)
    }
}
