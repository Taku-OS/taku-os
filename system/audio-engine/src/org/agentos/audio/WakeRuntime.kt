// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import org.json.JSONObject

/**
 * Stop and Pause, kept in device-protected storage with the boot they were made in, and the last wake
 * setting the engine saw (so `ENSURE_WAKE` can decide before the settings subscription answers).
 * Created once per process; creating it reads the exit history for a force stop ([WakeForceStop]).
 */
internal class WakeStore private constructor(private val context: Context) {
    private val prefs = context.createDeviceProtectedStorageContext().getSharedPreferences("wake", Context.MODE_PRIVATE)

    val boot: Int get() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    val stopped: Boolean get() = WakeBootMarks.active(prefs.getInt(STOPPED, WakeBootMarks.NONE), boot)
    val paused: Boolean get() = WakeBootMarks.active(prefs.getInt(PAUSED, WakeBootMarks.NONE), boot)
    /** Last seen `wake.enabled`, `wake.allowWhenLocked` and whether voice features were on. */
    val enabled: Boolean get() = prefs.getBoolean("enabled", false)
    val allowWhenLocked: Boolean get() = prefs.getBoolean("allowWhenLocked", true)
    val voiceEnabled: Boolean get() = prefs.getBoolean("voiceEnabled", true)

    @Synchronized fun stop() { prefs.edit().putInt(STOPPED, boot).remove(PAUSED).commit() }
    @Synchronized fun pause() { prefs.edit().putInt(PAUSED, boot).commit() }
    @Synchronized fun resume() { prefs.edit().remove(PAUSED).commit() }
    /** Turning listening on again ends a Stop and a Pause. */
    @Synchronized fun enable() { prefs.edit().remove(STOPPED).remove(PAUSED).commit() }

    /** A hint for the next `ENSURE_WAKE` only (the broker holds the setting), so it is written asynchronously. */
    @Synchronized fun seen(enabled: Boolean, allowWhenLocked: Boolean, voiceEnabled: Boolean) {
        if (enabled == this.enabled && allowWhenLocked == this.allowWhenLocked && voiceEnabled == this.voiceEnabled) return
        prefs.edit().putBoolean("enabled", enabled).putBoolean("allowWhenLocked", allowWhenLocked).putBoolean("voiceEnabled", voiceEnabled).apply()
    }

    private fun detectForceStop() {
        runCatching {
            val exits = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 8)
                .map { WakeForceStop.Exit(it.reason, it.timestamp) }
            val bootWall = System.currentTimeMillis() - SystemClock.elapsedRealtime()
            val stop = WakeForceStop.newest(exits, bootWall, prefs.getLong(EXIT_SEEN, 0L)) ?: return
            prefs.edit().putLong(EXIT_SEEN, stop).putInt(STOPPED, boot).remove(PAUSED).commit()
            Log.i("AudioWake", "force stop in this boot: listening stays off until turned on again or reboot")
        }.onFailure { Log.w("AudioWake", "exit history unavailable ${it.javaClass.simpleName}") }
    }

    companion object {
        private const val STOPPED = "stoppedBoot"
        private const val PAUSED = "pausedBoot"
        private const val EXIT_SEEN = "exitSeen"
        @Volatile private var instance: WakeStore? = null
        fun get(context: Context): WakeStore = instance ?: synchronized(this) {
            instance ?: WakeStore(context.applicationContext).also { it.detectForceStop(); instance = it }
        }
    }
}

/**
 * The armed listener of [AudioEngineService]: all decisions and platform callbacks run on its own
 * `audio-wake` thread, never on the engine's main looper. It yields the microphone during calls,
 * while another app records, while any engine session runs, and while locked when that is not
 * allowed, and resumes afterwards. Everything is event driven (mode, recording, keyguard and session
 * changes); nothing polls, and the model files are checked once per arming.
 */
internal class WakeController(private val context: Context, private val host: Host) {
    interface Host {
        /** The status changed; update the listening notification. Any thread. */
        fun wakeStatus(status: WakeStatus)
        /** Listening cannot continue (off, stopped, no permission or models): end the wake foreground. Any thread. */
        fun wakeEnded()
    }

