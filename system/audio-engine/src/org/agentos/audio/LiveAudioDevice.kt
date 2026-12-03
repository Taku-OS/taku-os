// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.util.ArrayDeque

/** One generated reply as it moves through the shared playback queue. */
internal open class LiveOutputTurn(val id: String, val inputId: String?) {
    val text = StringBuilder()
    var final = false
    var interrupted = false
    var speaking = false
    var complete = false
    var pendingBytes = 0
    var endFrame = 0L
    /** Written-frame position of this turn's first PCM byte, or -1 before any audio. */
    var startFrame = -1L
    /** End frame of this turn's last acknowledged chunk, or -1 when none has been acknowledged. */
    var ackedFrame = -1L
}

/** What a Live Talk driver hears back from its microphone and speaker. */
internal interface LiveAudioListener {
    fun emit(event: LiveAudioEvent)
    fun level(level: Float, frames: Int)
    /** Sends one captured PCM block; returns whether the provider accepted it. */
    fun upload(bytes: ByteArray, count: Int): Boolean
    fun localSpeechStarted()
    fun localSpeechMayEnd(): Boolean = true
    fun speechChanged(active: Boolean) {}
    /** A final reply finished playing (or completed without audio). */
    fun remember(turn: LiveOutputTurn) {}
    /** Every frame of a chunk enqueued with an [PlaybackChunkAck] has left the speaker. */
    fun chunkPlayed(ack: PlaybackChunkAck) {}
    /** A complete, uninterrupted turn that produced audio has finished playing. */
    fun turnPlayed(turn: LiveOutputTurn) {}
}

/**
 * The microphone and speaker of one Live Talk lease: the phone's own ([LiveAudioIo]) or an external
 * board's ([LivePeripheralAudio]). Every method except [stopNow] runs on the owning driver's worker thread.
 */
internal interface LiveAudioDevice {
    val outputs: ArrayDeque<LiveOutputTurn>
    val active: Boolean
    val speaking: Boolean
    val capturedFrames: Long
    val uploadedFrames: Long
    val playbackFrames: Long
    fun start()
    /** Stops capture and output from any thread without waiting for the worker. */
    fun stopNow()
    fun resumeClock()
    fun capture()
    fun play()
    fun setSpeech(active: Boolean)
    fun enqueue(turn: LiveOutputTurn, bytes: ByteArray, ack: PlaybackChunkAck? = null)
    /**
     * Drops queued audio; only turns that were audibly speaking report the [state]. Returns how many
     * milliseconds of the audible turn's unfinished head chunk were heard (0 if it had not started).
     */
    fun stopPlayback(state: String, current: LiveOutputTurn?): Long
    fun clear()
    fun release(): Boolean
}
