// SPDX-License-Identifier: Apache-2.0
package org.agentos.design

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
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

/** Drags the drawer with a finger, frame by frame, through the window's own touch dispatch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h917dp-420dpi")
class TakuDrawerDragTest {
    private lateinit var activity: Activity
    private lateinit var drawer: TakuDrawer
    private val chosen = ArrayList<String>()
    private var cancelled = 0
    private var fingerX = 0f
    private var fingerY = 0f
    private var downAt = 0L

    @Before
    fun openDrawer() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(FRAME_MS))
        activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        drawer = TakuDrawer(activity).apply {
            setTitle("Memory")
            setItems(List(30) { place -> TakuDrawerItem("Place $place", TakuIcon.CLOCK) { chosen += "Place $place" } }, 0)
            setOnCancelListener { cancelled++ }
            show()
        }
        frames(SETTLED)
        assertEquals(1f, openness, 0f)
    }

    private val root get() = drawer.window!!.decorView.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
    private val openness get() = root.getChildAt(0).alpha
    private val panel get() = root.getChildAt(1)
    private val width get() = TakuTheme.dp(activity, 320f)

    private fun frames(count: Int) = repeat(count) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MS)) }

    private fun touch(action: Int) {
        if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, fingerX, fingerY, 0)
        drawer.window!!.decorView.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun down(x: Float, y: Float = 700f) {
        fingerX = x
        fingerY = y
        touch(MotionEvent.ACTION_DOWN)
    }

    private fun move(dx: Float, dy: Float = 0f, steps: Int = 10) = repeat(steps) {
        fingerX += dx / steps
        fingerY += dy / steps
        frames(1)
        touch(MotionEvent.ACTION_MOVE)
    }

    /** Keeps the finger still long enough to have no speed left. */
    private fun rest() = repeat(10) {
        frames(1)
        touch(MotionEvent.ACTION_MOVE)
    }

    private fun up() = touch(MotionEvent.ACTION_UP)

    private val places get() = menuItems(root).first().parent.parent as ScrollView

    private fun menuItems(view: View): List<TakuMenuItem> =
        if (view is TakuMenuItem) listOf(view)
        else (view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { menuItems(group.getChildAt(it)) } }.orEmpty()

    @Test
    fun panelAndScrimFollowTheFingerBothWays() {
        down(600f)
        move(-width / 4)
        val partly = openness
        assertTrue("a quarter of the way: $partly", partly in 0.75f..0.85f)
        assertEquals(-width * (1f - partly), panel.translationX, 1f)
        move(-width / 4)
        assertEquals("exactly as far as the finger", partly - 0.25f, openness, 0.01f)
        move(width)
        assertEquals("no further than open", 1f, openness, 0f)
        assertEquals(0f, panel.translationX, 0f)
        assertTrue(chosen.isEmpty())
    }

    @Test
    fun letGoPastHalfwayItLeaves() {
        down(800f)
        move(-width * 0.7f)
        rest()
        val held = openness
        up()
        assertEquals("sets off from under the finger", held, openness, 0f)
        frames(4)
        assertEquals(0, cancelled)
        assertTrue("still on its way out", drawer.isShowing && openness in 0.001f..held)
        frames(SETTLED)
        assertFalse(drawer.isShowing)
        assertEquals(1, cancelled)
        assertTrue("a drag is not a tap", chosen.isEmpty())
    }

    @Test
    fun letGoBeforeHalfwayItSettlesOpen() {
        down(800f)
        move(-width * 0.3f)
        rest()
        up()
        assertTrue(openness < 0.8f)
        frames(SETTLED)
        assertEquals(1f, openness, 0f)
        assertTrue(drawer.isShowing)
        assertEquals(0, cancelled)
    }

    @Test
    fun aFlingLeavesEarlyAndKeepsItsSpeed() {
        down(800f)
        move(-width * 0.3f, steps = 5)
        val held = openness
        val perFrame = width * 0.3f / 5 / width
        assertTrue("not halfway: $held", held > 0.7f)
        up()
        frames(2)
        assertTrue("does not stall: $held to $openness", held - openness > perFrame)
        frames(SETTLED)
        assertFalse(drawer.isShowing)
    }

    @Test
    fun aFlingBackOpensItFromPastHalfway() {
        down(900f)
        move(-width)
        move(width * 0.35f, steps = TURNED)
        assertTrue("past halfway: $openness", openness < 0.5f)
        up()
        frames(SETTLED)
        assertEquals(1f, openness, 0f)
        assertEquals(0, cancelled)
    }

    @Test
    fun aFingerTakesItOverWhileItSettles() {
        down(800f)
        move(-width * 0.4f)
        rest()
        up()
        frames(4)
        val settling = openness
        assertTrue("on its way: $settling", settling in 0.62f..0.98f)
        down(800f)
        move(-60f, steps = 1)
        val taken = openness
        frames(5)
        assertEquals("the finger holds it", taken, openness, 0f)
        move(-width * 0.1f)
        assertEquals("and leads on from there", taken - 0.1f, openness, 0.01f)
    }

    @Test
    fun backUnderTheFingerWins() {
        down(800f)
        move(-width * 0.2f)
        drawer.cancel()
        move(width * 0.2f, steps = 3)
        frames(SETTLED)
        assertFalse(drawer.isShowing)
    }

    @Test
    fun scrollingThePlacesIsNotADrag() {
        down(400f, 1500f)
        move(-20f, dy = -200f, steps = 4)
        val scrolled = places.scrollY
        assertTrue("scrolls", scrolled > 0)
        move(-width * 0.4f)
        assertEquals("and keeps the touch", 1f, openness, 0f)
        up()
        frames(SETTLED)
        assertTrue(drawer.isShowing)
    }

    @Test
    fun aTapThatTremblesStillChooses() {
        val item = menuItems(root)[2]
        val at = IntArray(2)
        item.getLocationInWindow(at)
        down(at[0] + 80f, at[1] + item.height / 2f)
        move(-6f, steps = 1)
        up()
        frames(1)
        assertEquals(listOf("Place 2"), chosen)
    }

    @Test
    fun aDragOnTheScrimIsNotATapOnIt() {
        down(1000f)
        move(-width * 0.1f)
        rest()
        up()
        frames(SETTLED)
        assertTrue(drawer.isShowing)
        assertEquals(0, cancelled)
    }

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w412dp-h917dp-420dpi")
    fun rightToLeftItLeavesToTheRight() {
        assertEquals(View.LAYOUT_DIRECTION_RTL, root.layoutDirection)
        down(500f)
        move(-width * 0.3f)
        assertEquals("away from its edge nothing moves", 1f, openness, 0f)
        up()
        down(300f)
        move(width * 0.7f)
        rest()
        assertEquals(width * (1f - openness), panel.translationX, 1f)
        assertTrue(openness < 0.5f)
        up()
        frames(SETTLED)
        assertFalse(drawer.isShowing)
    }

    private companion object {
        const val FRAME_MS = 16L
        const val SETTLED = 30
        /** Long enough for Robolectric's velocity, an average over 200 ms, to forget the way there. */
        const val TURNED = 13
    }
}