    private val thread = HandlerThread("audio-wake").apply { start() }
    private val handler = Handler(thread.looper)
    private val store = WakeStore.get(context)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    @Volatile private var setting = WakeSetting(store.enabled, store.allowWhenLocked, store.voiceEnabled)
    @Volatile private var sessions = false
    @Volatile private var call = false
    @Volatile private var recording = false
    @Volatile private var locked = false
    /** Our own recorder was silenced; held until the recording configuration changes. */
    @Volatile private var silenced = false
    @Volatile private var models = true
    private var listener: WakeListener? = null
    private var retryAt = 0L
    private var ended = false
    /** [arm] has read the platform's yields; no decision is made before that. Wake thread only. */
    private var armed = false
    @Volatile var status = WakeStatus(WakeStatus.OFF, null)
        private set

    private val setupObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = reconcile()
    }
    private val modeListener = AudioManager.OnModeChangedListener { mode -> call = WakeYield.call(mode); reconcile() }
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) { silenced = false; readRecording(configs); reconcile() }
    }
    private val keyguardListener = KeyguardManager.KeyguardLockedStateListener { isLocked -> locked = isLocked; reconcile() }
    /** Without the keyguard listener (it needs SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE), screen and unlock broadcasts. */
    private val lockReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { locked = keyguard.isKeyguardLocked; reconcile() }
    }
    private var lockReceiverRegistered = false

    /**
     * Reads every yield, then decides for the first time. Until then nothing starts a listener: a
     * setting or session change that arrives earlier only updates its field.
     */
    fun arm() = handler.post {
        if (ended) return@post
        // A pending setup or user change must also stop an already armed listener.
        try {
            context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.DEVICE_PROVISIONED), false, setupObserver)
            context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(WakeRuntime.USER_COMPLETE), false, setupObserver)
        } catch (_: RuntimeException) {
            ended = true
            host.wakeEnded()
            return@post
        }
        models = WakeRuntime.modelsReady(context)
        runCatching { audio.addOnModeChangedListener({ handler.post(it) }, modeListener) }
        runCatching { audio.registerAudioRecordingCallback(recordingCallback, handler) }
        if (runCatching { keyguard.addKeyguardLockedStateListener({ handler.post(it) }, keyguardListener) }.isFailure) {
            lockReceiverRegistered = runCatching {
                context.registerReceiver(lockReceiver, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                    addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
                }, null, handler, Context.RECEIVER_NOT_EXPORTED)
            }.isSuccess
        }
        call = WakeYield.call(audio.mode)
        locked = keyguard.isKeyguardLocked
        readRecording(audio.activeRecordingConfigurations)
        armed = true
        reconcile()
    }

    /** Stops listening for good and releases the thread. Pending captures are dropped. */
    fun disarm() {
        handler.post {
            ended = true
            runCatching { context.contentResolver.unregisterContentObserver(setupObserver) }
            runCatching { audio.removeOnModeChangedListener(modeListener) }
            runCatching { audio.unregisterAudioRecordingCallback(recordingCallback) }
            runCatching { keyguard.removeKeyguardLockedStateListener(keyguardListener) }
            if (lockReceiverRegistered) { lockReceiverRegistered = false; runCatching { context.unregisterReceiver(lockReceiver) } }
            listener?.current?.drop()
            listener?.stop(); listener = null
            WakeCaptures.clear()
            handler.removeCallbacksAndMessages(null)
            thread.quitSafely()
        }
    }

    fun settings(next: WakeSetting) { setting = next; handler.post(::reconcile) }
    fun sessionsChanged(active: Boolean) { if (sessions != active) { sessions = active; handler.post(::reconcile) } }
    /** Pause, Resume or Stop was saved in [WakeStore]. */
    fun controlChanged() { handler.post(::reconcile) }

    fun conditions(next: WakeSetting = setting): WakeConditions {
        if (!WakeRuntime.setupReady(context)) return WakeConditions(next.enabled, setupReady = false)
        return WakeConditions(next.enabled, next.allowWhenLocked, store.stopped, store.paused,
            WakeRuntime.permitted(context), models, next.voiceEnabled, armed = true,
            session = sessions, call = call, recording = recording || silenced, locked = locked, setupReady = true)
    }

    private fun readRecording(configs: List<AudioRecordingConfiguration>) {
        recording = WakeYield.recording(configs.map { WakeYield.Recording(it.clientAudioSessionId, it.isClientSilenced) }, listener?.session ?: 0)
    }

    private fun reconcile() {
        if (ended || !armed) return
        val c = conditions()
        val next = WakePolicy.status(c)
        if (!WakePolicy.keep(c)) {
            stopListener(force = true)
            publish(next)
            ended = true
            host.wakeEnded()
            return
        }
        if (WakePolicy.capture(c)) startListener() else stopListener(force = false)
        publish(next)
    }

    private fun publish(next: WakeStatus) {
        if (next == status) return
        status = next
        Log.i("AudioWake", "state=${next.state} reason=${next.blockedReason ?: "none"}")
        host.wakeStatus(next)
    }

    private fun startListener() {
        listener?.let { if (it.alive) return; listener = null }
        val now = SystemClock.elapsedRealtime()
        if (now < retryAt) { handler.postDelayed(::reconcile, retryAt - now); return }
        lateinit var next: WakeListener
        next = WakeListener(context, ModelResources.root(context),
            onHit = { capture -> handler.post { hit(capture) } },
            // Only the current listener's own ending counts; an older one's late report is ignored.
            onFailed = { code -> handler.post { if (listener === next) failed(code) } },
            onSpotting = { handler.post(::reconcile) })
        listener = next
        next.start()
    }

    /** A capture another driver claimed keeps the microphone until it finishes it; [force] drops it anyway. */
    private fun stopListener(force: Boolean) {
        val current = listener ?: return
        val capture = current.current
        if (!force && capture != null && capture.claimed()) return
        capture?.drop()
        current.stop()
        listener = null
        // The recorder is gone; recompute "another app records" without it.
        readRecording(audio.activeRecordingConfigurations)
    }

    private fun failed(code: String) {
        listener = null
        when (code) {
            "VAD_UNAVAILABLE", "KWS_UNAVAILABLE" -> models = false
            // Held until the recording configuration changes, and retried no sooner than RETRY_MS.
            "CAPTURE_SILENCED" -> { silenced = true; retryAt = SystemClock.elapsedRealtime() + RETRY_MS }
            else -> retryAt = SystemClock.elapsedRealtime() + RETRY_MS
        }
        reconcile()
    }

    /**
     * The keyword was heard: cue the user, keep the capture under its `wakeId` for 10 s, and tell Taku
     * Agent through its signature-gated provider. The engine opens nothing itself.
     */
    private fun hit(capture: WakeCapture) {
        val c = conditions()
        if (listener?.current !== capture || !WakePolicy.capture(c)) { capture.drop(); return }
        StartCue.play(context, "wake")
        WakeCaptures.offer(capture)
        val isLocked = keyguard.isKeyguardLocked
        handler.postDelayed({ if (WakeCaptures.expire(SystemClock.elapsedRealtime())) Log.i("AudioWake", "capture expired unused") }, WakeCaptures.TTL_MS + 50)
        Thread({
            val accepted = runCatching {
                // Worker dispatch may have raced a setup change after the keyword hit.
                if (!capture.live() || !WakeRuntime.setupReady(context)) return@runCatching false
                val result = context.contentResolver.call(Uri.parse(AGENT), "assistant/live-wake",
                    JSONObject().put("wakeId", capture.id).put("locked", isLocked).toString(), null)
                JSONObject(result?.getString("result") ?: "{}").optBoolean("ok")
            }.getOrDefault(false)
            // Content-free: neither the id nor any audio is logged.
            if (!accepted && WakeCaptures.withdraw(capture.id)) Log.w("AudioWake", "agent did not accept the wake; listening again")
        }, "audio-wake-notify").start()
    }

    private companion object {
        const val AGENT = "content://org.agentos.agent.home-assistant"
        const val RETRY_MS = 10_000L
    }
}

