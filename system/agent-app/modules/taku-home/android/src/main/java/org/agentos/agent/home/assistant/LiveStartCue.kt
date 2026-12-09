// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log

/**
 * The Live Talk start cue, played the moment a power-key or in-app start is accepted, before settings
 * are read or the Audio Engine is reached. The same rule as the engine's wake cue: normal ringer gives
 * a short, soft tone with a click haptic, vibrate mode only the click, silent mode or Do Not Disturb
 * nothing. The open request then tells the engine not to play it again (`startCue: false`).
 */
internal object LiveStartCue {
  fun play(context: Context, entry: String) {
    val audio = context.getSystemService(AudioManager::class.java)
    val filter = context.getSystemService(NotificationManager::class.java).currentInterruptionFilter
    val dnd = filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN && filter != NotificationManager.INTERRUPTION_FILTER_ALL
    val ringer = audio.ringerMode
    if (!dnd && ringer == AudioManager.RINGER_MODE_NORMAL) runCatching {
      val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 45)
      tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
      Handler(Looper.getMainLooper()).postDelayed({ tone.release() }, 300)
    }
    if (!dnd && ringer != AudioManager.RINGER_MODE_SILENT) runCatching {
      context.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
    }
    Log.i("LiveTalk", "startCue entry=$entry ringer=$ringer dnd=$dnd")
  }
}
