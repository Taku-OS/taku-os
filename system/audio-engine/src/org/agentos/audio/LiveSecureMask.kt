// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Decides when Live screen sharing reports a `FLAG_SECURE` mask.
 *
 * Apart from the platform pausing the mirror, only the content-region probe can change the masked state. The probe mirrors Display 0 into a tiny
 * non-secure display and looks at the content area only (status and navigation bars excluded), so the
 * Live capsule or any other UI animating outside the protected window cannot hide or fake a mask.
 * Encoded frame sizes are hints to probe sooner, never a verdict: a protected window with an animated
 * status bar produces mid-sized delta frames, and a still normal screen produces tiny repeat frames.
 * Probes also run on a bounded schedule of their own whether or not frames hint, and a failed probe
 * leaves the state unchanged and is retried on that schedule.
 *
 * The mask has two independent reasons, each owned by its own source: the probe's verdict and the
 * platform pausing the mirror. [masked] is their union, and a [Change] is reported only when that union
 * actually flips, so a platform resume never clears a mask the probe still holds, and a content probe
 * never clears a platform pause.
 *
 * Not thread safe; the video thread owns it.
 */
internal class LiveSecureMask {
    enum class Probe { BLACK, CONTENT, FAILED }
    enum class Change { MASK, UNMASK }

    /** True while either reason holds. */
    val masked: Boolean get() = probeMasked || platformPaused
    /** The content-region probe confirmed a protected window; only a content probe clears it. */
    private var probeMasked = false
    /** The platform paused the mirror; only its resume clears it. */
    private var platformPaused = false
    private var blackStreak = 0
    private var hintStreak = 0
    private var lastProbeMs: Long? = null

    /**
     * A new capture ([keepMask] false: both reasons cleared) or a resized one ([keepMask] true: both reasons
     * stay until their own source clears them). Probes start over either way.
     */
    fun restart(keepMask: Boolean) {
        if(!keepMask) { probeMasked = false; platformPaused = false }
        blackStreak = 0
        hintStreak = 0
        lastProbeMs = null
    }

    /** One encoded screen frame. Returns true when it is worth probing now rather than at the next scheduled check. */
    fun frame(keyFrame: Boolean, size: Int, nowMs: Long): Boolean {
        val normal = size > if(keyFrame) NORMAL_KEY_BYTES else NORMAL_DELTA_BYTES
        if(probeMasked) {
            // Real content coming back is the common way out of a mask: confirm it promptly.
            return normal && rateAllows(nowMs)
        }
        hintStreak = if(normal) 0 else hintStreak + 1
        return hintStreak >= HINT_FRAMES && rateAllows(nowMs)
    }

    /** True when the independent schedule wants a probe at [nowMs]. */
    fun due(nowMs: Long): Boolean = delayMs(nowMs) == 0L

    /** Milliseconds until the next scheduled probe (0 when due now). */
    fun delayMs(nowMs: Long): Long {
        val last = lastProbeMs ?: return 0L
        return (last + interval() - nowMs).coerceAtLeast(0L)
    }

    /** A probe was skipped (device locked or screen off); the schedule moves on without changing state. */
    fun skipped(nowMs: Long) { lastProbeMs = nowMs }

    /**
     * Applies a probe result; returns the change of [masked] to report, if any. The probe reason is set
     * after [CONFIRM_PROBES] black results with no content result in between (failed or skipped probes
     * neither count nor reset the run) and cleared by one content result.
     */
    fun probed(result: Probe, nowMs: Long): Change? {
        lastProbeMs = nowMs
        return when(result) {
            Probe.FAILED -> null
            Probe.BLACK -> {
                blackStreak++
                update { if(blackStreak >= CONFIRM_PROBES) probeMasked = true }
            }
            Probe.CONTENT -> {
                blackStreak = 0
                hintStreak = 0
                update { probeMasked = false }
            }
        }
    }

    /** The platform paused or resumed the mirror; that sets or clears only the platform reason. */
    fun platform(paused: Boolean): Change? = update { platformPaused = paused }

    private inline fun update(change: () -> Unit): Change? {
        val before = masked
        change()
        return when {
            masked == before -> null
            masked -> Change.MASK
            else -> Change.UNMASK
        }
    }

    private fun rateAllows(nowMs: Long): Boolean {
        val last = lastProbeMs ?: return true
        return nowMs - last >= MIN_PROBE_GAP_MS
    }

    private fun interval() = if(masked || blackStreak > 0) MASKED_PROBE_MS else IDLE_PROBE_MS

    /** Pixel rectangle [left, right) x [top, bottom) of a probe frame. */
    data class Region(val left: Int, val right: Int, val top: Int, val bottom: Int)

    companion object {
        /** Long side of the probe display in pixels. */
        const val PROBE_LONG_SIDE = 96

        /**
         * Probe display size for a [width] x [height] screen: [PROBE_LONG_SIDE] on the long side at the
         * screen's own aspect ratio. A square probe would letterbox a tall screen into a narrow strip and
         * put its edges (and the Live edge glow drawn over them) inside the content region.
         */
        fun probeSize(width: Int, height: Int): Pair<Int, Int> {
            require(width > 0 && height > 0)
            val factor = PROBE_LONG_SIDE.toDouble() / maxOf(width, height)
            return maxOf(8, Math.round(width * factor).toInt()) to maxOf(8, Math.round(height * factor).toInt())
        }

        /**
         * Content region of a [probeSize] frame: 15% off each side (the Live edge glow and rounded corners)
         * and 12% off top and bottom (status bar with the Live capsule, navigation bar).
         */
        fun probeRegion(width: Int, height: Int): Region =
            Region(width * 15 / 100, width - width * 15 / 100, height * 12 / 100, height - height * 12 / 100)

        /** Recheck cadence while masked or while a mask is being confirmed. */
        const val MASKED_PROBE_MS = 1_500L
        /** Independent recheck cadence while unmasked, regardless of frame sizes. */
        const val IDLE_PROBE_MS = 3_000L
        /** Frame hints never probe more often than this. */
        const val MIN_PROBE_GAP_MS = 1_500L
        const val CONFIRM_PROBES = 2
        const val HINT_FRAMES = 3
        const val NORMAL_DELTA_BYTES = 1_600
        const val NORMAL_KEY_BYTES = 4_096
    }
}

/**
 * Owns resources acquired one after another. If a later step throws, everything already acquired is
 * released in reverse order; [close] releases whatever is held. Release failures are swallowed so the
 * remaining resources are still released.
 */
internal class StagedResources : AutoCloseable {
    private val releases = ArrayList<() -> Unit>()

    fun <T> own(value: T, release: (T) -> Unit): T {
        releases.add { release(value) }
        return value
    }

    override fun close() {
        for(index in releases.indices.reversed()) runCatching { releases[index]() }
        releases.clear()
    }
}

/**
 * Runs one image-listener callback so that no exception can escape onto its looper thread and take the
 * audio engine down: a failure is handed to [failed] (which itself may not throw either) instead.
 */
internal inline fun guardedCallback(failed: (Throwable) -> Unit, block: () -> Unit) {
    try { block() } catch(error: Throwable) { runCatching { failed(error) } }
}