/**
 * Process-wide entry for "Hey Taku": the settings boundary ([AudioSettings]), the Taku Audio page and
 * the service share it. [controller] is set while [AudioEngineService] runs as the listening
 * foreground service.
 */
internal object WakeRuntime {
    /** Sent by Taku Agent (when its home screen resumes) and the Taku Audio page with `startForegroundService`. */
    const val ACTION_ENSURE = "org.agentos.audio.action.ENSURE_WAKE"
    /** The notification's buttons; explicit, immutable PendingIntents to [AudioEngineService]. */
    const val ACTION_PAUSE = "org.agentos.audio.action.WAKE_PAUSE"
    const val ACTION_RESUME = "org.agentos.audio.action.WAKE_RESUME"
    const val ACTION_STOP = "org.agentos.audio.action.WAKE_STOP"

    @Volatile var controller: WakeController? = null

    fun store(context: Context): WakeStore = WakeStore.get(context)

    const val USER_COMPLETE = "user_setup_complete"

    /** A later keyguard lock is governed by allowWhenLocked. Direct Boot never is. */
    fun setupReady(context: Context): Boolean = try {
        val resolver = context.contentResolver
        WakePolicy.setupReady(
            Settings.Global.getInt(resolver, Settings.Global.DEVICE_PROVISIONED, 0),
            Settings.Secure.getInt(resolver, USER_COMPLETE, 0),
            context.getSystemService(UserManager::class.java)?.isUserUnlocked == true)
    } catch (_: RuntimeException) {
        false
    }

