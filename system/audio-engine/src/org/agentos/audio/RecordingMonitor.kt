// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue

internal data class CaptureClient(val session: Int, val uid: Int, val pkg: String, val source: Int, val silent: Boolean) {
    fun json() = JSONObject().put("uid",uid).put("package",pkg).put("source",source).put("silenced",silent)
    val voice get() = source == MediaRecorder.AudioSource.VOICE_COMMUNICATION
    val live get() = voice && pkg == "org.agentos.agent"
}

/** Callbacks never touch disk or codecs. The recording thread consumes immutable snapshots. */
internal class RecordingMonitor(private val service: RecordingService) : AutoCloseable {
    val audio = service.getSystemService(AudioManager::class.java)
    val power = service.getSystemService(PowerManager::class.java)
    @Volatile var mode = audio.mode
        private set
    @Volatile var configs = emptyList<CaptureClient>()
        private set
    private val changes = ConcurrentLinkedQueue<Pair<String,Array<out Pair<String,Any>>>>()
    private fun post(type: String, vararg fields: Pair<String,Any>) { changes.add(type to fields) }
    private val callback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) = accept(configs)
    }
    private val modes = AudioManager.OnModeChangedListener {
        if (mode != it) { mode = it; post("mode","mode" to it) }
    }
    @Synchronized private fun accept(list: List<AudioRecordingConfiguration>) {
        val next = list.map {
            val uid = runCatching { PlatformCallCapture.clientUid(it) }.getOrDefault(-1)
            val pkg = runCatching {
                it.javaClass.getMethod("getClientPackageName").invoke(it) as? String
            }.getOrNull()?.takeIf { name -> name.isNotEmpty() }
                ?: runCatching { service.packageManager.getPackagesForUid(uid)?.singleOrNull() }.getOrNull().orEmpty()
            CaptureClient(it.clientAudioSessionId,uid,pkg,it.clientAudioSource,it.isClientSilenced)
        }
        fun clients(rows: List<CaptureClient>) = rows.filter { it.uid != Process.myUid() }
            .associateBy { it.session to it.uid }
        val before = clients(configs)
        val after = clients(next)
        for ((id,c) in before) if (id !in after) post("clientLeft","client" to c.json())
        for ((id,c) in after) if (id !in before) post("clientJoined","client" to c.json())
        configs = next
    }

    fun start() {
        audio.registerAudioRecordingCallback(callback, Handler(Looper.getMainLooper()))
        audio.addOnModeChangedListener(service.mainExecutor,modes)
        accept(audio.activeRecordingConfigurations)
        post("mode","mode" to mode)
    }
    private var battery: RecordingService.Battery? = null
    private var thermal = -1
    private var idle: Boolean? = null
    private var saver: Boolean? = null
    private var checked = -1000L
    fun drain(log: RecordingEvents, now: Long) {
        while (true) {
            val (type,fields) = changes.poll() ?: break
            log.append(type,*fields)
        }
        if (now-checked < 1000) return
        checked = now
        val current = service.battery
        if (battery != current) {
            battery = current
            log.append("battery","percent" to current.percent,"charging" to current.charging)
        }
        val t = power.currentThermalStatus
        if (thermal != t) { thermal=t; log.append("thermal","status" to t) }
        val d = power.isDeviceIdleMode
        if (idle != d) { idle=d; log.append("doze","enabled" to d) }
        val p = power.isPowerSaveMode
        if (saver != p) { saver=p; log.append("powerSave","enabled" to p) }
    }
    fun others(own: Set<Int>) = configs.filter { it.session !in own }
    fun context(own: Set<Int>): String {
        val clients = others(own)
        return RecordingState.context(mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_CALL_REDIRECT,
            mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_COMMUNICATION_REDIRECT,
            clients.any { it.live }, clients.any { it.voice })
    }
    override fun close() {
        runCatching { audio.unregisterAudioRecordingCallback(callback) }
        runCatching { audio.removeOnModeChangedListener(modes) }
    }
}
