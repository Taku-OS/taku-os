// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log

/**
 * Plays [LiveConnectCuePolicy] effects on the driver's worker thread. The dialing pulse is the first
 * half-second of the platform ringback tone, quiet, on the voice-call stream: the same route and
 * volume as the conversation that follows (Live has set the communication mode by then), and part
 * of what the echo canceller hears. One ToneGenerator per connect attempt, released on every Silence.
 */
internal class LiveConnectCue(private val context: Context) : LiveConnectCuePolicy.Sink {
    private var tone: ToneGenerator? = null

    override fun audible(): Boolean = WakeCue.feedback(context) == WakeFeedback.Cue.Tone

    override fun apply(effect: LiveConnectCuePolicy.Effect) {
        when(effect) {
            is LiveConnectCuePolicy.Effect.Beat -> runCatching {
                val player = tone ?: ToneGenerator(AudioManager.STREAM_VOICE_CALL, VOLUME).also { tone = it }
                player.startTone(ToneGenerator.TONE_SUP_RINGTONE, PULSE_MS)
            }.onFailure { Log.w("AudioLive", "connectCue beat failed ${it.javaClass.simpleName}") }
            is LiveConnectCuePolicy.Effect.Silence -> {
                tone?.let { runCatching { it.stopTone() }; runCatching { it.release() } }
                tone = null
            }
            LiveConnectCuePolicy.Effect.ConnectedTick -> if(WakeCue.feedback(context) != WakeFeedback.Cue.None) runCatching {
                context.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            }
        }
    }

    private companion object {
        const val VOLUME = 30
        const val PULSE_MS = 400
    }
}
