// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/**
 * Pure parts of "Hey Taku": the reader → inference hand-off, the keyword vocabulary, the capture kept
 * after a hit, and the decisions about when the listener may use the microphone. No Android here, so
 * host tests run all of it.
 */

/**
 * Bounded hand-off from the listener's audio-priority reader thread to its inference thread. The
 * reader never blocks on Silero VAD or keyword decoding: when inference falls behind, the oldest
 * window is dropped and the next one is marked [Frame.gapBefore].
 */
internal class PcmFrameQueue(private val capacity: Int) {
    /** [gapBefore]: audio immediately before this frame was dropped, so it does not continue the previous one. */
    class Frame(val data: ByteArray, val count: Int, var gapBefore: Boolean, val reset: Boolean = false)
    private val lock = Object()
    private val frames = ArrayDeque<Frame>()
    private var gap = false
    var dropped = 0L
        private set
    var highWater = 0
        private set

    init { require(capacity > 0) }

    /**
     * Queues a copy of [count] bytes. Returns false when an older window had to be dropped; the gap is
     * marked on the oldest window still queued, the first one that no longer follows its predecessor.
     */
    fun push(data: ByteArray, count: Int = data.size): Boolean = synchronized(lock) {
        require(count in 0..data.size)
        var kept = true
        while (frames.size >= capacity) {
            frames.removeFirst(); dropped++; kept = false
            val head = frames.firstOrNull()
            if (head != null) head.gapBefore = true else gap = true
        }
        frames.addLast(Frame(data.copyOf(count), count, gap))
        gap = false
        if (frames.size > highWater) highWater = frames.size
        lock.notifyAll()
        kept
    }

    /** Discards queued audio and tells the consumer to reset its detectors (a new recorder started). */
    fun reset() = synchronized(lock) {
        frames.clear(); gap = false
        frames.addLast(Frame(ByteArray(0), 0, gapBefore = false, reset = true))
        lock.notifyAll()
    }

    /** Wakes a waiting [take] so the consumer can re-check whether the producer has finished. */
    fun wake() = synchronized(lock) { lock.notifyAll() }

    fun take(timeoutMs: Long): Frame? = synchronized(lock) {
        if (frames.isEmpty() && timeoutMs > 0) lock.wait(timeoutMs)
        frames.removeFirstOrNull()
    }

    val size: Int get() = synchronized(lock) { frames.size }
}

/** Fixed-size ring of the most recent PCM16 bytes, written without allocating: the audio just before speech started. */
internal class PcmRingBuffer(val capacity: Int = 48_000) {
    private val data = ByteArray(capacity)
    private var start = 0
    var size = 0
        private set

    fun write(bytes: ByteArray, count: Int = bytes.size) {
        require(count in 0..bytes.size)
        var offset = maxOf(0, count - capacity)
        while (offset < count) {
            val end = (start + size) % capacity
            val chunk = minOf(count - offset, capacity - end)
            System.arraycopy(bytes, offset, data, end, chunk)
            offset += chunk
            val overflow = size + chunk - capacity
            if (overflow > 0) { start = (start + overflow) % capacity; size = capacity } else size += chunk
        }
    }

    /** The buffered bytes, oldest first, trimmed to whole 16-bit samples. */
    fun snapshot(): ByteArray {
        val count = size - size % 2
        val out = ByteArray(count)
        val first = minOf(count, capacity - start)
        System.arraycopy(data, start, out, 0, first)
        if (first < count) System.arraycopy(data, 0, out, first, count - first)
        return out
    }

    fun clear() { start = 0; size = 0 }
}

/** Decode only during near-field speech and a bounded tail (the keyword spotter needs trailing blanks). */
internal class KeywordWindow(private val tailWindows: Int = 32) {
    private var remaining = 0
    enum class Feed { Skip, Start, Continue, Reset }
    fun next(speech: Boolean): Feed {
        if (speech) {
            val first = remaining == 0
            remaining = tailWindows
            return if (first) Feed.Start else Feed.Continue
        }
        if (remaining == 0) return Feed.Skip
        remaining--
        return if (remaining == 0) Feed.Reset else Feed.Continue
    }
    fun reset() { remaining = 0 }
}

/**
 * The listener's signal constants: Silero windows of 512 samples (32 ms at 16 kHz), and the speech
 * test shared by keyword gating and the post-keyword speech count (probability and near-field level).
 */
internal object WakeSignal {
    const val WINDOW = 512
    const val WINDOW_MS = 32
    const val SPEECH_PROBABILITY = 0.6f
    const val NEAR_FIELD_RMS = 300.0
    fun speech(probability: Float, rms: Double): Boolean = probability >= SPEECH_PROBABILITY && rms >= NEAR_FIELD_RMS
}

