// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import java.lang.invoke.VarHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Where the engine's recorder delivers microphone PCM16 mono. Never blocks. */
interface ExternalAudioSink {
    /** Takes the whole block or none of it; false means it was refused and is still the caller's. */
    fun write(pcm: ByteArray, count: Int): Boolean
    /** Bytes accepted but not yet handed to the peer. */
    fun backlogBytes(): Long
    /**
     * Whether PCM is expected. Inactive (muted, not started) sends silence and discards what is queued;
     * active without PCM is reported. What was queued before an activation is never sent after it.
     * Activate only after [IceState.CONNECTED]: the peer consumes audio before that and has nowhere to
     * send it, so the first words would be lost.
     */
    fun setActive(active: Boolean)
}

/** The peer's end of the same audio. Called from WebRTC's capture thread: no locks, no allocation. */
interface ExternalAudioFeed {
    /** Fills [target] completely, with silence where PCM is missing, and says which it was. */
    fun fill(target: ByteBuffer): Fill

    enum class Fill { PCM, STARVED, INACTIVE }
}

/**
 * Memory shared by the engine and the peer's process: a single-writer, single-reader PCM ring, plus
 * the two permissions that must take effect at once rather than after queued messages: since which byte
 * capture is active, and which video epoch may still be sent.
 */
class SharedMedia(memory: ByteBuffer, val sampleRate: Int) : ExternalAudioSink, ExternalAudioFeed {
    private val memory = memory.duplicate().order(ByteOrder.nativeOrder())
    private val capacity = sampleRate * 2
    /** The recorder delivers 40 ms blocks with jitter; playing one out at once would starve before the next. */
    private val cushion = sampleRate * 2 / 1000 * CUSHION_MS
    private var primed = false
    // Each side keeps its own view, because a buffer's position is not shared safely between threads.
    private val writerRing = ring()
    private val readerRing = ring()

    init { require(memory.capacity() >= bytes(sampleRate)) { "PCM ring is too small" } }

    private fun ring(): ByteBuffer = memory.duplicate().apply { limit(HEADER + capacity).position(HEADER) }.slice()
    // Acquire and release over aligned longs. Fences rather than a buffer VarHandle: compiled against
    // android.jar, Kotlin does not emit the VarHandle's polymorphic call and ART rejects it.
    private fun read(offset: Int): Long = memory.getLong(offset).also { VarHandle.acquireFence() }
    private fun store(offset: Int, value: Long) { VarHandle.releaseFence(); memory.putLong(offset, value) }

    override fun write(pcm: ByteArray, count: Int): Boolean {
        require(count in 0..pcm.size && count % 2 == 0) { "PCM must be whole samples" }
        val written = read(WRITTEN)
        if(count > capacity - (written - read(CONSUMED))) return false
        val start = (written % capacity).toInt()
        val first = minOf(count, capacity - start)
        writerRing.position(start); writerRing.put(pcm, 0, first)
        writerRing.position(0); writerRing.put(pcm, first, count - first)
        store(WRITTEN, written + count)
        return true
    }

    override fun backlogBytes(): Long = read(WRITTEN) - maxOf(read(CONSUMED), read(ACTIVE) - 1)

    /**
     * An activation names the position it starts at. The reader may not have run at all since the mute, and
     * must still skip what was queued before it.
     */
    override fun setActive(active: Boolean) {
        if(active != (read(ACTIVE) != INACTIVE)) store(ACTIVE, if(active) read(WRITTEN) + 1 else INACTIVE)
    }

    override fun fill(target: ByteBuffer): ExternalAudioFeed.Fill {
        target.clear()
        // Read before the permission: what is written after an activation is not mistaken for older PCM.
        val written = read(WRITTEN)
        val activation = read(ACTIVE)
        val start = if(activation == INACTIVE) written else activation - 1
        var consumed = read(CONSUMED)
        if(start > consumed) {
            // PCM queued before a mute must not be heard after it.
            consumed = start
            store(CONSUMED, consumed)
            primed = false
        }
        if(activation == INACTIVE) {
            primed = false
            silence(target)
            return ExternalAudioFeed.Fill.INACTIVE
        }
        val available = written - consumed
        primed = available >= if(primed) target.capacity() else maxOf(cushion, target.capacity())
        if(!primed) {
            silence(target)
            return ExternalAudioFeed.Fill.STARVED
        }
        val at = (consumed % capacity).toInt()
        val first = minOf(target.capacity(), capacity - at)
        copy(at, first, target)
        copy(0, target.capacity() - first, target)
        store(CONSUMED, consumed + target.capacity())
        return ExternalAudioFeed.Fill.PCM
    }

    private fun copy(from: Int, count: Int, target: ByteBuffer) {
        readerRing.limit(from + count).position(from)
        target.put(readerRing)
        readerRing.limit(capacity)
    }

    private fun silence(target: ByteBuffer) { while(target.hasRemaining()) target.put(0) }

    /** Frames of any other epoch are refused from the moment this returns, in both processes. */
    var videoEpoch: Long
        get() = read(EPOCH)
        set(value) = store(EPOCH, value)

    companion object {
        private const val WRITTEN = 0
        private const val CONSUMED = 8
        /** [INACTIVE], or one more than the position in the stream from which PCM may be sent. */
        private const val ACTIVE = 16
        private const val INACTIVE = 0L
        private const val EPOCH = 24
        private const val HEADER = 32
        private const val CUSHION_MS = 60

        /** Holds one second at [sampleRate]: above the preroll pacing the engine's capture already applies. */
        fun bytes(sampleRate: Int): Int = HEADER + sampleRate * 2
    }
}

/** Paces WebRTC's capture thread at one 10 ms frame per 10 ms; a disabled recorder no longer does. */
class CapturePacer(private val now: () -> Long, private val sleepUntil: (Long) -> Unit) {
    private var next = Long.MIN_VALUE

    /** Waits for the next frame and returns its capture time. A long stall restarts the clock instead of bursting. */
    fun await(): Long {
        val current = now()
        next = if(next == Long.MIN_VALUE || current - next > MAX_LATE_NS) current else next + FRAME_NS
        if(next > current) sleepUntil(next)
        return next
    }

    private companion object {
        const val FRAME_NS = 10_000_000L
        const val MAX_LATE_NS = 100_000_000L
    }
}

/** Counts what reached the peer, and reports each lasting gap in active capture once. Capture thread only writes. */
class AudioFeedMeter(private val report: (Long) -> Unit) {
    @Volatile var injected = 0L
        private set
    @Volatile var starved = 0L
        private set
    private var gap = 0

    fun count(fill: ExternalAudioFeed.Fill) {
        when(fill) {
            ExternalAudioFeed.Fill.PCM -> { injected++; gap = 0 }
            ExternalAudioFeed.Fill.INACTIVE -> gap = 0
            ExternalAudioFeed.Fill.STARVED -> { starved++; if(++gap == REPORT_FRAMES) report(gap * 10L) }
        }
    }

    private companion object { const val REPORT_FRAMES = 50 }
}