    /** Snapshot and foreground startup use the same policy. Never change the user's saved preference. */
    fun initialConditions(context: Context, setting: WakeSetting, store: WakeStore): WakeConditions {
        if (!setting.enabled || !setupReady(context)) return WakeConditions(setting.enabled, setupReady = false)
        return WakeConditions(setting.enabled, setting.allowWhenLocked, store.stopped, store.paused,
            permitted(context), modelsReady(context), setting.voiceEnabled, setupReady = true)
    }

    /** Microphone and notification permission, both needed to listen. */
    fun permitted(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    /** The snapshot's runtime state for [setting]; live yields come from the armed controller. */
    fun status(context: Context, setting: WakeSetting): WakeStatus {
        val store = store(context)
        store.seen(setting.enabled, setting.allowWhenLocked, setting.voiceEnabled)
        controller?.let { return WakePolicy.status(it.conditions(setting)) }
        return WakePolicy.status(initialConditions(context, setting, store))
    }

    @Volatile private var modelsPresent = false

    /**
     * The VAD and keyword models, checked against their manifest. They ship read-only with the ROM, so
     * a positive check holds for the process; a missing model is checked again next time.
     */
    fun modelsReady(context: Context): Boolean {
        if (modelsPresent) return true
        val root = ModelResources.root(context)
        return (ModelResources.vadReady(root) && ModelResources.kwsReady(root)).also { if (it) modelsPresent = true }
    }

    /** `wakeControl`: the same operation as the notification's buttons. */
    fun control(context: Context, mode: String) {
        val store = store(context)
        when (mode) {
            "pause" -> store.pause()
            "resume" -> store.resume()
            "stop" -> store.stop()
            else -> throw AudioFailure("INVALID_ARGUMENT", "Unknown wake control")
        }
        Log.i("AudioWake", "control=$mode")
        controller?.controlChanged()
    }

    /** `configureWake` was saved: turning it on clears Stop and Pause; the controller follows the new setting. */
    fun configured(context: Context, enabled: Boolean?, setting: WakeSetting?) {
        if (enabled == true) store(context).enable()
        setting?.let { controller?.settings(it) }
    }

    /**
     * Asks the engine to start listening if it should. Only works from a visible app (the Taku Audio
     * page here; Taku Agent sends the same intent): Android grants a microphone foreground service
     * only then, so a background caller's start is left to the next such resume.
     */
    fun ensure(context: Context) {
        if (!setupReady(context)) return
        runCatching { context.startForegroundService(Intent(context, AudioEngineService::class.java).setAction(ACTION_ENSURE)) }
            .onFailure { Log.w("AudioWake", "ensure refused ${it.javaClass.simpleName}") }
    }
}
