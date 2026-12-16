// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.NotificationManager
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

    override fun audible(): Boolean = StartCue.feedback(context) == CueFeedback.Cue.Tone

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
            LiveConnectCuePolicy.Effect.ConnectedTick -> if(StartCue.feedback(context) != CueFeedback.Cue.None) runCatching {
                context.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            }
        }
    }

    private companion object {
        const val VOLUME = 30
        const val PULSE_MS = 400
    }
}

/**
 * The Live Talk start cue played by the engine for clients that did not cue the start themselves
 * (Taku Agent cues its own entries the moment they are pressed). Normal ringer: a short, soft tone
 * on the media stream (a notification volume turned down would hide it) with a click haptic.
 * Vibrate mode: the click only. Silent mode or Do Not Disturb: nothing.
 */
internal object StartCue {
    fun feedback(context: Context): CueFeedback.Cue {
        val audio = context.getSystemService(AudioManager::class.java)
        val filter = context.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        return CueFeedback.cue(audio.ringerMode, filter)
    }

    fun play(context: Context, entry: String) {
        val cue = feedback(context)
        if (cue == CueFeedback.Cue.Tone) runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 45)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tone.release() }, 300)
        }
        if (cue != CueFeedback.Cue.None) runCatching {
            context.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
        Log.i("AudioLive", "startCue entry=$entry cue=$cue")
    }
}
