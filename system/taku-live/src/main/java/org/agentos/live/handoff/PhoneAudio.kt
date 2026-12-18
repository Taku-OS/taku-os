package org.agentos.live.handoff

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.agentos.agent.home.ScreenState
import org.agentos.agent.home.assistant.TakuLiveVoice
import org.agentos.live.data.SpeechVoice
import org.agentos.live.data.TakuLiveSettings
import org.agentos.live.service.SessionNotice

/** Phone microphone only after its owner opted in, closed the panel, and Skydive released its mic.
 * An old reader never publishes into a newer session. The relay has no audio queue on the phone. */
internal class PhoneAudio(
    private val app: Context,
    private val settings: TakuLiveSettings,
    private val onMute: (Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var speaking = false
    @Volatile private var quietUntil = 0L
    private var voice: TakuLiveVoice? = null

    @SuppressLint("MissingPermission") // LiveHandoff requires microphoneProblem() == null before every activation.
    fun listen() {
        if (recorder != null) return
        val source = runCatching {
            val min = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            require(min > 0)
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 48_000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(7680, min))
        }.getOrNull()
        if (source == null || !runCatching {
                source.startRecording()
                source.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }.getOrDefault(false)) {
            source?.release()
            unavailable()
            return
        }
        recorder = source
        onMute(false)
        Thread({
            try {
                val block = ByteArray(1_920) // 20 ms, signed little-endian Int16 mono
                while (recorder === source) {
                    val count = source.read(block, 0, block.size)
                    if (count <= 0 || !ScreenState.usable(app)) break
                    if (!speaking && SystemClock.elapsedRealtime() >= quietUntil && recorder === source && count == block.size) {
                        Handoff.sendAudio(block)
                    }
                }
            } catch (_: RuntimeException) {
                // Permission can be revoked while AudioRecord is blocked in read().
            } finally {
                main.post {
                    if (recorder === source) {
                        pause()
                        unavailable()
                    }
                }
            }
        }, "LiveHandoffPCM").start()
    }

    private fun unavailable() {
        onMute(true)
        SessionNotice.show(app, "无法转发麦克风。请切回手机或检查录音权限。")
    }

    fun speak(text: String) {
        if (!settings.current.speech || text.isBlank()) return
        // Never send a paired device's reply to a third-party speech provider.
        if (settings.current.speechVoice != SpeechVoice.PHONE || TakuLiveVoice.unavailable(app) != null) {
            SessionNotice.show(app, text.take(120))
            return
        }
        val speaker = voice ?: TakuLiveVoice(app, settings, onAudible = {}) { active ->
            if (!active) quietUntil = SystemClock.elapsedRealtime() + 250L
            speaking = active
        }.also { voice = it }
        if (speaker.say(text) != null) SessionNotice.show(app, text.take(120))
    }

    fun pause() {
        val old = recorder
        recorder = null
        if (old != null) {
            runCatching { old.stop() }
            old.release()
            onMute(true)
        }
        voice?.stop()
        speaking = false
    }

    fun close() {
        pause()
        voice?.close()
        voice = null
    }
}
