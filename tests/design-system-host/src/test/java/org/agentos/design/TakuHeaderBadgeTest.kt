// SPDX-License-Identifier: Apache-2.0
package org.agentos.design

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Draws the header and looks for the brand dot where Figma puts it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w412dp-h917dp-420dpi")
class TakuHeaderBadgeTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
    private val brand = TakuTheme.colors(activity).accentsBrand
    private val header = TakuHeader(activity).apply {
        setTitle("Memory")
        setAction(false, TakuIcon.BURGER, "Menu") {}
        setSecondaryAction(TakuIcon.SEARCH, "Search") {}
        setAction(true, TakuIcon.BELL, "Reminders") {}
    }

    init {
        activity.setContentView(header, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The color [end] and [top] dp in from the control's top end corner. */
    private fun colorAt(control: View, end: Float, top: Float): Int {
        val image = Bitmap.createBitmap(control.width, control.height, Bitmap.Config.ARGB_8888)
        control.draw(Canvas(image))
        val x = TakuTheme.dpInt(activity, end)
        return image.getPixel(if (control.layoutDirection == View.LAYOUT_DIRECTION_RTL) x else control.width - x, TakuTheme.dpInt(activity, top))
    }

    private fun marked() = listOf(header.leading, header.trailingSecondary, header.trailing).map { colorAt(it, 5f, 4f) == brand }

    @Test
    fun eachControlHasItsOwnDot() {
        assertEquals(listOf(false, false, false), marked())
        header.setActionBadge(true, true)
        assertEquals(listOf(false, false, true), marked())
        header.setSecondaryActionBadge(true)
        header.setActionBadge(false, true)
        header.setActionBadge(true, false)
        assertEquals(listOf(true, true, false), marked())
    }

    @Test
    fun theDotOutlivesANewIconAndStaysInItsCorner() {
        header.setActionBadge(true, true)
        header.setAction(true, TakuIcon.CLOCK, "Recent") {}
        assertEquals(listOf(false, false, true), marked())
        assertNotEquals("6dp wide", brand, colorAt(header.trailing, 9f, 4f))
        assertNotEquals("6dp high", brand, colorAt(header.trailing, 5f, 8f))
    }

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w412dp-h917dp-420dpi")
    fun rightToLeftItIsAtTheLeft() {
        header.setActionBadge(true, true)
        assertEquals(View.LAYOUT_DIRECTION_RTL, header.trailing.layoutDirection)
        assertEquals(listOf(false, false, true), marked())
    }
}
