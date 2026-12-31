package org.agentos.nshgenui.activation

import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/**
 * Tells a gesture that moves the page a card is on, up or down in it or sideways to the next one, from one that is the
 * card's: one finger that leaves [touchSlopPx] while nothing in the card claims it. What is in a card claims a gesture as
 * it begins to follow it, and a list lets go of it again at its end, if the page takes it. The gesture keeps the direction
 * it sets off in, which is told as NSH's `ScrollBox.claim` does: both have to come to it with the same event.
 */
internal class PageScroll(private val touchSlopPx: Int) {
    private enum class Direction { UPRIGHT, SIDEWAYS }

    private var undecided = false
    /** The finger came down on something that goes with it. */
    var onFollower = false
        private set
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    /** Which way the finger went last. */
    private var right = 0f
    private var down = 0f
    private var direction: Direction? = null
    /** The event followed last took the finger on in its direction, and not mostly across it. */
    var goesOn = false
        private set

    /** The finger has left the slop, and the gesture has its direction. */
    val hasSetOff get() = direction != null

    /** The page scrolls with the gesture followed so far as soon as nothing in the card claims it. */
    val takesUpright get() = undecided && direction == Direction.UPRIGHT
    /** The same for the page beside it. */
    val takesSideways get() = undecided && direction == Direction.SIDEWAYS && !onFollower

    /**
     * To be told before the card has [event], which may ask what the page takes. A finger that comes down on
     * something that goes with it, which [findFollower] tells, stays there sideways: the claim can come later than the finger
     * sets off.
     */
    fun follow(event: MotionEvent, findFollower: () -> Boolean) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                undecided = true
                direction = null
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                goesOn = false
                onFollower = findFollower()
            }
            MotionEvent.ACTION_MOVE -> {
                val across = event.x - lastX
                val along = event.y - lastY
                if (across != 0f) right = across
                if (along != 0f) down = along
                lastX = event.x
                lastY = event.y
                if (direction == null) direction = directionOf(abs(event.x - downX), abs(event.y - downY))
                goesOn = when (direction) {
                    Direction.UPRIGHT -> along != 0f && abs(along) >= abs(across)
                    Direction.SIDEWAYS -> abs(across) > abs(along)
                    null -> false
                }
            }
            else -> undecided = false
        }
    }

    private fun directionOf(across: Float, along: Float) = when {
        max(across, along) <= touchSlopPx -> null
        across > along -> Direction.SIDEWAYS
        else -> Direction.UPRIGHT
    }

    /** Whether [view] has more to show the way the finger goes. */
    fun isFollowedBy(view: View): Boolean = when (direction) {
        Direction.UPRIGHT -> view.canScrollVertically(if (down < 0) 1 else -1)
        Direction.SIDEWAYS -> view.canScrollHorizontally(if (right < 0) 1 else -1)
        null -> false
    }

    /** True once for a gesture that moves the page. The card has had the event followed last and may have [claimed] it. */
    fun begins(claimed: Boolean): Boolean {
        if (claimed || direction == null) return false
        return (takesUpright || takesSideways).also { undecided = false }
    }
}
