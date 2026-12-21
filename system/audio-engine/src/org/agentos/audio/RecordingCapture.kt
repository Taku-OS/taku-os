// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject

/** Process-scoped opt-in; no boot receiver, sticky restart, or persisted enabled bit. */
internal object RecordingCapture {
    @Volatile private var metrics: RecordingMetrics? = null
    fun diagnostics() = metrics?.snapshot()
    @Volatile private var asr: RecordingAsr? = null
    private val session = RecordingSession()
    @Volatile private var current = RecordingState("off")
    @Volatile private var silenced = false
    @Volatile private var clients = org.json.JSONArray()
    @Volatile private var rms = 0
    @Volatile private var peak = 0
    fun level(value: Int, high: Int) { rms=value; peak=high }
    private val commands = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile private var wakeWorker: (() -> Unit)? = null
    fun attachWake(callback: (() -> Unit)?) { wakeWorker = callback }
    private fun wakeWorker() { wakeWorker?.invoke() }
    @Volatile private var config = RecordingConfig()
    @Volatile private var tearingDown = false

    @Volatile private var gate: RecordingConfigGate? = null
    fun configure(next: RecordingConfig) { config = next }
    fun settings(): RecordingConfig = config
    fun status(): JSONObject {
        val state = session.snapshot()
        val settings = config
        val now = current
        val info = gate?.state ?: RecordingConfigGate.State(if (state.enabled) "connecting" else "off")
        return info.addTo(JSONObject()).put("enabled", state.enabled).put("recording", state.enabled && !state.manuallyPaused && now.route!="none")
            .put("source",now.source).put("route",now.route).put("context",now.context)
            .put("rms",rms).put("peak",peak).put("silenced",silenced).put("clients",clients)
            .put("reason", now.reason.ifEmpty { null } ?: JSONObject.NULL).put("manuallyPaused", state.manuallyPaused)
            .put("lastStopReason", state.lastStopReason ?: JSONObject.NULL)
            .put("segmentSeconds", settings.segmentSeconds).put("maxBytes", settings.maxBytes)
            .put("vad", settings.vad).put("autoTranscribe", settings.autoTranscribe)
            .put("asrModel",settings.asrModel).put("speechOnly",settings.speechOnly)
            .put("asr",asr?.status() ?: JSONObject.NULL)
            .put("diagnostics",settings.diagnostics).put("discardOnStop",settings.discardOnStop)
            .put("finishing",!state.enabled && tearingDown)
    }
    @Synchronized fun start(context: Context) {
        if (!RecordingArchive.unlocked(context)) throw AudioFailure("UNLOCK_REQUIRED", "Unlock the device first")
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(RecordingService.CHANNEL, "Taku recording", NotificationManager.IMPORTANCE_LOW))
        if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(RecordingService.CHANNEL).importance == NotificationManager.IMPORTANCE_NONE)
            throw AudioFailure("NOTIFICATION_REQUIRED", "Enable recording notifications first")
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw AudioFailure("PERMISSION_DENIED", "Allow microphone access first")
        if (session.snapshot().enabled) return
        if (tearingDown) throw AudioFailure("RESOURCE_BUSY", "Wait for the prior recording to finish")
        manager.cancel(RecordingService.ID + 1)
        commands.clear()
        metrics=null
        current = RecordingState("starting")
        tearingDown = true
        val token = session.start().generation
        try {
            context.startForegroundService(Intent(context, RecordingService::class.java).putExtra("generation", token))
        } catch (error: Exception) {
            fail("START_FAILED")
            tearingDown = false
            throw error
        }
    }

    @Synchronized fun command(action: String) {
        val before=session.snapshot()
        if (!before.enabled) return
        when (action) {
            "pause" -> if (!before.manuallyPaused) { session.pause(); commands.add("paused") }
            "resume" -> if (before.manuallyPaused) { session.resume(); commands.add("resumed") }
            "stop" -> session.stop()
        }
        wakeWorker()
    }

    fun fail(code: String) {
        session.stop(code)
        if (current.source=="starting") current=RecordingState("off")
        wakeWorker()
    }

    fun serviceEnded() { asr=null; gate = null; tearingDown = false }
    fun isCurrent(token: Long) = session.snapshot().let { it.enabled && it.generation == token }

    fun run(service: RecordingService, token: Long, policy: RecordingConfigGate, update: () -> Unit) {
        val log=RecordingAccess.events(service)
        val index=RecordingAccess.index(service)
        val notifications=service.getSystemService(NotificationManager::class.java)
        val monitor=RecordingMonitor(service)
        val wake=monitor.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"taku:recording").apply { setReferenceCounted(false) }
        val inputs=RecordingInputs(service,monitor,log)
        val timeline=RecordingTimeline(service,index,log) { next ->
            current=next
            level(0,0)
            update()
        }
        metrics=timeline.metrics
        asr=timeline.asr
        fun drainCommands() {
            while (true) {
                val action=commands.poll() ?: break
                log.append(action,"reason" to "USER")
                if (action=="paused") {
                    inputs.close()
                    timeline.change(RecordingState.select(true,true,"",null))
                }
            }
        }

        var checked=-1000L
        var retryAt=0L
        try {
            gate=policy
            log.append("started")
            monitor.start()
            while (isCurrent(token)) {
                val now=android.os.SystemClock.elapsedRealtime()
                if (now-checked>=1000) {
                    checked=now
                    if (!notifications.areNotificationsEnabled() || notifications.getNotificationChannel(RecordingService.CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) {
                        fail("NOTIFICATION_REQUIRED"); break
                    }
                }
                monitor.drain(log,now)
                timeline.asr.report(log)
                policy.drain(log)
                drainCommands()
                val paused=session.snapshot().manuallyPaused
                val allowed = !policy.state.blocked
                if (paused || !allowed) {
                    inputs.close()
                    clients=inputs.clients()
                    silenced=false
                    timeline.change(RecordingState.select(paused,allowed,"",null))
                    if (wake.isHeld) wake.release()
                    Thread.sleep(200)
                    continue
                }
                if (now<retryAt) { Thread.sleep(50); continue }
                if (!wake.isHeld) wake.acquire(60000)
                try {
                    val frame=inputs.read()
                    if (frame != null) clients=inputs.clients()
                    silenced=inputs.silenced
                    if (frame==null) { Thread.sleep(8); continue }
                    if (!session.current(token) || policy.state.blocked || commands.isNotEmpty()) continue
                    timeline.write(frame)
                    if (frame.pcm==null) Thread.sleep(32)
                } catch (_: Exception) {
                    inputs.close()
                    log.append("error","reason" to "CAPTURE_OR_STORAGE")
                    runCatching { timeline.seal() }
                    timeline.change(RecordingState("gap",reason="CAPTURE_OR_STORAGE"))
                    retryAt=android.os.SystemClock.elapsedRealtime()+1000
                }
            }
        } catch (_: Exception) {
            fail("CAPTURE_FAILED")
        } finally {
            runCatching { inputs.close() }
            monitor.close()
            runCatching { drainCommands(); policy.drain(log) }
            runCatching { timeline.finish(session.snapshot().lastStopReason ?: "USER") }
                .onFailure { fail("STORAGE_UNAVAILABLE") }
            session.stop()
            current=RecordingState("off")
            level(0,0)
            clients=org.json.JSONArray()
            silenced=false
            if (wake.isHeld) wake.release()
            update()
        }
    }
}

