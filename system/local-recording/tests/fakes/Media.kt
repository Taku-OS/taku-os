package android.media

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AudioRecordingConfiguration(val clientAudioSessionId: Int, val isClientSilenced: Boolean)
class AudioManager {
    companion object { const val MODE_NORMAL = 0 }
    fun interface OnModeChangedListener { fun changed(mode: Int) }
    abstract class AudioRecordingCallback { abstract fun onRecordingConfigChanged(c: List<AudioRecordingConfiguration>) }
    var callback: AudioRecordingCallback? = null
    var mode = MODE_NORMAL
    var isMicrophoneMute = false
    var listener: OnModeChangedListener? = null
    fun addOnModeChangedListener(e: java.util.concurrent.Executor, l: OnModeChangedListener) { listener = l }
    fun removeOnModeChangedListener(l: OnModeChangedListener) {}
    fun registerAudioRecordingCallback(c: AudioRecordingCallback, handler: android.os.Handler) { callback = c }
    fun unregisterAudioRecordingCallback(c: AudioRecordingCallback) { callback = null }
    @Volatile var lag = 0
    var external = false
    var silenced = false
    fun getActiveRecordingConfigurations() = buildList {
        if (AudioRecord.wake) add(AudioRecordingConfiguration(98, false))
        if (external) add(AudioRecordingConfiguration(99, false))
        if (AudioRecord.started && --lag < 0) {
            AudioRecord.registered = true
            add(AudioRecordingConfiguration(42, silenced))
        }
    }
}
object MediaRecorder { object AudioSource { const val MIC = 1 } }
object AudioFormat {
    const val ENCODING_PCM_16BIT = 2
    const val CHANNEL_IN_MONO = 16
    class Builder {
        fun setSampleRate(n: Int) = this
        fun setEncoding(n: Int) = this
        fun setChannelMask(n: Int) = this
        fun build() = AudioFormat
    }
}
class AudioRecord {
    companion object {
        const val RECORDSTATE_RECORDING = 3
        const val READ_BLOCKING = 0
        const val READ_NON_BLOCKING = 1
        @Volatile @JvmField var wake = false
        @Volatile @JvmField var started = false
        @Volatile @JvmField var opens = 0
        @Volatile @JvmField var starts = 0
        @Volatile @JvmField var releases = 0
        @JvmField var empty = false
        @JvmField var zero = false
        @JvmField var drains = 0
        @JvmField var registered = false
        @JvmField var atStart = Runnable {}
        @Volatile @JvmField var reads = 0
        @JvmField var duringBuild = Runnable {}
        @JvmField var beforeRead = Runnable {}
        @JvmField val stop = CountDownLatch(1)
        @JvmField var nextBlock = false
    }
    val audioSessionId = 42
    val recordingState get() = if (started) RECORDSTATE_RECORDING else 0
    fun startRecording() { starts++; started = true; atStart.run() }
    fun stop() { started = false; stop.countDown() }
    fun release() { stop(); releases++ }
    fun read(pcm: ByteArray, offset: Int, length: Int, mode: Int): Int {
        beforeRead.run()
        if (!started) return -1
        if (mode == READ_NON_BLOCKING && (!registered || drains++ == 0)) return 0
        if (empty) return -1
        if (zero) { Thread.sleep(10); return length }
        if (++reads == 1) { pcm[offset] = 1; return length }
        check(stop.await(4, TimeUnit.SECONDS))
        if (started && nextBlock) {
            nextBlock = false
            pcm[offset] = 1
            return length
        }
        return -1
    }
    class Builder {
        fun setAudioSource(source: Int) = apply { check(source == MediaRecorder.AudioSource.MIC) }
        fun setAudioFormat(format: AudioFormat) = this
        fun setBufferSizeInBytes(size: Int) = this
        fun build(): AudioRecord { opens++; duringBuild.run(); return AudioRecord() }
    }
}
