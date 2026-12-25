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
        // Replay starts with the closed eyes from the first boot frame.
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
        check(WelcomeFrame.BOOT_HANDOFF == 1500L)
        sample(WelcomeFrame.BOOT_HANDOFF, true)
        near(width, 24f)
        near(height, 48f)
        near(offset, 22f)
        near(lookY, 0f)
        check(heading == 0f && rings == 0f && controls == 0f && footer == 0f)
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
        // While the face fills the window, the eyes-only redraw box holds both eyes with margin.
        var widest = 0f
        var tallest = 0f
        for (t in 0L..1500L) {
            sample(t, true)
            if (shrink > 0f) break
            widest = maxOf(widest, eyesHalfWidth)
            tallest = maxOf(tallest, eyesHalfHeight)
        }
        check(widest > 50f && widest + 4f < WelcomeFrame.EYES_BOX_WIDTH / 2f) { "eyes $widest dp wide" }
        check(tallest > 25f && tallest + 4f < WelcomeFrame.EYES_BOX_HEIGHT / 2f) { "eyes $tallest dp tall" }
    }
    // Orbit masks are keyed by radius and pixels per unit only. Color, opacity, rotation and
    // scale are applied per frame, so they never invalidate a mask.
    val inner = RingRaster(115f, 2.625f)
    check(inner == RingRaster(115f, 2.625f) && inner.hashCode() == RingRaster(115f, 2.625f).hashCode())
    check(inner != RingRaster(115f, 3.5f) && inner != RingRaster(147f, 2.625f))
    check(inner.side == 617 && RingRaster(147f, 2.625f).side == 785)
    check(RingRaster(93f, 1f).side >= 2 * (93 + 1) + 2)
}
