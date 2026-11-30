// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.net.Uri
import android.os.SystemClock
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicReference

/** PCM endpoints for the sole active, authorized PSTN call identified by Assistant. */
internal class PstnCallMedia(
    private val context: Context,
    private val attemptKey: String,
    private val failure: AtomicReference<String?>,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var nextCheck = 0L
    private var listening = false
    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        if (mode != AudioManager.MODE_IN_CALL) failure.compareAndSet(null, "CALL_ENDED")
    }

    fun ensureAuthorized(immediate: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!immediate && now < nextCheck) return
        val allowed = runCatching {
            context.contentResolver.call(AUTHORITY, "audio-access", attemptKey, null)?.getBoolean("allowed") == true
        }.getOrDefault(false)
        if (!allowed) throw AudioFailure("CALL_ENDED", "The authorized call is no longer active")
        nextCheck = now + 100
    }

    fun start(): Pair<AudioRecord, AudioTrack> {
        ensureAuthorized(immediate = true)
        if (audio.mode != AudioManager.MODE_IN_CALL) throw AudioFailure("CALL_AUDIO_UNAVAILABLE", "Android is not in PSTN call mode")
        val methods = api ?: throw AudioFailure("CALL_AUDIO_UNAVAILABLE", "Android PSTN audio APIs are unavailable")
        var capture: AudioRecord? = null
        var output: AudioTrack? = null
        try {
            audio.addOnModeChangedListener(context.mainExecutor, modeListener)
            listening = true
            capture = methods.downlink.invoke(audio, format(16000, AudioFormat.CHANNEL_IN_MONO)) as AudioRecord
            output = methods.uplink.invoke(audio, format(24000, AudioFormat.CHANNEL_OUT_MONO)) as AudioTrack
            if (capture.state != AudioRecord.STATE_INITIALIZED || output.state != AudioTrack.STATE_INITIALIZED)
                throw AudioFailure("CALL_AUDIO_UNAVAILABLE", "Android could not initialize the PSTN audio route")
            ensureAuthorized(immediate = true)
            if (audio.mode != AudioManager.MODE_IN_CALL || failure.get() != null)
                throw AudioFailure("CALL_ENDED", "The phone call ended while connecting its audio")
            return capture to output
        } catch (error: Exception) {
            runCatching { capture?.release() }
            runCatching { output?.release() }
            close()
            val cause = (error as? InvocationTargetException)?.targetException ?: error
            if (cause is AudioFailure) throw cause
            val code = if (cause is SecurityException) "CALL_AUDIO_PERMISSION_DENIED" else "CALL_AUDIO_UNAVAILABLE"
            throw AudioFailure(code, "Android refused to open the PSTN audio route")
        }
    }

    fun close(): Boolean {
        if (!listening) return true
        listening = false
        return runCatching { audio.removeOnModeChangedListener(modeListener) }.isSuccess
    }

    companion object {
        private val AUTHORITY = Uri.parse("content://org.agentos.assistant.dining-call")
        val required = listOf(
            Manifest.permission.RECORD_AUDIO,
            "android.permission.CALL_AUDIO_INTERCEPTION",
            // Audio policy also checks this permission when opening TELEPHONY_TX.
            "android.permission.MODIFY_PHONE_STATE",
            "android.permission.CAPTURE_AUDIO_OUTPUT",
        )

        private class Api(val available: Method, val downlink: Method, val uplink: Method)
        // These SystemApi methods are absent from the public SDK jar used by the development build.
        private val api by lazy {
            runCatching {
                val audio = AudioManager::class.java
                Api(audio.getMethod("isPstnCallAudioInterceptable"),
                    audio.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java),
                    audio.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java))
            }.getOrNull()
        }

        fun available(context: Context): Boolean {
            val manager = context.getSystemService(AudioManager::class.java)
            return runCatching { api?.available?.invoke(manager) == true }.getOrDefault(false)
        }

        fun missingPermissions(context: Context) =
            required.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

        private fun format(rate: Int, channel: Int) = AudioFormat.Builder().setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(channel).build()
    }
}
