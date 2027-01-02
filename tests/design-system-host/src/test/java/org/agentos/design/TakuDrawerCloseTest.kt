// SPDX-License-Identifier: Apache-2.0
package org.agentos.design

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer

/** Closes the drawer by its button, and while its window or its activity goes away under it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h917dp-420dpi")
class TakuDrawerCloseTest {
    private lateinit var activity: Activity
    private lateinit var drawer: TakuDrawer
    private var onChoice = {}
    private val heard = mutableListOf<String>()
    private val dismissed get() = heard.count { it == "dismiss" }

    @Before
    fun openDrawer() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(FRAME_MS))
        activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        drawer = TakuDrawer(activity).apply {
            setTitle("Memory")
            setItems(listOf(TakuDrawerItem("Timeline", TakuIcon.CLOCK) {}, TakuDrawerItem("Settings", TakuIcon.SETTINGS) { onChoice() }), 0)
            setOnCancelListener { heard += "cancel" }
            setOnDismissListener { heard += "dismiss" }
            show()
        }
        frames(SETTLED)
    }

    private val decor get() = drawer.window!!.decorView
    private val root get() = decor.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
    private val openness get() = root.getChildAt(0).alpha

    private fun frames(count: Int) = repeat(count) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MS)) }

    private fun settings(view: View = root): View? = when (view) {
        is TakuMenuItem -> view.takeIf { !it.isSelected }
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { settings(view.getChildAt(it)) }
        else -> null
    }

    private fun assertSlidingOut() {
        frames(4)
        assertTrue("on its way out: $openness", drawer.isShowing && openness in 0.001f..0.999f)
    }

    @Test
    fun aChoiceThatEndsTheActivityRemovesItAtOnce() {
        onChoice = {
            activity.finish()
            drawer.dismiss()
            assertFalse(drawer.isShowing)
        }
        settings()!!.performClick()
        frames(SETTLED)
        assertFalse(decor.isAttachedToWindow)
        assertEquals(1, dismissed)
    }

    @Test
    fun anActivityThatEndsWhileItSlidesOutRemovesItAtOnce() {
        drawer.dismiss()
        assertSlidingOut()
        activity.finish()
        drawer.dismiss()
        assertFalse(drawer.isShowing)
        frames(SETTLED)
        assertEquals(1, dismissed)
    }

    @Test
    fun aWindowTakenAwayWhileItSlidesOutIsNotRemovedAgain() {
        drawer.dismiss()
        assertSlidingOut()
        val left = openness
        activity.windowManager.removeViewImmediate(decor)
        frames(SETTLED)
        assertEquals("the slide ends with the window", left, openness, 0f)
        drawer.dismiss()
    }

    @Test
    fun itOpensAndClosesAgainAfterItWasRemoved() {
        drawer.dismiss()
        frames(SETTLED)
        assertFalse(drawer.isShowing)
        drawer.show()
        frames(SETTLED)
        assertEquals(1f, openness, 0f)
        drawer.dismiss()
        frames(SETTLED)
        assertFalse(drawer.isShowing)
        assertEquals(2, dismissed)
    }

    @Test
    fun aCancelThatTurnsAroundIsNotHeardAndTheNextOneIs() {
        drawer.cancel()
        assertSlidingOut()
        drawer.show()
        frames(SETTLED)
        assertEquals(1f, openness, 0f)
        assertEquals("it stayed", emptyList<String>(), heard)
        drawer.cancel()
        assertSlidingOut()
        assertEquals("still leaving", emptyList<String>(), heard)
        frames(SETTLED)
        assertFalse(drawer.isShowing)
        assertEquals(listOf("cancel", "dismiss"), heard)
    }

    @Test
    fun aDismissAfterACancelThatTurnedAroundIsNoCancel() {
        drawer.cancel()
        assertSlidingOut()
        drawer.show()
        drawer.dismiss()
        frames(SETTLED)
        assertFalse(drawer.isShowing)
        assertEquals(listOf("dismiss"), heard)
    }

    @Test
    fun aCancelIsHeardWhenItsActivityTakesTheWindowAway() {
        drawer.cancel()
        assertSlidingOut()
        activity.windowManager.removeViewImmediate(decor)
        frames(SETTLED)
        assertEquals(listOf("cancel"), heard)
    }

    private fun tapBesideCloseButton(dxDp: Float, dyDp: Float) {
        val button = drawer.closeButton
        val at = IntArray(2)
        button.getLocationInWindow(at)
        val x = at[0] + button.width / 2f + TakuTheme.dp(activity, dxDp)
        val y = at[1] + button.height / 2f + TakuTheme.dp(activity, dyDp)
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            MotionEvent.obtain(time, time, action, x, y, 0).also(decor::dispatchTouchEvent).recycle()
        }
        frames(SETTLED)
    }

    @Test fun theCloseButtonTakesTouchesAboveIt() { tapBesideCloseButton(0f, -23f); assertFalse(drawer.isShowing) }
    @Test fun theCloseButtonTakesTouchesBelowIt() { tapBesideCloseButton(0f, 23f); assertFalse(drawer.isShowing) }
    @Test fun theCloseButtonTakesTouchesBeforeIt() { tapBesideCloseButton(-23f, 0f); assertFalse(drawer.isShowing) }
    @Test fun theCloseButtonTakesTouchesAfterIt() { tapBesideCloseButton(23f, 0f); assertFalse(drawer.isShowing) }
    @Test fun theCloseButtonLeavesTouchesFurtherAway() { tapBesideCloseButton(0f, 26f); assertTrue(drawer.isShowing) }

    @Test
    fun theLargerTouchAreaMovesNothing() {
        val button = drawer.closeButton
        val at = IntArray(2)
        button.getLocationInWindow(at)
        val size = TakuTheme.dpInt(activity, 32f)
        assertEquals(size, button.width)
        assertEquals(size, button.height)
        assertEquals("16dp from the panel's edge", TakuTheme.dp(activity, 320f - 16f), (at[0] + button.width).toFloat(), 1f)
        assertEquals("centered in a 40dp heading under 12dp of space", TakuTheme.dp(activity, 12f + 20f), at[1] + button.height / 2f, 1f)
        val divider = (root.getChildAt(1) as ViewGroup).getChildAt(1)
        divider.getLocationInWindow(at)
        assertEquals("8dp under the heading", TakuTheme.dp(activity, 12f + 40f + 8f), at[1].toFloat(), 1f)
    }

    private companion object {
        const val FRAME_MS = 16L
        const val SETTLED = 30
    }
}