/**
 * The one internal keyword set: "Hey Taku" and "嘿 Taku" are both always on, each with the readings
 * people actually use (American "TAH-koo", the flatter "TACK-oo", a reduced first vowel, a final
 * "-ko", and Mandarin readings 塔酷 / 他酷). Every token exists in the bilingual zipformer2 KWS
 * vocabulary (`kws/tokens.txt`). There is no user choice of wake word.
 */
internal object WakeKeywords {
    private val readings = listOf(
        listOf("HH EY1 T AA1 K UW0", "HH EY1 T AA1 K UW1", "HH EY1 T AE1 K UW0", "HH EY1 T AE1 K UW1",
            "HH EY1 T AH0 K UW1", "HH EY1 T AA1 K OW0"),
        listOf("h ēi T AA1 K UW0", "h ēi T AA1 K UW1", "h ēi T AE1 K UW1", "h ēi T AE1 K UW0",
            "h ēi t ǎ k ù", "h ēi t ā k ù"))
    /**
     * Sherpa's own defaults, set explicitly so they are one reviewed place to calibrate on a device
     * (recall against false wakes, locked and unlocked). A higher threshold wakes less often.
     */
    const val SCORE = 1.5f
    const val THRESHOLD = 0.25f
    /** Every token the readings use, for vocabulary checks against the shipped model. */
    fun allTokens(): Set<String> = readings.flatten().flatMap { it.split(' ') }.toSet()
    /** The sherpa keywords file: one reading per line, labelled with its phrase (0 English, 1 Chinese). */
    fun encoded(): String = readings.flatMapIndexed { phrase, list -> list.map { "$it @$phrase" } }.joinToString("\n")
}

/** What the user said after the keyword, handed once to the Live call that claimed it. */
internal class WakeAudio(val pcm: ByteArray, val speech: Boolean)

/**
 * The audio after one keyword hit: PCM16 16 kHz mono, at most [capacity] bytes (8 s). The listener
 * keeps filling it on its own microphone until the Live driver that claimed it calls [finish] (right
 * before that driver starts its own microphone) or it is dropped. [release] asks the listener to stop
 * its microphone without waiting; it is set by the listener and runs outside this object's lock.
 */
internal class WakeCapture(val id: String, val hitAt: Long, private val capacity: Int = MAX_BYTES) {
    enum class State { Collecting, Claimed, Finished, Dropped }
    private val data = ByteArray(capacity)
    private var size = 0
    private var speechMs = 0
    /** The listener appended everything it read after [release]; [finish] waits for this, bounded. */
    private var drained = false
    /** Set by the listener that fills this capture; without one there is nothing to stop or wait for. */
    @Volatile var release: (() -> Unit)? = null
    var state = State.Collecting
        @Synchronized get
        private set

    /** Appends one captured window; false once nothing more is kept (full, finished or dropped). */
    @Synchronized fun append(bytes: ByteArray, count: Int, speech: Boolean, windowMs: Int = WakeSignal.WINDOW_MS): Boolean {
        if (state != State.Collecting && state != State.Claimed) return false
        val kept = minOf(capacity - size, count - count % 2)
        if (kept <= 0) return false
        System.arraycopy(bytes, 0, data, size, kept)
        size += kept
        if (speech) speechMs += windowMs
        return true
    }

    /** The listener's microphone has stopped and every window it read is appended. */
    @Synchronized fun drained() { drained = true; (this as Object).notifyAll() }

    /** The listener keeps its microphone for this capture while it is collecting or claimed. */
    @Synchronized fun live(): Boolean = state == State.Collecting || state == State.Claimed
    @Synchronized fun claimed(): Boolean = state == State.Claimed
    /** A claimed capture nobody finished within [CLAIM_LIMIT_MS] gives the microphone back. */
    @Synchronized fun overdue(now: Long): Boolean = live() && now - hitAt >= CLAIM_LIMIT_MS
    @Synchronized internal fun claim(): Boolean {
        if (state != State.Collecting) return false
        state = State.Claimed
        return true
    }

