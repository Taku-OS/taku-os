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

/** Where pictures of the screen come from while they may be taken. Used by one worker thread. */
internal interface LiveScreenSource : AutoCloseable {
    /** The newest picture, or null before the first one. */
    fun latest(): ScreenPicture?
    /** Stops taking pictures and forgets those already taken. */
    override fun close()
}

/**
 * The user's choice to share the screen, and what may leave the phone right now. A call does not depend on
 * it: while the screen is not shared, locked or protected there is no picture and the voice goes on.
 *
 * This is the only guard between the screen and a model. While the screen is withheld nothing is captured,
 * and what was captured before is gone: each permission ([grant]) starts with a new source, so a picture
 * can only be one taken under the permission it is sent under.
 */
internal class LiveScreenShare(
    private val open: () -> LiveScreenSource,
    private val blocked: () -> String?,
    private val emit: (LiveAudioEvent) -> Unit,
) {
    private var source: LiveScreenSource? = null
    private var reported: LiveAudioEvent.Video? = null
    private var protected = false
    private var offered: ScreenPicture? = null

    /** The user is sharing, though the picture may be withheld at the moment. */
    var shared = false
        private set
    /** Counts the times the screen came into view. Whatever was read off it under an earlier number is void. */
    var grant = 0L
        private set

    /** Whether the model may see the screen and act on it now. Asks the lock screen and the app policy again. */
    fun visible(): Boolean {
        if(!shared) return false
        val barred = blocked()
        if(barred != null) letGo() else if(source == null) try { source = open() } catch(error: Exception) { fail(error); return false }
        val reason = barred ?: if(protected) "FLAG_SECURE" else null
        if(reason != null) offered = null
        else if(reported?.active != true) grant++
        report(LiveAudioEvent.Video("screen", reason == null, masked = reason != null, reason = reason.orEmpty()))
        return reason == null
    }

    fun set(sharing: Boolean) {
        if(sharing == shared) return
        if(!sharing) return stop()
        shared = true
        visible()
    }

    /** The newest picture that may leave the phone; null while there is none. */
    fun picture(): ScreenPicture? {
        // A protected window is recognised by its picture, so only what is known without one is asked first.
        visible()
        val current = source ?: return null
        val picture = try { current.latest() } catch(error: Exception) { fail(error); return null } ?: return null
        protected = picture.isProtected()
        // Asked after the picture was taken: whatever began since withholds it.
        return picture.takeIf { visible() && source === current }.also { offered = it }
    }

    /** Whether [picture] may still be sent, after the time it took to encode it. */
    fun maySend(picture: ScreenPicture): Boolean = visible() && offered === picture

    fun stop(reason: String = "") {
        if(!shared) return
        shared = false
        letGo()
        report(LiveAudioEvent.Video("none", false, reason = reason))
    }

    private fun letGo() {
        source.also { source = null }?.let { runCatching(it::close) }
        offered = null; protected = false
    }

    private fun fail(error: Exception) = stop((error as? AudioFailure)?.code ?: "CAPTURE_FAILED")

    private fun report(event: LiveAudioEvent.Video) {
        if(event == reported) return
        reported = event
        emit(event)
    }
}
