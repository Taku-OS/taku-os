// SPDX-License-Identifier: Apache-2.0
package org.agentos.design

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What dialogs and toasts do when they are used twice, closed early or left without their window. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h917dp-420dpi")
class TakuOverlaysTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
    private val page = FrameLayout(activity).also(activity::setContentView)
    private val looper = shadowOf(Looper.getMainLooper()).apply { idle() }
    private var undone = 0
    private val undo = TakuToastAction("Undo") { undone++ }

    private fun button(view: View): TakuButton? = when (view) {
        is TakuButton -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { button(view.getChildAt(it)) }
        else -> null
    }

    private fun TakuDialog.edit(content: View) = setCustomContent("Edit collection", content, "Cancel", "Save", {})

    @Test
    fun aDialogTakesTheSameContentAgain() {
        val field = TakuTextField(activity)
        val dialog = TakuDialog(activity)
        dialog.edit(field)
        dialog.edit(field)
        dialog.show()
        looper.idle()
        dialog.edit(field)
        looper.idle()
        assertTrue(field.isAttachedToWindow)
        assertEquals(1, (field.parent as ViewGroup).childCount)
    }

    @Test
    fun aDialogsContentMovesBetweenItsTwoPlaces() {
        val field = TakuTextField(activity)
        val dialog = TakuDialog(activity)
        dialog.edit(field)
        dialog.setContent("Rename", null, "Cancel", "Save", {}, body = field)
        dialog.edit(field)
        dialog.show()
        looper.idle()
        assertTrue(field.isAttachedToWindow)
    }

    @Test
    fun newDialogContentReplacesTheOldAndStartsAtItsTop() {
        val first = View(activity).apply { minimumHeight = 9000 }
        val second = View(activity).apply { minimumHeight = 9000 }
        val dialog = TakuDialog(activity)
        dialog.edit(first)
        dialog.show()
        looper.idle()
        val viewport = first.parent as ViewGroup
        viewport.scrollTo(0, 500)
        assertEquals(500, viewport.scrollY)
        dialog.edit(second)
        looper.idle()
        assertNull(first.parent)
        assertTrue(second.isAttachedToWindow)
        assertEquals(0, (second.parent as View).scrollY)
    }

    @Test
    fun aToastTheHostShowsItselfActsOnce() {
        val toast = TakuToast.view(activity, TakuToastTone.SUCCESS, "Moved to Places", TakuColors.LIGHT, undo)
        page.addView(toast)
        repeat(2) { button(toast)!!.performClick() }
        assertEquals(1, undone)
    }

    @Test
    fun aToastsActionThatClicksItAgainActsOnce() {
        lateinit var toast: View
        toast = TakuToast.view(activity, TakuToastTone.SUCCESS, "Moved", TakuColors.LIGHT, TakuToastAction("Undo") {
            undone++
            button(toast)!!.performClick()
        })
        button(toast)!!.performClick()
        assertEquals(1, undone)
    }

    @Test
    fun aShownToastClosesAndActsOnce() {
        val toast = TakuToast.show(page, TakuToastTone.SUCCESS, "Moved to Places", undo)
        val button = button(toast.contentView)!!
        repeat(2) { button.performClick() }
        assertFalse(toast.isShowing)
        assertEquals(1, undone)
    }

    /** Whether the main thread still has the timeout of a toast shown for [LONG_MS]; Android's own tasks are due far sooner. */
    private fun timeoutIsWaiting() = looper.lastScheduledTaskTime > Duration.ofMillis(SystemClock.uptimeMillis() + LONG_MS / 2)

    @Test
    fun aToastClosesAfterItsTime() {
        val toast = TakuToast.show(page, TakuToastTone.INFO, "Saved", 3000)
        looper.idleFor(Duration.ofMillis(2900))
        assertTrue(toast.isShowing)
        looper.idleFor(Duration.ofMillis(200))
        assertFalse(toast.isShowing)
    }

    @Test
    fun aToastClosedEarlyLeavesNoTimeoutBehind() {
        val toast = TakuToast.show(page, TakuToastTone.INFO, "Saved", LONG_MS)
        assertTrue(timeoutIsWaiting())
        toast.dismiss()
        assertFalse(timeoutIsWaiting())
        looper.idleFor(Duration.ofMillis(200))
        assertFalse(timeoutIsWaiting())
    }

    @Test
    fun aToastGoesWithTheWindowItIsOver() {
        val toast = TakuToast.show(page, TakuToastTone.INFO, "Saved", LONG_MS)
        looper.idleFor(Duration.ofMillis(200))
        assertTrue(timeoutIsWaiting())
        activity.windowManager.removeViewImmediate(activity.window.decorView)
        assertFalse(toast.isShowing)
        assertFalse(timeoutIsWaiting())
    }

    @Test
    fun aToastOutlivesTheRowItWasShownFrom() {
        val row = TextView(activity).also(page::addView)
        looper.idle()
        val toast = TakuToast.show(row, TakuToastTone.INFO, "Deleted", 3000)
        page.removeView(row)
        looper.idleFor(Duration.ofMillis(200))
        assertTrue(toast.isShowing)
        looper.idleFor(Duration.ofMillis(3000))
        assertFalse(toast.isShowing)
    }

    private companion object { const val LONG_MS = 60_000L }
}
