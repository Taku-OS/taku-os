// SPDX-License-Identifier: Apache-2.0
package org.agentos.design

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Turns whole controls off, and takes small ones out of a parent that stays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h917dp-420dpi")
class TakuControlsTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
    private val page = FrameLayout(activity).also(activity::setContentView)
    private val looper = shadowOf(Looper.getMainLooper())

    private fun children(group: ViewGroup) = List(group.childCount) { group.getChildAt(it) }

    @Test
    fun aDisabledSegmentedControlDisablesEverySegment() {
        val control = TakuSegmentedControl(activity)
        control.setSegments(listOf("Timeline", "Collections"))
        control.isEnabled = false
        assertEquals(listOf(false, false), children(control).map(View::isEnabled))
        control.setSegments(listOf("Day", "Week", "Month"))
        assertEquals("new ones too", listOf(false, false, false), children(control).map(View::isEnabled))
        control.isEnabled = true
        assertEquals(listOf(true, true, true), children(control).map(View::isEnabled))
    }

    @Test
    fun aDisabledFilterBarDisablesEveryChip() {
        val bar = TakuFilterBar(activity)
        val chips = { children(bar.getChildAt(0) as ViewGroup).map(View::isEnabled) }
        bar.setFilters(listOf(TakuFilter("All"), TakuFilter("Notes")), setOf(0))
        bar.isEnabled = false
        assertEquals(listOf(false, false), chips())
        bar.setFilters(listOf(TakuFilter("All"), TakuFilter("Places"), TakuFilter("Links")), setOf(0))
        assertEquals("new ones too", listOf(false, false, false), chips())
        bar.isEnabled = true
        assertEquals(listOf(true, true, true), chips())
    }

    @Test
    fun aDisabledMarkKeepsItsOpacityInStepWithItsCheck() {
        val box = TakuCheckBox(activity)
        val radio = TakuRadioButton(activity)
        for (mark in listOf(box, radio)) {
            page.addView(mark)
            mark.isEnabled = false
        }
        // Only a checked box dims; the dash of an unchecked one already says it cannot be changed.
        for ((checked, boxAlpha) in listOf(true to TakuOpacity.DISABLED, false to 1f)) {
            var heard = Float.NaN
            box.onCheckedChangeListener = TakuCheckMark.OnCheckedChangeListener { mark, _ -> heard = mark.alpha }
            box.setChecked(checked, animate = false)
            radio.setChecked(checked, animate = false)
            assertEquals("box, checked: $checked", boxAlpha, box.alpha, 0f)
            assertEquals("the listener sees it too", boxAlpha, heard, 0f)
            assertEquals("radio, checked: $checked", TakuOpacity.DISABLED, radio.alpha, 0f)
        }
    }

    /** The controls whose touch area the page enlarges, read from what it holds on to. */
    private fun enlarged(): List<*> {
        val targets = page.touchDelegate
        return targets.javaClass.getDeclaredField("controls").apply { isAccessible = true }.get(targets) as List<*>
    }

    @Test
    fun aParentLetsGoOfARemovedControl() {
        val removed = TakuToggle(activity)
        val kept = TakuCheckBox(activity)
        page.addView(removed)
        page.addView(kept)
        looper.idle()
        assertEquals(listOf(removed, kept), enlarged())
        page.removeView(removed)
        assertSame(kept, enlarged().single())
        page.addView(removed)
        looper.idle()
        assertEquals("and takes it back once", listOf(kept, removed), enlarged())
    }
}
