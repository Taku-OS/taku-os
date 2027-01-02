// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * One picture of the screen, tightly packed RGBA. [takenAt] is when the screen looked like that, in `elapsedRealtime`
 * milliseconds; 0 when nobody can say.
 */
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

    companion object {
        private const val PROBE_STEP = 4

        /**
         * [takenAt] of a picture the system stamped with [stampNs], read at [awakeNs] on the same clock
         * (`System.nanoTime`) and at [elapsedMs]. A stamp that cannot be right is not replaced by a guess.
         */
        fun takenAt(stampNs: Long, awakeNs: Long, elapsedMs: Long): Long =
            if(stampNs <= 0 || stampNs > awakeNs) 0 else maxOf(0, elapsedMs - (awakeNs - stampNs + 999_999) / 1_000_000)
    }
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
 * This is the only guard between the screen and a model. While the screen is withheld, or no connection could
 * take it, nothing is captured, and what was captured before is gone: each permission ([grant]) starts with a
 * new source, so a picture can only be one taken under the permission it is sent under.
 *
 * Everything but [choose] and [shared] belongs to one worker thread.
 */
internal class LiveScreenShare(
    private val open: () -> LiveScreenSource,
    private val blocked: () -> String?,
    private val emit: (LiveAudioEvent) -> Unit,
    /** Whether the connection still is what [connected] last said, which it can cease to be before the worker hears of it. */
    private val reachable: () -> Boolean = { true },
    sharing: Boolean = false,
) {
    /** Compared by identity: sharing again is a new choice, also if nobody noticed that it had stopped. */
    private class Choice(val sharing: Boolean)

    /** Held while a picture is handed over, so that none is once [choose] has returned. */
    private val sending = Any()
    @Volatile private var choice = Choice(sharing)
    /** The choice that [source] and [grant] belong to. */
    private var served = choice
    private var connected = false
    private var grants = 0L
    private var source: LiveScreenSource? = null
    private var reported: LiveAudioEvent.Video? = null
    private var protected = false
    private var offered: ScreenPicture? = null

    /** The user is sharing, though the picture may be withheld at the moment. */
    val shared get() = choice.sharing
    /** Numbers the times the screen came into view; 0 while it is not. Whatever was read off it under another number is void. */
    var grant = 0L
        private set

    /** The user's choice, from any thread. It holds from now on, also before there is a connection. */
    fun choose(sharing: Boolean) = synchronized(sending) { if(sharing != choice.sharing) choice = Choice(sharing) }

    /** The connection can take pictures from now on, or was lost. */
    fun connected(active: Boolean) {
        connected = active
        if(active) { visible(); return }
        letGo()
        if(served.sharing && reported != null) report(LiveAudioEvent.Video("screen", false, masked = true, reason = "RECONNECTING"))
    }

    /** Whether the model may see the screen and act on it now. Asks the lock screen and the app policy again. */
    fun visible(): Boolean {
        val current = choice
        if(current !== served) {
            val ended = served.sharing && !current.sharing
            letGo()
            served = current
            if(ended) report(LiveAudioEvent.Video("none", false))
        }
        if(!current.sharing || !connected || !reachable()) return false
        val barred = blocked()
        if(barred != null) letGo() else if(source == null) try { source = open() } catch(error: Exception) { fail(error); return false }
        val reason = barred ?: if(protected) "FLAG_SECURE" else null
        if(reason != null) { offered = null; grant = 0 }
        else if(grant == 0L) grant = ++grants
        report(LiveAudioEvent.Video("screen", reason == null, masked = reason != null, reason = reason.orEmpty()))
        return reason == null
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

    /** Lets [deliver] send [picture] if it still may be, after the time it took to encode it. */
    fun send(picture: ScreenPicture, deliver: () -> Unit): Boolean {
        if(!visible() || offered !== picture) return false
        return synchronized(sending) { holds(grant).also { if(it) deliver() } }
    }

    /**
     * Whether what was permitted as [seen] still is: the same [grant], no newer choice of the user, and a
     * connection that has not faltered. The last question before anything leaves the phone or is done on it. It takes
     * no lock, because it is asked under the one that keeps [choose] away meanwhile: [sending] for a picture, the
     * runtime's own for a step.
     */
    fun holds(seen: Long) = grant != 0L && grant == seen && choice === served && reachable()

    /**
     * Lets go of the capture, whatever the user has chosen, and ends the sharing for a [reason] other than that
     * choice. If the user has ended it already, there is nothing more to tell than [visible] does.
     */
    fun stop(reason: String = "") {
        letGo()
        if(!shared) return
        choose(false)
        served = choice
        report(LiveAudioEvent.Video("none", false, reason = reason))
    }

    private fun letGo() {
        source.also { source = null }?.let { runCatching(it::close) }
        offered = null; protected = false; grant = 0
    }

    private fun fail(error: Exception) = stop((error as? AudioFailure)?.code ?: "CAPTURE_FAILED")

    private fun report(event: LiveAudioEvent.Video) {
        if(event == reported) return
        reported = event
        emit(event)
    }
}
