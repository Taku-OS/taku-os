// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import kotlin.math.abs
import kotlin.math.ceil

// Setup Handoff v0.6 motion.json. Offsets are wall-clock fractions. Apply the curve
// of the *preceding keyframe* to the local segment, never to the entire sequence.
internal class Curve(private val x1: Float, private val y1: Float, private val x2: Float, private val y2: Float) {
    private fun cubic(t: Float, a: Float, b: Float): Float {
        val u = 1f - t
        return 3f * t * u * (u * a + t * b) + t * t * t
    }

    operator fun invoke(x: Float): Float {
        if (x <= 0f || x >= 1f) return x.coerceIn(0f, 1f)
        var lo = 0f
        var hi = 1f
        repeat(14) {
            val mid = (lo + hi) / 2f
            if (cubic(mid, x1, x2) < x) lo = mid else hi = mid
        }
        // The eye-opening curve intentionally overshoots 1.
        return cubic((lo + hi) / 2f, y1, y2)
    }
}

internal val setupEase = Curve(.2f, .78f, .15f, 1f)
// O04 / O05 share a linear clock, including on a fast reversal.
private val toggleEase = Curve(.25f, .1f, .25f, 1f)
internal const val TOGGLE_DURATION = 340
internal fun toggleTrack(time: Long) = phase(time, 0, 300, toggleEase)
internal fun toggleThumb(time: Long) = phase(time, 0, TOGGLE_DURATION)

internal val easeOut = Curve(0f, 0f, .58f, 1f)
private val easeIn = Curve(.42f, 0f, 1f, 1f)
private val easeInOut = Curve(.42f, 0f, .58f, 1f)
private val openEye = Curve(.2f, .8f, .28f, 1.25f)
private val gather = Curve(.65f, 0f, .16f, 1f)
private val welcome = Curve(.22f, 1f, .36f, 1f)

internal fun mix(a: Float, b: Float, fraction: Float) = a + (b - a) * fraction

internal fun phase(time: Long, start: Int, duration: Int, curve: Curve = setupEase) =
    curve((time - start).toFloat() / duration)

internal fun cycle(time: Long, delay: Int, period: Int): Float =
    (time - delay).coerceAtLeast(0L).rem(period).toFloat() / period

internal fun pulse(time: Long, delay: Int, period: Int) =
    easeInOut(1f - abs(2f * cycle(time, delay, period) - 1f))

private fun between(t: Float, first: Float, last: Float, easing: Curve = easeInOut) =
    easing((t - first) / (last - first))

private fun excursion(t: Float, start: Float, peak: Float, hold: Float, end: Float) =
    if (t <= peak) between(t, start, peak) else 1f - between(t, hold, end)

/** W01–W12. One reusable sample for both the full-screen face and its resting view. */
internal class WelcomeFrame {
    var width = 15f
    var height = 30f
    var offset = 12.5f
    var lookX = 0f
    var lookY = 0f
    var shrink = 1f
    var radius = 32f
    var heading = 1f
    var rings = 1f
    var controls = 1f
    var footer = 1f
    var innerScale = 1f
    var outerScale = 1f

    fun sample(time: Long, opening: Boolean) {
        val age = if (opening) time else END
        val eye = age / 1500f
        val gaze = age / 2320f
        val widen = between(eye, 0f, .19f, openEye)
        val blink = if (eye < .382f) between(eye, .34f, .382f, easeIn)
            else 1f - between(eye, .382f, .446f, easeOut)
        val left = excursion(gaze, .31f, .36f, .43f, .50f)
        val right = excursion(gaze, .43f, .50f, .56f, .63f)
        val retreat = if (age <= BOOT_HANDOFF) 0f else between(gaze, .6465f, 1f, gather)
        val pair = mix(1.6f, 1f, retreat)
        val look = cycle(time, if (opening) 2400 else 2450, 8900)
        val down = excursion(look, .03f, .09f, .16f, .22f)
        val aside = excursion(look, .59f, .64f, .69f, .76f)
        val idle = cycle(time, if (opening) 2930 else 2800, 5850)
        val restBlink = excursion(idle, .02f, .031f, .031f, .05f) +
            excursion(idle, .66f, .671f, .671f, .685f)
        width = 15f * pair * mix(.9f, 1f, widen)
        height = 30f * pair * (mix(.1f, 1f, widen) - .89f * blink) * (1f - .9f * restBlink)
        offset = (15f + mix(12.5f, 10f, retreat)) * pair / 2f
        lookX = 18f * (right - left) + down - 7f * aside
        lookY = left - 2f * right + 7f * down
        val t = (age - BOOT_HANDOFF) / 820f
        shrink = gather(t)
        radius = if (t < .43f) mix(48f, 148f, between(t, 0f, .43f, gather))
            else mix(148f, 32f, between(t, .43f, 1f, gather))
        heading = phase(age, 1780, 720, welcome)
        rings = phase(age, 1820, 920)
        controls = phase(age, 1850, 520, easeOut)
        footer = phase(age, 1930, 650, welcome)
        innerScale = 1f + .024f * pulse(time, 2700, 5500)
        outerScale = 1f + .024f * pulse(time, 3050, 5500)
    }

    /** Half extents (dp) of both eyes around the face center. */
    val eyesHalfWidth get() = abs(lookX) + offset + width / 2f
    val eyesHalfHeight get() = abs(lookY) + height / 2f

    companion object {
        // Last boot frame: full-size eyes, looking straight ahead. W04 starts here.
        const val BOOT_HANDOFF = 1500L
        const val END = 2740L
        // While the face fills the window only the eyes change. This box (dp) bounds that redraw.
        const val EYES_BOX_WIDTH = 160
        const val EYES_BOX_HEIGHT = 112
    }
}

internal const val ORBIT_STROKE = 2f

/** A dashed orbit track is rasterized once per radius and density, then only transformed. */
internal data class RingRaster(val radius: Float, val unitPx: Float) {
    /** Square mask side in pixels, with room for the stroke and its antialiasing. */
    val side: Int get() = ceil(2f * (radius + ORBIT_STROKE) * unitPx).toInt() + 2
}