    /**
     * Used once by the claiming driver: stops the listener's microphone, waits at most [waitMs] for
     * what it still had queued to be appended, and returns the audio, or null when the capture was
     * dropped meanwhile. It never waits for the listener's threads to end, so the driver's worker
     * stalls for [waitMs] at most.
     */
    fun finish(waitMs: Long = DRAIN_WAIT_MS): WakeAudio? {
        if (!claimed()) return null
        val stop = release
        runCatching { stop?.invoke() }
        synchronized(this) {
            if (stop == null) drained = true
            val deadline = System.nanoTime() + waitMs * 1_000_000L
            while (!drained && state == State.Claimed) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                if (left <= 0L) break
                try { (this as Object).wait(left) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
            if (state != State.Claimed) return null
            state = State.Finished
            val audio = WakeAudio(data.copyOf(size), speechMs >= SPEECH_MS)
            data.fill(0, 0, size); size = 0
            return audio
        }
    }

    /** Discards the audio; the listener goes back to spotting the keyword. */
    @Synchronized fun drop() {
        if (state == State.Finished || state == State.Dropped) return
        state = State.Dropped
        data.fill(0, 0, size); size = 0
        (this as Object).notifyAll()
    }

    /** Discards the audio and stops the listener's microphone at once (the user muted the call that claimed it). */
    fun cancel() {
        val wasLive = live()
        drop()
        if (wasLive) runCatching { release?.invoke() }
    }

    companion object {
        /** 8 s of PCM16 16 kHz mono after the keyword. */
        const val MAX_BYTES = 8 * 32_000
        /** At least this much speech after the keyword means the user kept talking ("Hey Taku, what's the weather"). */
        const val SPEECH_MS = 300
        const val CLAIM_LIMIT_MS = 30_000L
        /** How long [finish] waits for the listener to append its queued windows (VAD only, no keyword decoding). */
        const val DRAIN_WAIT_MS = 300L
    }
}

/**
 * Captures waiting for Taku Agent's Live call, keyed by `wakeId`. Each is claimed at most once and
 * only within [TTL_MS] of its hit; a newer hit replaces an older unclaimed one.
 */
internal object WakeCaptures {
    const val TTL_MS = 10_000L
    private val pending = LinkedHashMap<String, WakeCapture>()

    @Synchronized fun offer(capture: WakeCapture) {
        pending.values.forEach { it.drop() }
        pending.clear()
        pending[capture.id] = capture
    }

    /** Removes and claims [id]. Unknown, expired, already used or dropped captures give null. */
    @Synchronized fun claim(id: String?, now: Long): WakeCapture? {
        if (id == null) return null
        val capture = pending.remove(id) ?: return null
        if (now - capture.hitAt >= TTL_MS || !capture.claim()) { capture.drop(); return null }
        return capture
    }

    /** Drops captures nobody claimed in time. Returns whether one was dropped. */
    @Synchronized fun expire(now: Long): Boolean {
        val old = pending.values.filter { now - it.hitAt >= TTL_MS }
        old.forEach { it.drop(); pending.remove(it.id) }
        return old.isNotEmpty()
    }

    /** Taku Agent refused or could not be reached: the capture is dropped unused. */
    @Synchronized fun withdraw(id: String): Boolean {
        val capture = pending.remove(id) ?: return false
        capture.drop()
        return true
    }

    @Synchronized fun clear() { pending.values.forEach { it.drop() }; pending.clear() }
}

/** The runtime state reported in the settings snapshot (`wake.state`, `wake.blockedReason`). */
internal data class WakeStatus(val state: String, val blockedReason: String?) {
    companion object {
        const val OFF = "off"
        const val LISTENING = "listening"
        const val PAUSED = "paused"
        const val STOPPED = "stopped"
        const val BLOCKED = "blocked"
        val STATES = listOf(OFF, LISTENING, PAUSED, STOPPED, BLOCKED)
        val REASONS = listOf("permission", "models_unavailable", "call", "recording", "live", "locked", "unsupported")
    }
}

/**
 * When the listener may use the microphone. [enabled]/[allowWhenLocked] are the saved setting;
 * [stopped]/[paused] the user's Stop (until reboot or re-enable) and Pause; [permission] microphone
 * and notification permission; [models] the VAD and keyword models; [voiceEnabled] System AI and the
 * Taku Audio voice switch; [armed] the engine runs as the listening foreground service in this boot.
 * [setupReady] requires provisioning and the user's first unlock in this boot, independently of the keyguard.
 * The rest are yields: an engine session, a phone or VoIP call, another app recording, the keyguard.
 */
internal data class WakeConditions(
    val enabled: Boolean, val allowWhenLocked: Boolean = true,
    val stopped: Boolean = false, val paused: Boolean = false,
    val permission: Boolean = true, val models: Boolean = true, val voiceEnabled: Boolean = true,
    val armed: Boolean = false,
    val session: Boolean = false, val call: Boolean = false, val recording: Boolean = false, val locked: Boolean = false,
    val setupReady: Boolean,
)

internal object WakePolicy {
    fun setupReady(provisioned: Int, userComplete: Int, unlocked: Boolean): Boolean =
        provisioned == 1 && userComplete == 1 && unlocked