/** Non-exported Android microphone FGS; only the unlocked confirmation screen starts it. */
class RecordingService : Service() {
    companion object { const val CHANNEL = "taku-recording"; internal const val ID = 31411 }
    fun mediaPlaying() = getSystemService(android.media.AudioManager::class.java).isMusicActive
    private val policy = RecordingConfigGate()
    private lateinit var config: EngineConfig
    private var started = false
    @Volatile private var destroyed = false
    private var workerFinished = false
    internal data class Battery(val percent: Int = 0, val charging: Boolean = false)
    @Volatile internal var battery = Battery()
        private set
    private lateinit var eventWake: PowerManager.WakeLock
    private val powerEvents = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) updateBattery(intent)
            if (started) eventWake.acquire(2000)
        }
    }
    private fun updateBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (scale > 0 && level >= 0) level * 100 / scale else 0
        battery = Battery(percent, intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        eventWake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "taku:recording-events").apply { setReferenceCounted(false) }
        registerReceiver(powerEvents, IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }, RECEIVER_NOT_EXPORTED)?.takeIf { it.action == Intent.ACTION_BATTERY_CHANGED }?.let(::updateBattery)
        RecordingCapture.attachWake { if (!destroyed) eventWake.acquire(2000) }
        config = EngineConfig({ value ->
            if (!destroyed) {
                val blocked = policy.state.blocked
                policy.snapshot(value.getBoolean("enabled"),value.getBoolean("audioEnabled"))
                if (blocked != policy.state.blocked) eventWake.acquire(2000)
            }
        }, { reason ->
            if (!destroyed) policy.unavailable(reason,android.os.SystemClock.elapsedRealtime())
        })
        config.start()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != null) {
            if (!started) { if (!RecordingCapture.status().optBoolean("enabled")) stopSelf(); return START_NOT_STICKY }
            if (started && (action != "resume" || RecordingArchive.unlocked(this))) { eventWake.acquire(2000); RecordingCapture.command(action); update() }
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        val token = intent?.getLongExtra("generation", -1L) ?: -1L
        // Fulfil the FGS start contract even if the original consent was cancelled in transit.
        // Promotion alone never starts the microphone; validate consent again afterwards.
        try {
            startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (_: Exception) { RecordingCapture.fail("START_FAILED"); stopSelf(); return START_NOT_STICKY }
        if (!RecordingCapture.isCurrent(token) || !RecordingArchive.unlocked(this)) {
            RecordingCapture.fail("START_CANCELLED"); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
        }
        started = true
        update()
        Thread({
            try { RecordingCapture.run(this, token, policy, ::update) }
            catch (_: Exception) { RecordingCapture.fail("CAPTURE_FAILED") }
            finally {
                RecordingCapture.command("stop")
                mainExecutor.execute {
                    workerFinished = true
                    if (destroyed) RecordingCapture.serviceEnded() else stopSelf()
                }
            }
        }, "taku-recording").start()
        return START_NOT_STICKY
    }
    private fun action(name: String) = PendingIntent.getService(this, name.hashCode(),
        Intent(this, RecordingService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun notification(): Notification {
        val status = RecordingCapture.status()
        val paused = status.optBoolean("manuallyPaused")
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Taku 录音")
            .setContentText(when(status.optString("source")) {
                "ambient" -> "正在录制环境声音"
                "call" -> "正在录制通话 · 点按查看音源"
                "gap" -> if (status.optBoolean("configBlocked")) "系统语音已关闭 · 等待重新开启" else "录音中断 · 正在自动恢复"
                "paused" -> "录音已暂停"
                else -> "正在准备录音"
            })
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, RecordingVisualiserActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, if (paused) "继续" else "暂停", action(if (paused) "resume" else "pause")).setAuthenticationRequired(paused).build())
            .addAction(Notification.Action.Builder(null, "停止", action("stop")).build()).build()
    }
    private fun update() { if (!destroyed) getSystemService(NotificationManager::class.java).notify(ID, notification()) }
    override fun onDestroy() {
        destroyed = true
        RecordingCapture.attachWake(null)
        if (RecordingCapture.status().optBoolean("enabled")) RecordingCapture.fail("SERVICE_STOPPED")
        config.close()
        unregisterReceiver(powerEvents)
        if (eventWake.isHeld) eventWake.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        val status = RecordingCapture.status()
        if (!status.isNull("lastStopReason")) {
            val reason = status.getString("lastStopReason")
            runCatching {
                getSystemService(NotificationManager::class.java).notify(ID + 1,
                    Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                        .setContentTitle("Taku recording stopped").setContentText(reason)
                        .setVisibility(Notification.VISIBILITY_PUBLIC).setAutoCancel(true)
                        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, RecordingVisualiserActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build())
            }
        }
        if (!started || workerFinished) RecordingCapture.serviceEnded()
        super.onDestroy()
    }
}
