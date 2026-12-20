// SPDX-License-Identifier: Apache-2.0
package android.media

object AudioFormat { const val CHANNEL_IN_MONO=16; const val ENCODING_PCM_16BIT=2 }
class MediaRecorder {
    object AudioSource {
        const val VOICE_CALL=4
        const val VOICE_DOWNLINK=3
        const val VOICE_UPLINK=2
        const val VOICE_RECOGNITION=6
        const val VOICE_COMMUNICATION=7
    }
}
data class AudioRecordingConfiguration(val clientAudioSessionId: Int, val uid: Int, val clientPackageName: String,
                                       val clientAudioSource: Int,val isClientSilenced: Boolean=false)
class AudioManager {
    companion object {
        const val MODE_IN_CALL=2
        const val MODE_IN_COMMUNICATION=3
        const val MODE_CALL_REDIRECT=5
        const val MODE_COMMUNICATION_REDIRECT=6
    }
    var mode=0
    var players=listOf<Int>()
    fun interface OnModeChangedListener { fun onModeChanged(value: Int) }
    abstract class AudioRecordingCallback { abstract fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) }
    lateinit var recordings: AudioRecordingCallback
    lateinit var modes: OnModeChangedListener
    var activeRecordingConfigurations=listOf<AudioRecordingConfiguration>()
    fun registerAudioRecordingCallback(c: AudioRecordingCallback,h: android.os.Handler) { recordings=c }
    fun addOnModeChangedListener(executor: Any,c: OnModeChangedListener) { modes=c }
    fun removeOnModeChangedListener(c: OnModeChangedListener) {}
    fun unregisterAudioRecordingCallback(c: AudioRecordingCallback) {}
}
class AudioRecord(val source: Int, rate: Int=0, channel: Int=0, encoding: Int=0, capacity: Int=0) {
    companion object {
        const val STATE_INITIALIZED=1
        const val RECORDSTATE_RECORDING=3
        const val READ_NON_BLOCKING=1
        var failures=setOf<Int>()
        var reads=0
        var open=0
    }
    val state=if(source in failures) 0 else 1
    val recordingState=3
    val audioSessionId=100+source
    val activeRecordingConfiguration: AudioRecordingConfiguration?=null
    init { open++ }
    fun read(pcm:ShortArray,start:Int,length:Int,flag:Int):Int {
        reads++
        pcm.fill((source*100).toShort(),start,start+length)
        return length
    }
    fun startRecording() {}
    fun stop() {}
    fun release() { open-- }
}
