// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import android.os.Bundle
import android.os.Message

/** Messages between the engine and its `:live_rtc` process. Private to this package's two ends. */
internal object LiveRtcProtocol {
    const val PREPARE = 1
    const val CREATE_OFFER = 2
    const val SET_ANSWER = 3
    const val SEND = 4
    const val FRAME = 5
    const val SAMPLE_STATS = 6
    const val CLOSE = 7

    const val PID = 100
    const val LOCAL_OFFER = 101
    const val ICE_STATE = 102
    const val CHANNEL_OPEN = 103
    const val DATA = 104
    const val DATA_SENT = 105
    const val FRAME_RELEASED = 106
    const val STATS = 107
    const val AUDIO_STARVED = 108
    const val FAILED = 109
    const val FRAME_CLOCK = 110

    const val SPEC = "spec"
    const val MEMORY = "memory"
    const val SDP = "sdp"
    const val BYTES = "bytes"
    const val BINARY = "binary"
    const val DEADLINE_MS = "deadlineMs"
    const val ID = "id"
    const val EPOCH = "epoch"
    const val WIDTH = "width"
    const val HEIGHT = "height"
    const val ROTATION = "rotation"
    const val CAPTURED_AT_NS = "capturedAtNs"
    const val APART_MS = "apartMs"
    const val STATE = "state"
    const val REASON = "reason"
    const val DETAIL = "detail"
    const val INJECTED = "injected"
    const val STARVED = "starved"
    const val PACKETS = "packets"
    const val ENERGY = "energy"
    const val FRAMES = "frames"

    fun message(what: Int, fill: Bundle.() -> Unit = {}): Message = Message.obtain(null, what).apply { data = Bundle().apply(fill) }

    fun Bundle.putData(message: DataFrame) { putByteArray(BYTES, message.bytes); putBoolean(BINARY, message.binary) }
    fun Bundle.data() = DataFrame(getByteArray(BYTES)!!, getBoolean(BINARY))

    fun Bundle.putStats(stats: PeerStats) {
        putLong(INJECTED, stats.injectedFrames); putLong(STARVED, stats.starvedFrames)
        putLong(PACKETS, stats.audioPacketsSent); putDouble(ENERGY, stats.audioEnergy)
        putLong(FRAMES, stats.videoFramesSent)
    }
    fun Bundle.stats() = PeerStats(getLong(INJECTED), getLong(STARVED), getLong(PACKETS), getDouble(ENERGY), getLong(FRAMES))
}
