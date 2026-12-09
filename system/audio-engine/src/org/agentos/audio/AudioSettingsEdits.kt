// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context

/**
 * How the Taku Audio page turns one control the user touched into a settings command, so that a page
 * left open never writes back what it read earlier. Free of views; host tests run it against the
 * same broker fake as the open-access provider.
 *
 * Robot, standby and wake settings are patches: only the touched field travels and the
 * configuration service keeps the rest, merging under its own lock. No control reads the settings
 * first to fill in the fields it did not change.
 */
internal object AudioSettingsEdits {
    fun robotEnabled(enabled: Boolean) = AudioSettings.liveRobot(enabled = enabled)
    fun robotFps(fps: Int) = AudioSettings.liveRobot(fps = fps)
    /** Robot control cannot run without an address, so clearing it also turns robot control off. */
    fun robotEndpoint(address: String) = AudioSettings.liveRobot(enabled = if (address.isEmpty()) false else null, endpoint = address)

    fun standbyEnabled(enabled: Boolean) = AudioSettings.liveStandby(enabled = enabled)
    fun standbyLockWake(enabled: Boolean) = AudioSettings.liveStandby(lockScreenWakeEnabled = enabled)
    /** The two timeouts are one choice on the page (a pair from its list), so they travel together. */
    fun standbyTimeouts(hotSec: Int, coldSec: Int) = AudioSettings.liveStandby(hotTimeoutSec = hotSec, coldTimeoutSec = coldSec)
    fun wakeEnabled(enabled: Boolean) = AudioSettings.wake(enabled = enabled)
    fun wakeMode(mode: String) = AudioSettings.wake(mode = mode)
    fun wakeKeywords(keywords: List<String>) = AudioSettings.wake(keywords = keywords)

    /**
     * After a reboot: listen again if wake is still wanted and [armed] says it is not running. Whether
     * it is still wanted is read now, not taken from the page; what is sent is the switch alone, so
     * the mode and the keywords stay whatever is saved. Returns the settings after it, or as read.
     */
    fun rearm(context: Context, armed: () -> Boolean): AudioSettingsSnapshot {
        val saved = AudioSettings.execute(context, AudioSettingsCommand.Read)
        if (!saved.live.standby.alwaysOnWake || armed()) return saved
        return AudioSettings.execute(context, wakeEnabled(true))
    }
}

/** The settings revisions a snapshot carries: the system configuration's and the audio settings'. */
internal typealias AudioSettingsRevisions = Pair<Long, Long>

/**
 * Decides when the open Taku Audio page reads the settings again. The configuration service pushes
 * a snapshot to its subscribers when they subscribe, on every change (whoever made it) and again as a
 * keepalive. The page and the subscription are two connections, so the first push may already be
 * newer than what the page read: every push is compared with the revisions of the snapshot the page
 * shows. A push the page is level with, and a repeated push, change nothing. Main thread only.
 */
internal class AudioSettingsFollow {
    private var last: String? = null
    /** The revisions of a push that arrived during a request and was newer than the page then; null: none. */
    private var pending: AudioSettingsRevisions? = null
    private var waiting = false

    /**
     * A pushed snapshot arrived while the page shows the settings of [shown] (null: none, or a failed
     * read) and is [busy] with a request or not. True: read the settings now.
     */
    fun pushed(frame: String, shown: AudioSettingsRevisions?, busy: Boolean): Boolean {
        if (frame == last) return false
        last = frame
        val pushed = revisions(frame)
        if (pushed != null && pushed == shown) return false
        if (busy) { pending = pushed; waiting = true; return false }
        return true
    }

    /** The page finished a request and now shows [shown]. True: a push during it was newer than that, read again. */
    fun idle(shown: AudioSettingsRevisions?): Boolean {
        if (!waiting) return false
        val behind = pending.let { it == null || it != shown }
        waiting = false; pending = null
        return behind
    }

    /** The page stopped listening; the next subscription starts over. */
    fun reset() { last = null; pending = null; waiting = false }

    companion object {
        /** The revisions in a pushed snapshot, or null when it carries none (then it counts as newer). */
        fun revisions(frame: String): AudioSettingsRevisions? = try {
            org.json.JSONObject(frame).let { (it.get("systemRevision") as Number).toLong() to (it.get("audioRevision") as Number).toLong() }
        } catch (_: Exception) { null }
    }
}

/**
 * The page's subscription to the configuration service, kept for the engine process instead of one
 * per visit. The service has a small fixed number of subscriber slots and only notices that a
 * subscriber left when it next writes to it (its keepalive, [LINGER_MS] at the latest), so a page that
 * opened a new subscription on every return (rotation, a child page and back) could hold several
 * slots at once. Here a page that comes back within [LINGER_MS] takes over the stream that is still
 * open, and one that comes back later opens a new one after the old was closed that long ago: the
 * page never holds more than two slots, one live and one the service has yet to notice.
 *
 * [open] starts a stream that hands every pushed snapshot to its argument (any thread) and returns
 * the handle that closes it; [post] runs a block on the main thread, [later] after a delay. Main
 * thread only apart from the stream's deliveries.
 */
internal class AudioSettingsWatch(private val open: ((String) -> Unit) -> java.io.Closeable,
    private val post: (() -> Unit) -> Unit, private val later: (Long, () -> Unit) -> Unit) {
    private var stream: java.io.Closeable? = null
    private val listeners = ArrayList<(String) -> Unit>()
    private var last: String? = null
    /** Counts attach and detach, so a close scheduled by an earlier detach knows it is outdated. */
    private var turn = 0L

    /** [onFrame] gets every pushed snapshot from now on, starting with the newest one a kept stream already delivered. */
    fun attach(onFrame: (String) -> Unit) {
        turn++
        if (onFrame !in listeners) listeners.add(onFrame)
        if (stream != null) { last?.let(onFrame); return }
        last = null
        var mine: java.io.Closeable? = null
        mine = open { frame -> post { if (stream === mine) { last = frame; listeners.toList().forEach { it(frame) } } } }
        stream = mine
    }

    /** [onFrame] gets nothing more. With no page left the stream closes [LINGER_MS] later, unless one attached again meanwhile. */
    fun detach(onFrame: (String) -> Unit) {
        if (!listeners.remove(onFrame) || listeners.isNotEmpty()) return
        val mine = ++turn
        later(LINGER_MS) { if (turn == mine) { stream?.close(); stream = null; last = null } }
    }

    companion object {
        /** Longer than the configuration service's keepalive (10 s), after which it has noticed a closed subscriber. */
        const val LINGER_MS = 12_000L
    }
}