    fun status(c: WakeConditions): WakeStatus = when {
        !c.enabled || !c.setupReady -> WakeStatus(WakeStatus.OFF, null)
        c.stopped -> WakeStatus(WakeStatus.STOPPED, null)
        c.paused -> WakeStatus(WakeStatus.PAUSED, null)
        !c.permission -> WakeStatus(WakeStatus.BLOCKED, "permission")
        !c.models -> WakeStatus(WakeStatus.BLOCKED, "models_unavailable")
        !c.voiceEnabled -> WakeStatus(WakeStatus.BLOCKED, "unsupported")
        // On, but the listening service has not started in this boot yet (it starts when Taku Agent's home
        // screen or the Taku Audio page is shown; Android grants a microphone service only from a visible app).
        !c.armed -> WakeStatus(WakeStatus.OFF, null)
        c.session -> WakeStatus(WakeStatus.BLOCKED, "live")
        c.call -> WakeStatus(WakeStatus.BLOCKED, "call")
        c.recording -> WakeStatus(WakeStatus.BLOCKED, "recording")
        c.locked && !c.allowWhenLocked -> WakeStatus(WakeStatus.BLOCKED, "locked")
        else -> WakeStatus(WakeStatus.LISTENING, null)
    }

    /** `ENSURE_WAKE`: become the listening foreground service. Anything else stops at once. */
    fun arm(c: WakeConditions): Boolean = c.setupReady && c.enabled && !c.stopped && !c.paused && c.permission && c.models && c.voiceEnabled

    /** An armed service keeps running (its notification offers Resume) unless one of these ended it. */
    fun keep(c: WakeConditions): Boolean = c.setupReady && c.enabled && !c.stopped && c.permission && c.models

    /** The microphone is open for keyword spotting only in this state. */
    fun capture(c: WakeConditions): Boolean = c.armed && status(c).state == WakeStatus.LISTENING
}

/** Yield inputs read from the platform, decided here. */
internal object WakeYield {
    /** `AudioManager.MODE_*`: ringtone, in call, in communication, call screening and the two redirect modes. */
    fun call(mode: Int): Boolean = mode in 1..6

    /** One `AudioRecordingConfiguration`: the client's audio session and whether Android silenced it. */
    class Recording(val session: Int, val silenced: Boolean)

    /**
     * Another client records: any configuration that is not the listener's own recorder ([own], 0 when
     * it has none), or the listener's own one silenced because another client took the microphone.
     * The engine's own Live and dictation recorders also count, but a running session reports `live` first.
     */
    fun recording(configs: List<Recording>, own: Int): Boolean =
        configs.any { own == 0 || it.session != own || it.silenced }
}

/**
 * Stop and Pause hold for the boot they were made in. A mark is the `Settings.Global.BOOT_COUNT` at the
 * time; [NONE] means none. An unknown boot count (-1) still matches itself, so a user's Stop is never
 * lost to a missing counter; turning listening on clears it.
 */
internal object WakeBootMarks {
    const val NONE = Int.MIN_VALUE
    fun active(mark: Int, boot: Int): Boolean = mark != NONE && mark == boot
}

/**
 * Force-stop detection. Android does not tell a force-stopped app that it was stopped; the next process
 * reads its exit history instead. A `REASON_USER_REQUESTED` exit (Settings "Force stop", the task
 * manager's Stop, `am force-stop`) after the current boot began and not handled before marks wake
 * listening stopped for this boot.
 */
internal object WakeForceStop {
    /** `ApplicationExitInfo.REASON_USER_REQUESTED`. */
    const val REASON_USER_REQUESTED = 10
    class Exit(val reason: Int, val timestamp: Long)

    /** The newest such exit after [bootWallMs] (wall clock at boot) and after [seenMs] (last handled), or null. */
    fun newest(exits: List<Exit>, bootWallMs: Long, seenMs: Long): Long? =
        exits.filter { it.reason == REASON_USER_REQUESTED && it.timestamp > bootWallMs && it.timestamp > seenMs }
            .maxOfOrNull { it.timestamp }
}

/** The wake part of a settings snapshot: the saved setting and whether voice features are on. */
internal data class WakeSetting(val enabled: Boolean, val allowWhenLocked: Boolean, val voiceEnabled: Boolean) {
    companion object {
        /** From the broker snapshot (`wake`, `enabled`, `audioEnabled`); null when it carries no readable wake setting. */
        fun from(snapshot: JSONObject?): WakeSetting? {
            val wake = snapshot?.optJSONObject("wake") ?: return null
            val enabled = wake.opt("enabled") as? Boolean ?: return null
            val locked = wake.opt("allowWhenLocked") as? Boolean ?: return null
            return WakeSetting(enabled, locked, snapshot.optBoolean("enabled") && snapshot.optBoolean("audioEnabled"))
        }
    }
}
