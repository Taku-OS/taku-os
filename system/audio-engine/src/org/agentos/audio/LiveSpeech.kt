// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * The phone's own voice for a model that answers in text. It only makes PCM: the call's [LiveAudioIo]
 * plays it, so there is one playback lease and one echo reference.
 */
internal interface LiveSpeech {
    /** 24 kHz PCM16 of the reply [id]. [failure] ends the call: a model without a voice is no call. */
    class Block(val id: String, val pcm: ByteArray, val last: Boolean, val failure: String? = null)

    /** Speaks [text] after everything said before; [last] when the reply [id] is complete. */
    fun say(id: String, text: String, last: Boolean)
    /** The next PCM in order, or null while none is ready. */
    fun poll(): Block?
    /** Drops everything not polled yet. */
    fun cancel()
    fun close()
}
