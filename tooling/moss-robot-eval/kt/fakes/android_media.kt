// SPDX-License-Identifier: Apache-2.0
// Eval-harness fakes for LiveAudioIo. The microphone plays a programmatic PCM stream (synthesised speech
// between stretches of low noise) at real-time pace; the speaker consumes the model's PCM at real-time
// pace and only archives it. No real audio device is ever opened.
package android.media

import android.os.Handler
import java.util.concurrent.Executor

data class AudioDeviceInfo(val id: Int, val type: Int) {
  companion object {
    const val TYPE_BUILTIN_EARPIECE=1; const val TYPE_BUILTIN_SPEAKER=2
    const val TYPE_WIRED_HEADSET=3; const val TYPE_WIRED_HEADPHONES=4
    const val TYPE_BLUETOOTH_SCO=7; const val TYPE_USB_DEVICE=11
    const val TYPE_USB_HEADSET=22; const val TYPE_HEARING_AID=23
    const val TYPE_BLE_HEADSET=26; const val TYPE_BLE_SPEAKER=27
  }
}
open class AudioDeviceCallback {
  open fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {}
  open fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {}
}
class AudioManager {
  companion object {
    const val AUDIOFOCUS_GAIN_TRANSIENT=2; const val AUDIOFOCUS_REQUEST_GRANTED=1
    const val MODE_NORMAL=0; const val MODE_IN_CALL=2; const val MODE_IN_COMMUNICATION=3
  }
  fun interface OnCommunicationDeviceChangedListener { fun onCommunicationDeviceChanged(device: AudioDeviceInfo?) }
  var mode=MODE_NORMAL
  var communicationDevice: AudioDeviceInfo?=null
  val availableCommunicationDevices=listOf(AudioDeviceInfo(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), AudioDeviceInfo(1, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
  fun setCommunicationDevice(device: AudioDeviceInfo): Boolean { communicationDevice=device; return true }
  fun clearCommunicationDevice() { communicationDevice=null }
  fun requestAudioFocus(request: AudioFocusRequest)=AUDIOFOCUS_REQUEST_GRANTED
  fun abandonAudioFocusRequest(request: AudioFocusRequest)=1
  fun addOnCommunicationDeviceChangedListener(executor: Executor, value: OnCommunicationDeviceChangedListener) {}
  fun removeOnCommunicationDeviceChangedListener(value: OnCommunicationDeviceChangedListener) {}
  fun registerAudioDeviceCallback(value: AudioDeviceCallback, handler: Handler) {}
  fun unregisterAudioDeviceCallback(value: AudioDeviceCallback) {}
}
class AudioAttributes {
  companion object { const val USAGE_VOICE_COMMUNICATION=2; const val CONTENT_TYPE_SPEECH=1 }
  class Builder { fun setUsage(v:Int)=this; fun setContentType(v:Int)=this; fun build()=AudioAttributes() }
}
class AudioFocusRequest {
  class Builder(v:Int) { fun setAudioAttributes(v:AudioAttributes)=this; fun setOnAudioFocusChangeListener(v:(Int)->Unit)=this; fun build()=AudioFocusRequest() }
}
class AudioFormat(val rate: Int = 16000) {
  companion object { const val CHANNEL_IN_MONO=16; const val CHANNEL_OUT_MONO=4; const val ENCODING_PCM_16BIT=2 }
  class Builder { private var r=16000; fun setSampleRate(v:Int)=apply { r=v }; fun setChannelMask(v:Int)=this; fun setEncoding(v:Int)=this; fun build()=AudioFormat(r) }
}
object MediaRecorder { object AudioSource { const val VOICE_COMMUNICATION=7 } }
class AudioRecordingConfiguration { val isClientSilenced=false }

/** The programmatic microphone: 16 kHz mono PCM16, queued utterances, otherwise quiet noise. */
object FakeMic {
  private val queue = java.util.concurrent.LinkedBlockingDeque<Pair<String, ByteArray>>()
  @Volatile var onUtterance: (String, String) -> Unit = { _, _ -> }
  private var current: ByteArray? = null; private var currentId = ""; private var pos = 0
  private val rnd = java.util.Random(7)
  fun say(id: String, pcm: ByteArray) { queue.add(id to pcm) }
  @Synchronized fun fill(b: ByteArray, o: Int, n: Int) {
    var i = 0
    while(i < n) {
      val cur = current
      if(cur == null) {
        val next = queue.poll()
        if(next != null) { current = next.second; currentId = next.first; pos = 0; onUtterance("start", currentId); continue }
        // Quiet room noise, well under the engine's speech gate.
        val s = (rnd.nextGaussian() * 25).toInt().coerceIn(-32768, 32767)
        b[o+i] = (s and 255).toByte(); if(i+1 < n) b[o+i+1] = (s shr 8).toByte(); i += 2; continue
      }
      val take = minOf(n - i, cur.size - pos)
      System.arraycopy(cur, pos, b, o+i, take); pos += take; i += take
      if(pos >= cur.size) { current = null; onUtterance("end", currentId) }
    }
  }
}
class AudioRecord(source:Int,val rate:Int,channel:Int,encoding:Int,size:Int) {
  companion object { const val RECORDSTATE_RECORDING=3; const val STATE_INITIALIZED=1; const val READ_NON_BLOCKING=1; fun getMinBufferSize(a:Int,b:Int,c:Int)=6400 }
  val state=STATE_INITIALIZED; val audioSessionId=1; val bufferSizeInFrames=3200
  var recordingState=0
  val activeRecordingConfiguration=AudioRecordingConfiguration()
  private var startNs=0L; private var consumed=0L
  fun startRecording() { recordingState=RECORDSTATE_RECORDING; startNs=System.nanoTime(); consumed=0 }
  fun stop() { recordingState=0 }; fun release() {}
  fun read(b:ByteArray,o:Int,n:Int,mode:Int): Int {
    if(recordingState != RECORDSTATE_RECORDING) return 0
    val due = (System.nanoTime() - startNs) * rate / 1_000_000_000L * 2
    var avail = (due - consumed).toInt()
    // A real recorder buffer overflows after a long gap; keep at most one buffer.
    if(avail > bufferSizeInFrames * 2) { consumed = due - bufferSizeInFrames * 2; avail = bufferSizeInFrames * 2 }
    val count = minOf(n, avail) and 1.inv()
    if(count <= 0) return 0
    FakeMic.fill(b, o, count); consumed += count
    return count
  }
}

/** The programmatic speaker: archives what the model says; the play head advances in real time. */
object FakeSpeaker { @Volatile var sink: (ByteArray, Int, Int, Int) -> Unit = { _, _, _, _ -> } }
class AudioTrack(private val rate: Int = 48000) {
  companion object { const val STATE_INITIALIZED=1; const val PLAYSTATE_PLAYING=3; const val WRITE_NON_BLOCKING=1; fun getMinBufferSize(a:Int,b:Int,c:Int)=6400 }
  val state=STATE_INITIALIZED; val bufferSizeInFrames = rate / 5
  var playState=0
  private var written=0L; private var head=0L; private var lastNs=0L
  @Synchronized private fun advance() {
    val now = System.nanoTime()
    if(playState == PLAYSTATE_PLAYING && lastNs != 0L) head = minOf(written, head + (now - lastNs) * rate / 1_000_000_000L)
    lastNs = now
  }
  val playbackHeadPosition: Int get() { advance(); return head.toInt() }
  @Synchronized fun play() { advance(); playState=PLAYSTATE_PLAYING; lastNs=System.nanoTime() }
  @Synchronized fun pause() { advance(); playState=2 }
  /** As Android's: flush discards what was not played yet and resets the playback head to zero. */
  @Synchronized fun flush() { advance(); written = 0; head = 0; lastNs = System.nanoTime() }
  @Synchronized fun stop() { advance(); playState = 1; written = 0; head = 0 }
  fun release() {}
  @Synchronized fun write(b:ByteArray,o:Int,n:Int,mode:Int): Int {
    advance()
    val room = ((bufferSizeInFrames - (written - head)) * 2).toInt().coerceAtLeast(0)
    val count = minOf(room, n) and 1.inv()
    if(count > 0) { FakeSpeaker.sink(b, o, count, rate); written += count / 2 }
    return count
  }
  class Builder { private var r=48000; fun setAudioAttributes(v:AudioAttributes)=this; fun setAudioFormat(v:AudioFormat)=apply { r=v.rate }; fun setBufferSizeInBytes(v:Int)=this; fun setTransferMode(v:Int)=this; fun setPerformanceMode(v:Int)=this; fun build()=AudioTrack(r) }
}
