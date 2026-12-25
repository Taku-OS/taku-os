// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.AnimationUtils

/**
 * One frame callback for the entire page. It starts with the first focused frame, never
 * while bootanimation owns the display. Local refreshes skip entrance tracks. Pausing
 * freezes the clock and disabling animation resolves every track to its resting pose.
 */
internal class PageMotion(private val root: View, private val entering: Boolean) : Runnable {
    /** Takes the clock as a primitive. A generic `(Long) -> Unit` boxes it on every frame. */
    fun interface Frame {
        fun onFrame(time: Long)
    }

    private class Track(val end: Long, val update: Frame)

    private val tracks = mutableListOf<Track>()
    private val loops = mutableListOf<Frame>()
    private val settle = mutableListOf<() -> Unit>()
    private var lastFrame = -1L
    private var elapsed = 0.0
    private var running = false
    var enabled = ValueAnimator.areAnimatorsEnabled()
        private set
    val time get() = elapsed.toLong()

    fun animate(duration: Long, update: Frame) {
        if (enabled && entering) {
            tracks += Track(duration, update)
            update.onFrame(0L)
        } else update.onFrame(duration)
    }

    fun loop(update: Frame, reset: () -> Unit) {
        loops += update
        settle += reset
        if (enabled) update.onFrame(0L) else reset()
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        lastFrame = -1L
        root.removeCallbacks(this)
        if (!value) {
            tracks.forEach { it.update.onFrame(it.end) }
            tracks.clear()
            settle.forEach { it() }
        } else {
            schedule()
        }
    }

    fun runWhileVisible(visible: Boolean) {
        if (running == visible) return
        running = visible
        lastFrame = -1L
        if (visible) schedule() else root.removeCallbacks(this)
    }

    private fun schedule() {
        if (running && enabled && (tracks.isNotEmpty() || loops.isNotEmpty())) root.postOnAnimation(this)
    }

    override fun run() {
        if (!running || !enabled) return
        val scale = ValueAnimator.getDurationScale()
        if (scale <= 0f) {
            setEnabled(false)
            return
        }
        val now = AnimationUtils.currentAnimationTimeMillis()
        if (lastFrame >= 0) elapsed += (now - lastFrame) / scale.toDouble()
        lastFrame = now
        for (i in tracks.lastIndex downTo 0) {
            val track = tracks[i]
            track.update.onFrame(time.coerceAtMost(track.end))
            if (time >= track.end) tracks.removeAt(i)
        }
        for (i in loops.indices) loops[i].onFrame(time)
        schedule()
    }
}
