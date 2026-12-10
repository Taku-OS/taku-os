// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.SystemClock
import android.util.Log

/**
 * The video one Live Talk session shares with its provider: which source the user asked for, whether
 * its frames are leaving the phone right now, and why not when they are not. It owns the capture
 * ([LiveVideoIo]: the same camera, rotation, viewfinder and privacy mask for every provider) and knows
 * no provider: the driver says how a frame is sent ([Host.send]) and in what form it wants them
 * ([LiveVideoIo.Output]).
 *
 * The capture runs only while the connection is ready and the phone is unlocked. A lock, a pause or a
 * lost connection stops it and keeps the source wanted ([pause]); it starts again by itself
 * ([resume], [privacy]). Every start gets a new token, and a callback of a capture that was stopped or
 * replaced changes nothing, so no frame of an earlier capture or connection is ever sent.
 *
 * Robot mode steers by this picture: [blocked] tells why the model cannot see the robot, and the
 * driver hears through [Host.lost] and [Host.withheld] the moment the picture goes away.
 *
 * Threads: [Host.post] is called on the video thread; everything else is the driver's worker.
 */
internal class LiveVideoShare(private val context: Context, private val output: LiveVideoIo.Output, private val provider: String,
    /** Camera frames per second; the screen keeps its own rate. */
    private val cameraFps: Int, private val host: Host) {
    class Frame(val source: String, val monotonicUs: Long, val keyFrame: Boolean, val data: ByteArray)
    /** What the capture reports, handed to the worker and given back to [handle]. */
    sealed interface Event {
        val capture: Long
        val source: String
        class Started(override val capture: Long, override val source: String) : Event
        class Picture(override val capture: Long, val frame: Frame) : Event { override val source get() = frame.source }
        class Masked(override val capture: Long, override val source: String, val masked: Boolean, val reason: String) : Event
        class Stopped(override val capture: Long, override val source: String, val reason: String) : Event
    }
    interface Host {
        /** Queues [event] for the worker, which gives it to [handle]. A full queue drops it: video never fails the voice session. */
        fun post(event: Event)
        /** The provider connection is ready, not paused, and the current one. */
        fun ready(): Boolean
        fun deviceLocked(): Boolean
        fun emit(event: LiveAudioEvent.Video)
        /** Sends one frame now, or drops it (a congested connection); true when it left for the provider. */
        fun send(frame: Frame): Boolean
        /** The picture is gone (switched off, paused, capture failed). */
        fun lost() {}
        /** The capture runs on but its frames are withheld (a protected screen). */
        fun withheld() {}
    }

    /** The source the user asked for; it stays wanted while a lock, a pause or a lost connection withholds it. */
    var wanted = "none"
        private set
    private var sending = false
    /** A capture was asked to start and has not reported started yet; only then is a `started` callback accepted. */
    private var starting = false
    /** Token of the capture instance [start] last started; 0 once stopped. Callbacks of any other instance are stale. */
    private var capture = 0L
    private var captureSeq = 0L
    /** The wanted source is withheld with its capture stopped: the phone is locked, or the session is not connected. */
    private var masked = false
    /** [masked] is for a lost or paused connection, not for the lock: [resume] starts it again, [privacy] leaves it alone. */
    private var paused = false
    /** The capture runs with its frames withheld: a protected window fills the shared screen. */
    private var protectedMasked = false
    /** When a frame last left for the provider, or when sending was last switched on. */
    private var sentAt = 0L
    private var privacyCheckedAt = 0L
    private var created = false
    /**
     * The largest picture file, in bytes, the driver can send right now ([LiveVideoIo.pictureBudget]); only
     * [LiveVideoIo.Output.JPEG] compresses to it. The driver updates it as it learns what the connection carries.
     */
    var budget: Int = Int.MAX_VALUE
        set(value) { field = value; if(created) io.pictureBudget = value }
    private val io by lazy { created = true; LiveVideoIo(context, object : LiveVideoIo.Listener {
        override fun started(capture: Long, source: String) = host.post(Event.Started(capture, source))
        override fun frame(capture: Long, source: String, monotonicUs: Long, keyFrame: Boolean, data: ByteArray) =
            host.post(Event.Picture(capture, Frame(source, monotonicUs, keyFrame, data)))
        override fun masked(capture: Long, source: String, masked: Boolean, reason: String) = host.post(Event.Masked(capture, source, masked, reason))
        override fun stopped(capture: Long, source: String, reason: String) = host.post(Event.Stopped(capture, source, reason))
    }) }

    /** The user's choice of [source] (`none`, `screen` or `camera`) on a ready connection. */
    fun set(source: String) {
        if(source == wanted && (source == "none" || sending || starting || masked)) return
        if(wanted != "none") stop("")
        if(source == "none") return
        if(host.deviceLocked()) { host.emit(LiveAudioEvent.Video(source, false, masked = true, reason = "DEVICE_LOCKED", phase = "masked")); return }
        wanted = source
        start()
    }

    /** What a new connection opens with: [source] wanted from the start, withheld while the phone is locked. */
    fun open(source: String) {
        if(wanted != "none" || source == "none") return
        wanted = source
        if(host.deviceLocked()) {
            masked = true
            host.emit(LiveAudioEvent.Video(source, false, masked = true, reason = "DEVICE_LOCKED", phase = "masked"))
        } else start()
    }

    private fun start() {
        masked = false; paused = false; protectedMasked = false; sending = false; starting = true
        host.emit(LiveAudioEvent.Video(wanted, false, masked = false, reason = "", phase = "switching"))
        capture = ++captureSeq
        io.pictureBudget = budget
        io.start(wanted, output, capture, cameraFps)
        Log.i("AudioLive", "provider=$provider video source=$wanted output=$output")
    }

    /** Stops capture; [reason] empty means a plain user switch. [keep]: the source stays wanted and is reported masked. */
    private fun stop(reason: String, keep: Boolean = false) {
        val source = wanted
        if(source == "none" && !sending && !starting) return
        starting = false
        capture = 0L
        if(created) io.stop()
        host.lost()
        sending = false
        protectedMasked = false
        if(!keep) wanted = "none"
        masked = keep
        if(!keep) paused = false
        val phase = when {
            keep -> "masked"
            reason.isNotBlank() && reason != "MIC_MUTED" -> "error"
            else -> "off"
        }
        host.emit(LiveAudioEvent.Video(if(keep) source else "none", false, keep, reason, phase))
    }

    /** The connection is lost, retiring or paused: the capture stops and the source stays wanted for [resume]. */
    fun pause(reason: String) {
        if(wanted == "none") return
        if(sending || starting) stop(reason, keep = true)
        masked = true; paused = true
    }

    /** The connection is ready again: a source [pause] withheld starts again, unless the phone is locked ([privacy] then waits for the unlock). */
    fun resume() {
        if(!paused || wanted == "none") return
        paused = false
        if(!host.deviceLocked()) start()
    }

    /** The user switched video off, or the session is over for good ([reason] such as `MIC_MUTED`). */
    fun end(reason: String) = stop(reason)

    /** Locked or dark screen: withhold frames immediately and resume the wanted source once unlocked. At most every [PRIVACY_CHECK_MS]. */
    fun privacy(now: Long) {
        if(now - privacyCheckedAt < PRIVACY_CHECK_MS) return
        privacyCheckedAt = now
        if(wanted == "none" || paused || !host.ready()) return
        val locked = host.deviceLocked()
        if(locked && !masked) stop("DEVICE_LOCKED", keep = true)
        else if(!locked && masked) start()
    }

    /** A capture callback, on the worker. Only the capture [start] last started counts. */
    fun handle(event: Event) {
        if(event.capture != capture || event.source != wanted || !host.ready()) return
        when(event) {
            // Only the start still wanted counts: a pause, a lock or a switch that stopped it meanwhile turns a late `started` into nothing.
            is Event.Started -> if(starting && !masked) {
                starting = false; sending = true; protectedMasked = false
                sentAt = SystemClock.elapsedRealtime()
                host.emit(LiveAudioEvent.Video(event.source, true, masked = false, reason = "", phase = "active"))
                Log.i("AudioLive", "provider=$provider videoActive source=${event.source}")
            }
            is Event.Masked -> if(sending) {
                protectedMasked = event.masked
                if(event.masked) {
                    host.emit(LiveAudioEvent.Video(event.source, false, masked = true, reason = event.reason, phase = "masked"))
                    // The capture keeps running with its frames withheld: for a robot steered by sight the picture is gone.
                    host.withheld()
                } else {
                    sentAt = SystemClock.elapsedRealtime()
                    host.emit(LiveAudioEvent.Video(event.source, true, masked = false, reason = "", phase = "active"))
                }
            }
            is Event.Stopped -> stop(event.reason)
            is Event.Picture -> if(sending && !masked && !protectedMasked && host.send(event.frame)) sentAt = SystemClock.elapsedRealtime()
        }
    }

    /** An unmasked [source] is leaving the phone right now. */
    fun sharing(source: String): Boolean = wanted == source && sending && !masked && !protectedMasked

    /**
     * Why the model cannot see what [source] shows right now, or null when its picture is reaching the
     * provider: another source is shared, the capture is still starting or withheld (lock, pause,
     * privacy), or it is on with no frame leaving for [stallMs] (a stalled camera, frames dropped by a
     * congested connection before they are sent).
     */
    fun blocked(source: String, now: Long, stallMs: Long): String? = when {
        host.deviceLocked() -> "device_locked"
        wanted != source -> "${source}_not_active"
        masked -> "${source}_paused"
        starting || !sending -> "${source}_starting"
        protectedMasked -> "${source}_masked"
        now - sentAt > stallMs -> "${source}_stalled"
        else -> null
    }

    /** Stops capture and waits until its resources are released; the session is over. */
    fun release() {
        capture = 0L; wanted = "none"; sending = false; starting = false
        if(created) io.release()
    }

    companion object {
        const val PRIVACY_CHECK_MS = 100L
    }
}
