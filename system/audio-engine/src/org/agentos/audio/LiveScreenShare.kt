// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** One picture of the screen, tightly packed RGBA. [takenAt] is `elapsedRealtime` milliseconds. */
internal class ScreenPicture(val width: Int, val height: Int, val rgba: ByteArray, val takenAt: Long) {
    init { require(rgba.size == width * height * 4) }

    /** SurfaceFlinger leaves a protected window exactly black in a mirror; [LiveSecureMask] says where to look. */
    fun isProtected(): Boolean {
        val region = LiveSecureMask.probeRegion(width, height)
        var total = 0; var black = 0
        for(y in region.top until region.bottom step PROBE_STEP) for(x in region.left until region.right step PROBE_STEP) {
            val at = (y * width + x) * 4
            total++
            if(rgba[at].toInt() == 0 && rgba[at + 1].toInt() == 0 && rgba[at + 2].toInt() == 0) black++
        }
        return total > 0 && black * 100 >= total * 99
    }

    /** BT.601 limited range, planes packed as [org.agentos.audio.realtime.FrameHandle.bytes] lays them out. */
    fun i420(): ByteArray {
        val chromaWidth = (width + 1) / 2
        val plane = chromaWidth * ((height + 1) / 2)
        val target = ByteArray(width * height + 2 * plane)
        for(y in 0 until height) for(x in 0 until width) {
            val at = (y * width + x) * 4
            val r = rgba[at].toInt() and 255; val g = rgba[at + 1].toInt() and 255; val b = rgba[at + 2].toInt() and 255
            target[y * width + x] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
            if(y % 2 == 0 && x % 2 == 0) {
                val chroma = width * height + y / 2 * chromaWidth + x / 2
                target[chroma] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                target[chroma + plane] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
            }
        }
        return target
    }

    private companion object { const val PROBE_STEP = 4 }
}

/** Where pictures of the screen come from while the user shares it. Used by one worker thread. */
internal interface LiveScreenSource : AutoCloseable {
    /** The newest picture, or null before the first one. */
    fun latest(): ScreenPicture?
}

/**
 * The user's choice to share the screen, and what may leave the phone right now. A call does not depend on
 * it: while the screen is not shared, locked or protected there is no picture and the voice goes on.
 */
internal class LiveScreenShare(
    private val open: () -> LiveScreenSource,
    private val blocked: () -> String?,
    private val emit: (LiveAudioEvent) -> Unit,
) {
    private var source: LiveScreenSource? = null
    private var reported: LiveAudioEvent.Video? = null
    private var protected = false

    /** The user is sharing, though the picture may be withheld at the moment. */
    val shared get() = source != null

    /** Whether the model may see the screen and act on it now. Asks the lock screen and the app policy again. */
    fun visible(): Boolean {
        if(source == null) return false
        val reason = blocked() ?: if(protected) "FLAG_SECURE" else null
        report(LiveAudioEvent.Video("screen", reason == null, masked = reason != null, reason = reason.orEmpty()))
        return reason == null
    }

    fun set(sharing: Boolean) {
        if(sharing == shared) return
        if(!sharing) return stop()
        try { source = open() } catch(error: Exception) { return fail(error) }
        protected = false
        visible()
    }

    /** The newest picture that may leave the phone; null while there is none. */
    fun picture(): ScreenPicture? {
        val current = source ?: return null
        val picture = try { current.latest() } catch(error: Exception) { fail(error); return null } ?: return null
        protected = picture.isProtected()
        // Asked after the picture was taken: whatever began since withholds it.
        return picture.takeIf { visible() }
    }

    fun stop(reason: String = "") {
        val current = source ?: return
        source = null
        runCatching { current.close() }
        report(LiveAudioEvent.Video("none", false, reason = reason))
    }

    private fun fail(error: Exception) {
        val reason = (error as? AudioFailure)?.code ?: "CAPTURE_FAILED"
        if(source == null) report(LiveAudioEvent.Video("none", false, reason = reason)) else stop(reason)
    }

    private fun report(event: LiveAudioEvent.Video) {
        if(event == reported) return
        reported = event
        emit(event)
    }
}
