// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import kotlin.math.abs

internal fun testSetupTiming() {
    fun near(actual: Float, expected: Float, tolerance: Float = .01f) {
        check(abs(actual - expected) < tolerance) { "$actual != $expected" }
    }
    check(phase(49, 50, 10) == 0f && phase(60, 50, 10) == 1f)
    near(cycle(125, 25, 200), .5f)
    near(cycle(225, 25, 200), 0f)
    near(pulse(2000, 2700, 5500), 0f)
    near(pulse(5450, 2700, 5500), 1f)
    near(pulse(8200, 2700, 5500), 0f)
    check(toggleTrack(0) == 0f && toggleThumb(0) == 0f)
    near(toggleTrack(150), .8024f)
    near(toggleThumb(170), .9496f)
    check(toggleTrack(300) == 1f && toggleThumb(300) < 1f)
    check(toggleTrack(340) == 1f && toggleThumb(340) == 1f)
    val face = WelcomeFrame()
    with(face) {
        sample(0, true)
        // Closed pose shared with the last boot frame and the launch drawable.
        near(offset, 22f)
        near(width, 21.6f)
        near(height, 4.8f)
        check(shrink == 0f && heading == 0f && controls == 0f && rings == 0f && footer == 0f)
        sample(190, true)
        check(height > 48f)
        sample(285, true)
        near(height, 48f)
        sample(573, true)
        near(height, 5.28f)
        sample(669, true)
        near(height, 48f)
        sample(900, true)
        near(lookX, -18f)
        sample(1200, true)
        near(lookX, 18f)
        sample(1500, true)
        near(lookX, 0f)
        near(shrink, 0f)
        sample(1853, true)
        near(radius, 148f, .1f)
        check(shrink in .1f.. .9f && heading > 0 && rings > 0 && controls > 0 && footer == 0f)
        sample(2320, true)
        near(shrink, 1f)
        near(radius, 32f)
        near(offset, 12.5f)
        check(footer in .1f.. .9999f)
        sample(WelcomeFrame.END, true)
        check(heading == 1f && rings == 1f && controls == 1f && footer == 1f)
        // Skip in the middle of the opening, or navigate back. Never replay.
        sample(573, true)
        sample(0, false)
        near(width, 15f)
        near(height, 30f)
        near(shrink, 1f)
        near(footer, 1f)
        sample(2981, false)
        check(height < 4f)
        sample(3400, false)
        near(lookY, 7f)
        near(height, 30f)
    }
}
