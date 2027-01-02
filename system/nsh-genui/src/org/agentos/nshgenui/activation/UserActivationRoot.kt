package org.agentos.nshgenui.activation

import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import org.agentos.genui.CardControl
import org.agentos.genui.InlineRenderContract.LONG_PRESS_MS
import org.agentos.genui.TapRecognizer
import org.agentos.genui.UserActivation
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot

/**
 * The root of a card's own window. Only this window sees a whole gesture: the app around it hands
 * the touch over as soon as the finger is down. The root therefore decides here whether the user
 * activated the card, and [takeActivation] gives that out once. For the same reason it decides whether the user
 * scrolls the page the card is on or turns to the next one, or holds the card for its menu. The card's part in such a
 * gesture is over: [onPageScroll] gives the touch back, and after [onLongPress] nobody gets the rest of it.
 */
internal class UserActivationRoot(context: Context) : FrameLayout(context) {
    /** Null where the window around the card cannot get a touch back. */
    var onPageScroll: (() -> Unit)? = null
    /** Null where nothing is done with it, and the card keeps a touch however long it is held. */
    var onLongPress: (() -> Unit)? = null
    var onTap: (() -> Unit)? = null
    /** Whether a view goes with a finger that moves sideways on it, though it may not have claimed the touch yet. */
    var followsFinger: (View) -> Boolean = { false }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val taps = TapRecognizer(touchSlop)
    private val pageScroll = PageScroll(touchSlop)
    /** A view in the card asked for the touch, if only until it knows where the finger goes. */
    private var claimed = false
    /** One did since the finger came down, and may have let go of it for a list around it, which claims it with the next move. */
    private var wasClaimed = false
    /**
     * A list let go of the touch while the finger moved. From then on it is with one around it, which took no part in that
     * claim: NSH leaves it to Android's own scrolling, which claims the touch and never lets go of it, not even at its end.
     */
    private var passedOn = false
    /**
     * The views the finger came down on, as far as they still have a part in its gesture. They are kept, not looked up
     * again: a list that scrolls brings others to where the finger came down, and the gesture is none of theirs.
     */
    private var touched = emptyList<View>()
    /** The finger that is down has been still so far. */
    private var held: MotionEvent? = null
    /**
     * The view a list claimed the touch from as the finger came down, whose claim is set aside while the finger is
     * [held]. A list only wants it for the move that leaves the slop (NSH's `ScrollBox.claim`), but until then the
     * views above it would keep a control's claim to themselves: Android passes a claim up no further than to a view
     * that has one. A control's comes from its script, once the DOWN has been delivered, so with the list's set
     * aside [claimed] tells whether a control has the finger.
     */
    private var listClaim: ViewGroup? = null
    private var longPressed = false
    private val longPress = Runnable(::endInLongPress)
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)
    private val latest = AtomicReference<UserActivation?>(null)
    private var activations = 0L
    private var confirmKeyDown = KeyEvent.KEYCODE_UNKNOWN
    val controls = CardControls(this)
    var onControls: ((List<CardControl>) -> Unit)? = null
    // Animated cards may draw every frame. Coalesce semantic snapshots while preserving
    // the per-frame activation watcher and a final refresh when animation stops.
    private val refreshControls = Runnable {
        if (isAttachedToWindow && accessibility?.isEnabled == true) onControls?.let(controls::refresh)
    }
    private var lastSnapshot = -100L
    private fun updateControls() {
        if (onControls == null || handler?.hasCallbacks(refreshControls) == true) return
        val now = SystemClock.uptimeMillis()
        val delay = lastSnapshot + 100L - now
        lastSnapshot = now + delay.coerceAtLeast(0L)
        if (delay > 0) postDelayed(refreshControls, delay) else refreshControls.run()
    }
    private val accessChanged = AccessibilityManager.AccessibilityStateChangeListener { invalidate() }
    private val watchBeforeDraw = ViewTreeObserver.OnPreDrawListener {
        if (accessibility?.isEnabled == true) {
            watchAccessibilityClicks(this)
            updateControls()
        }
        true
    }

    /** The user's last activation if a script may still act on it; it is used up either way. */
    fun takeActivation(): UserActivation? = latest.getAndSet(null)?.takeIf { it.isRecent(SystemClock.uptimeMillis()) }

    // Recorded before the card gets the event, because its script may act while handling it.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            longPressed = false
            wasClaimed = false
            passedOn = false
            touched = viewsUnder(event)
        }
        if (longPressed) return true
        followHold(event)
        // A control's answer to a quick tap can come after the finger is up, and its claim would outlast the touch.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) dropClaims(this)
        if (taps.onTouch(event)) {
            recordActivation()
            onTap?.invoke()
        }
        pageScroll.follow(event) { touched.any(followsFinger) }
        // Asked before the event is scrolled by, as NSH asks a list: one that only comes to its end with it still follows it.
        val aroundIsAtEnd = passedOn && pageScroll.goesOn && !isFollowed()
        val hadClaim = claimed
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_MOVE && hadClaim && !claimed) {
            passedOn = true
            // What let go hears no more of the gesture, even if the finger comes back to where it had more to show.
            if (pageScroll.hasSetOff) touched = touched.filter(pageScroll::isFollowedBy)
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN && held != null) listClaim = dropClaims(this)
        val giveBack = onPageScroll
        val isKept = !aroundIsAtEnd && (claimed || wasClaimed && isFollowed())
        if (giveBack != null && pageScroll.begins(isKept)) {
            endCardTouch(event)
            giveBack()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) touched = emptyList()
        return handled
    }

    /**
     * A list in the card asks the views around it before it lets go of a drag it cannot follow (NSH's
     * `ScrollBox.aroundTakes`). The page is in another window, so this root answers for it, only while a finger is
     * scrolling: at any other time the card would be taken for a scroll container of its own.
     */
    override fun canScrollVertically(direction: Int): Boolean =
        (onPageScroll != null && pageScroll.takesUpright) || super.canScrollVertically(direction)

    override fun canScrollHorizontally(direction: Int): Boolean =
        (onPageScroll != null && pageScroll.takesSideways) || super.canScrollHorizontally(direction)

    /** Whether something the finger came down on has more to show the way it goes. What the card has since removed or hidden has not. */
    private fun isFollowed(): Boolean = touched.any { it.isShown && pageScroll.isFollowedBy(it) }

    private fun viewsUnder(event: MotionEvent): List<View> {
        val origin = Point()
        val seen = Rect()
        getGlobalVisibleRect(seen, origin)
        val x = origin.x + event.x.toInt()
        val y = origin.y + event.y.toInt()
        fun visibleIn(group: ViewGroup): List<View> = (0 until group.childCount).map(group::getChildAt).filter { it.visibility == VISIBLE }
            .flatMap { view -> if (view is ViewGroup) visibleIn(view) + view else listOf(view) }
        return visibleIn(this).filter { it.getGlobalVisibleRect(seen) && seen.contains(x, y) }
    }

    private fun followHold(event: MotionEvent) {
        val start = held
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopHold()
                if (onLongPress == null) return
                held = MotionEvent.obtain(event)
                postDelayed(longPress, LONG_PRESS_MS)
            }
            MotionEvent.ACTION_MOVE -> if (start != null && hypot(event.x - start.x, event.y - start.y) > touchSlop) stopHold()
            else -> stopHold()
        }
    }

    private fun stopHold() {
        removeCallbacks(longPress)
        held?.recycle()
        held = null
        listClaim?.requestDisallowInterceptTouchEvent(true)
        listClaim = null
    }

    /** Takes back every claim in [group]. Returns the view the claim that had reached this root was made on. */
    private fun dropClaims(group: ViewGroup): ViewGroup? {
        var claimedOn: ViewGroup? = null
        for (index in 0 until group.childCount) (group.getChildAt(index) as? ViewGroup)?.let(::dropClaims)?.let { claimedOn = it }
        val reachedRoot = claimed
        group.requestDisallowInterceptTouchEvent(false)
        return claimedOn ?: group.takeIf { reachedRoot && !claimed }
    }

    private fun endInLongPress() {
        val start = held ?: return
        // What goes with the finger has it from the start, however late its script claims it.
        if (!claimed && !pageScroll.onFollower) {
            longPressed = true
            listClaim = null
            // Neither a tap nor a scroll may come of what is left of this touch.
            taps.reset()
            endCardTouch(start)
            onLongPress?.invoke()
        }
        stopHold()
    }

    /** The finger of a quick flick can be up before the touch is given back, and would click what it still presses. */
    private fun endCardTouch(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
        touched = emptyList()
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        claimed = disallowIntercept
        if (disallowIntercept) wasClaimed = true
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (completesConfirm(event)) recordActivation()
        return super.dispatchKeyEvent(event)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        accessibility?.addAccessibilityStateChangeListener(accessChanged)
        viewTreeObserver.addOnPreDrawListener(watchBeforeDraw)
    }

    override fun onDetachedFromWindow() {
        accessibility?.removeAccessibilityStateChangeListener(accessChanged)
        removeCallbacks(refreshControls)
        viewTreeObserver.removeOnPreDrawListener(watchBeforeDraw)
        stopHold()
        touched = emptyList()
        latest.set(null)
        super.onDetachedFromWindow()
    }

    override fun onRequestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
        // A view announces that its semantics changed, which may come without a new frame.
        watchAccessibilityClicks(child)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) postInvalidateOnAnimation()
        return super.onRequestSendAccessibilityEvent(child, event)
    }

    private fun recordActivation() {
        latest.set(UserActivation(++activations, SystemClock.uptimeMillis()))
    }

    private fun completesConfirm(event: KeyEvent): Boolean {
        if (event.keyCode !in CONFIRM_KEYS) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) confirmKeyDown = event.keyCode
            return false
        }
        val completed = event.action == KeyEvent.ACTION_UP && !event.isCanceled && confirmKeyDown == event.keyCode
        confirmKeyDown = KeyEvent.KEYCODE_UNKNOWN
        return completed
    }

    /**
     * An accessibility service clicks a view directly, without a touch or an event its parents see,
     * so each view that can be clicked reports it through its delegate. NSH replaces the delegates
     * when a card changes; a view it has just replaced one on is watched again before the next frame.
     */
    private fun watchAccessibilityClicks(view: View) {
        val delegate = view.accessibilityDelegate
        if (delegate !is ClickWatcher && (delegate != null || view.isClickable)) {
            view.accessibilityDelegate = ClickWatcher(delegate ?: AccessibilityDelegate(), ::recordActivation)
        }
        if (view is ViewGroup) for (index in 0 until view.childCount) watchAccessibilityClicks(view.getChildAt(index))
    }

    /** Behaves as [target] and reports the clicks accessibility services perform. */
    private class ClickWatcher(private val target: AccessibilityDelegate, private val onClick: () -> Unit) : AccessibilityDelegate() {
        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            if (action == AccessibilityNodeInfo.ACTION_CLICK) onClick()
            return target.performAccessibilityAction(host, action, args)
        }

        override fun sendAccessibilityEvent(host: View, eventType: Int) = target.sendAccessibilityEvent(host, eventType)
        override fun sendAccessibilityEventUnchecked(host: View, event: AccessibilityEvent) = target.sendAccessibilityEventUnchecked(host, event)
        override fun dispatchPopulateAccessibilityEvent(host: View, event: AccessibilityEvent) = target.dispatchPopulateAccessibilityEvent(host, event)
        override fun onPopulateAccessibilityEvent(host: View, event: AccessibilityEvent) = target.onPopulateAccessibilityEvent(host, event)
        override fun onInitializeAccessibilityEvent(host: View, event: AccessibilityEvent) = target.onInitializeAccessibilityEvent(host, event)
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) = target.onInitializeAccessibilityNodeInfo(host, info)
        override fun addExtraDataToAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo, extraDataKey: String, arguments: Bundle?) =
            target.addExtraDataToAccessibilityNodeInfo(host, info, extraDataKey, arguments)
        override fun onRequestSendAccessibilityEvent(host: ViewGroup, child: View, event: AccessibilityEvent) =
            target.onRequestSendAccessibilityEvent(host, child, event)
        override fun getAccessibilityNodeProvider(host: View) = target.getAccessibilityNodeProvider(host)
    }

    private companion object {
        /** The keys `View` treats as a click on the focused view. */
        val CONFIRM_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE,
        )
    }
}
