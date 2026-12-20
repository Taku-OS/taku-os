// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder.AudioSource
import android.os.Process
import android.os.SystemClock
import org.json.JSONArray

/** One worker owns all reads and all route changes. Never write to either leg of a call. */
internal class RecordingInputs(private val service: RecordingService, private val monitor: RecordingMonitor,
                               private val log: RecordingEvents) : AutoCloseable {
    companion object {
        @Volatile var ambientSession = 0
            private set
    }
    private inner class Input(val name: String, val record: AudioRecord, val policy: PlatformCallCapture?) {
        val session = record.audioSessionId
        val pcm = ShortArray(512)
        var filled = 0
        var last = SystemClock.elapsedRealtime()
        var silent = false
        var silentAt = 0L
        var checked = 0L
        var zeroFrames = 0
        fun poll(now: Long) {
            val config = monitor.configs.firstOrNull { it.session == session }
            if (config != null || now-checked >= 250) {
                checked = now
                val muted = config?.silent ?: runCatching { record.activeRecordingConfiguration?.isClientSilenced }.getOrNull() ?: false
                if (muted != silent) {
                    silent = muted
                    silentAt = now
                    filled = 0
                    log.append(if (silent) "silenced" else "unsilenced","route" to name)
                }
            }
            if (filled == pcm.size) return
            val n = record.read(pcm,filled,pcm.size-filled,AudioRecord.READ_NON_BLOCKING)
            check(n >= 0)
            if (n > 0) {
                last = now
                if (!silent) filled += n
            }
            check(silent || now-last < 1600)
        }
        fun signal() {
            if (pcm.all { it.toInt()==0 }) {
                if (++zeroFrames==32) log.append("error","reason" to "ZERO_INPUT","route" to name)
            } else {
                if (zeroFrames>=32) log.append("signalRestored","route" to name)
                zeroFrames=0
            }
        }
        fun ready() = !silent && filled == pcm.size
        fun release() {
            if (name=="mic") ambientSession=0
            if (policy != null) {
                runCatching { policy?.close() }.onFailure { log.append("error","reason" to "COPY_RELEASE_FAILED") }
            } else {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }
    }

    private var mic: Input? = null
    private var call: Input? = null
    private var context = ""
    private var target = -1
    private var nextMic = 0L
    private var nextCall = 0L
    private var direction = 0
    private var waitSince = 0L
    private var waitingFor = ""
    private var previousError = ""
    private var unavailable = "NO_INPUT"
    private fun error(reason: String) {
        unavailable = reason
        if (previousError != reason) log.append("error","reason" to reason)
        previousError = reason
    }
    private fun open(name: String, policy: PlatformCallCapture? = null, factory: () -> AudioRecord): Input? {
        var record: AudioRecord? = null
        try {
            record = factory()
            check(record.state == AudioRecord.STATE_INITIALIZED)
            if (name=="mic") ambientSession=record.audioSessionId
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            return Input(name,record,policy)
        } catch (_: Exception) {
            if (name=="mic") ambientSession=0
            if (policy == null) runCatching { record?.release() } else runCatching { policy.close() }
            error("OPEN_"+name.uppercase(java.util.Locale.ROOT))
            return null
        }
    }
    private fun own() = listOfNotNull(mic?.session,call?.session).toSet()
    fun clients() = JSONArray(monitor.others(own()).map { it.json() })
    val silenced get() = mic?.silent == true || call?.silent == true
    private fun releaseCall() {
        call?.release()
        call = null
        target = -1
    }
    private fun route(now: Long) {
        val next = monitor.context(own())
        if (next != context) {
            releaseCall()
            direction = 0
            nextCall = 0
            context = next
            mic?.filled=0
            previousError = ""
        }
        if (mic == null && now >= nextMic) {
            nextMic = now + 1500
            mic = open("mic") {
                AudioRecord(AudioSource.VOICE_RECOGNITION,16000,AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,64000)
            }
        }
        if (context == "ambient" || now < nextCall) return
        nextCall = now + 1000
        if (context == "cellular") {
            val active = call
            if (active != null) {
                if (active.zeroFrames < 96 && (!active.silent || now-active.silentAt < 1000)) return
                releaseCall()
            }
            val options = listOf("voiceCall" to AudioSource.VOICE_CALL, "downlink" to AudioSource.VOICE_DOWNLINK,
                "uplink" to AudioSource.VOICE_UPLINK)
            for (i in options.indices) {
                val (name,source) = options[direction++ % options.size]
                call = open(name) { PlatformCallCapture.telephony(source) }
                if (call != null) break
            }
            return
        }
        val players = runCatching { PlatformCallCapture.playingUids(monitor.audio) }.getOrDefault(emptyList())
        val voices = monitor.others(own()).filter { it.voice }.map { it.uid }.distinct()
        val uid = players.filter { it != Process.myUid() && (voices.isEmpty() || it in voices) }.singleOrNull()
        if (uid != target) releaseCall()
        if (uid == null) { error("NO_UNIQUE_PLAYBACK"); return }
        if (call != null) return
        if (service.checkSelfPermission(PlatformCallCapture.COPY_PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            error("COPY_PERMISSION"); return
        }
        val copy = PlatformCallCapture(service,uid,false)
        call = open("playback",copy) { copy.playbackCopy() }
        if (call != null) target = uid
    }

    data class Frame(val state: RecordingState, val pcm: ShortArray?, val remotePeak: Int = 0, val localPeak: Int = 0)
    fun read(): Frame? {
        val now = SystemClock.elapsedRealtime()
        route(now)
        for (input in listOfNotNull(mic,call)) {
            try { input.poll(now) }
            catch (_: Exception) {
                if (input === mic) { input.release(); mic=null; nextMic=now+500 }
                else { releaseCall(); nextCall=now+500 }
                error("READ_"+input.name.uppercase(java.util.Locale.ROOT))
            }
        }
        val a = mic?.takeUnless { it.silent }
        val b = call?.takeUnless { it.silent }
        if (a == null && b == null) {
            return Frame(RecordingState.select(false,true,context,null,if (silenced) "ANDROID_SILENCED" else unavailable),null)
        }
        if (a?.ready() != true && b?.ready() != true) return null
        if (a != null && b != null && (!a.ready() || !b.ready())) {
            val missing = if (a.ready()) b.name else a.name
            if (waitingFor != missing) { waitingFor=missing; waitSince=now }
            if (now-waitSince < 80) return null
        } else waitingFor=""
        val local = a?.takeIf { it.ready() }
        val remote = b?.takeIf { it.ready() }
        // A HAL may return digital zeros for an accepted VOICE_CALL request. Preserve
        // local sound instead of discarding it, without changing route on each quiet frame.
        local?.signal()
        remote?.signal()
        val mix = remote != null && local != null && remote.name != "uplink"
        val name = when {
            mix -> "mic+" + remote.name
            remote != null -> remote.name
            else -> "mic"
        }
        val pcm = when {
            mix && remote.name=="voiceCall" -> if (remote.zeroFrames==0) remote.pcm else local.pcm
            mix -> ShortArray(512) { ((local.pcm[it].toInt()+remote.pcm[it])/2).toShort() }
            remote != null -> remote.pcm
            else -> local!!.pcm
        }
        local?.filled=0
        remote?.filled=0
        return Frame(RecordingState.select(false,true,context,name),pcm,
            remote?.pcm?.maxOf { kotlin.math.abs(it.toInt()) } ?: 0,
            local?.pcm?.maxOf { kotlin.math.abs(it.toInt()) } ?: 0)
    }
    override fun close() {
        mic?.release()
        mic = null
        releaseCall()
        context = ""
        nextMic = 0
        waitingFor=""
    }
}
