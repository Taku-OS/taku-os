package org.agentos.assistant

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/** Java-facing adapter; capture/encoding and SELinux-safe writes stay in the shared recorder. */
internal class RecorderCapture(file: File, maxBytes: Long, private val failed: Consumer<String>) {
    private val recorder = MicrophoneAacRecorder(file, maxBytes) { failed.accept(it) }
    private val warned = AtomicBoolean()
    private val monitor = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configurations: MutableList<AudioRecordingConfiguration>?) {
            checkSilence()
        }
    }

    private fun checkSilence() {
        if (recorder.activeRecordingConfiguration?.isClientSilenced == true && warned.compareAndSet(false, true))
            failed.accept("CAPTURE_SILENCED")
    }

    fun start() {
        recorder.registerAudioRecordingCallback(Executor { it.run() }, monitor)
        recorder.start()
        checkSilence()
    }
    fun stop() {
        runCatching { checkSilence() }
        recorder.stop()
    }
    fun release() = recorder.release()

    companion object {
        // Reserve the microphone before the foreground service starts, including its startup wait.
        @JvmStatic fun claim(context: Context) {
            if (context.getSystemService(AudioManager::class.java)?.isMicrophoneMute == true)
                throw IOException("CAPTURE_SILENCED")
            AudioSessionBridge.get(context).reserveVoiceMemo()
        }
        @JvmStatic fun releaseClaim(context: Context) = AudioSessionBridge.get(context).releaseVoiceMemo()
    }
}
