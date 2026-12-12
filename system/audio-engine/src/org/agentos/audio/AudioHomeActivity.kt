// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Switch
import android.widget.TextView
import java.util.concurrent.Executors

class AudioHomeActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private var snapshot: AudioSettingsSnapshot? = null
    private var busy = false
    private var rendering = false
    private var failure: AudioSettingsFailure? = null
    private var notice = ""
    private var keyDialog: AlertDialog? = null
    /** While the page is in front it follows the configuration service's pushes, so a change made elsewhere (the Agent, a command line) shows up. */
    private var watching = false
    private val follow = AudioSettingsFollow()
    private val pushed: (String) -> Unit = ::settingsPushed
    private lateinit var state: TextView
    private lateinit var globalState: TextView
    private lateinit var audioEnabled: Switch
    private lateinit var microphone: TextView
    private lateinit var falState: TextView
    private lateinit var saveKey: TextView
    private lateinit var removeKey: TextView
    private lateinit var model: TextView
    private lateinit var liveProvider: TextView
    private lateinit var liveService: TextView
    private lateinit var geminiState: TextView
    private lateinit var saveGeminiKey: TextView
    private lateinit var removeGeminiKey: TextView
    private lateinit var mossState: TextView
    private lateinit var saveMossKey: TextView
    private lateinit var removeMossKey: TextView
    private lateinit var standby: Switch
    private lateinit var alwaysWake: Switch
    private lateinit var wakeMode: TextView
    private lateinit var wakeWords: TextView
    private lateinit var wakeStatus: TextView
    private lateinit var wakePause: TextView
    private lateinit var lockWake: Switch
    private lateinit var standbyTimeouts: TextView
    private lateinit var robotEnabled: Switch
    private lateinit var robotEndpoint: TextView
    private lateinit var robotState: TextView
    private lateinit var saveRobotToken: TextView
    private lateinit var removeRobotToken: TextView
    private lateinit var robotFps: TextView
    private lateinit var astraEnabled: Switch
    private lateinit var saveAstra: TextView
    private lateinit var removeAstra: TextView
    private val astraChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (!isDestroyed && !isFinishing) render()
    }
    private lateinit var refresh: TextView
    private lateinit var ui: AudioUi

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = AudioUi(this)
        val root = ui.page(ui.s("audio_home_title"), ui.s("audio_home_subtitle"), "audio_home_page")

        ui.section(root, ui.s("audio_home_settings_section"))
        val settings = ui.card(root)
        ui.action(settings, ui.s("robot_trace"), "audio_robot_trace") { showRobotTrace() }
        state = ui.text("", 13).apply {
            id = ui.id("audio_settings_state")
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        ui.add(settings, state, bottom = 12)
        refresh = ui.action(settings, ui.s("audio_home_refresh"), "audio_refresh") { request(AudioSettingsCommand.Read) }

        ui.section(root, ui.s("audio_home_voice_section"))
        val voice = ui.card(root)
        audioEnabled = ui.toggle(voice, ui.s("audio_home_enable_voice"), ui.s("audio_home_enable_summary"), "audio_enabled") { enabled ->
            if (!rendering) request(AudioSettingsCommand.SetAudioEnabled(enabled))
        }
        ui.rule(voice)
        globalState = ui.text("", 12)
        ui.add(voice, globalState, 14)
        microphone = ui.action(voice, "", "audio_microphone_permission") {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ||
                (getPreferences(MODE_PRIVATE).getBoolean("microphoneAsked", false) &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } else {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 10)
            }
        }

        ui.section(root, ui.s("audio_home_fal_section"))
        val fal = ui.card(root)
        falState = ui.text("", 13, AudioUi.INK).apply { id = ui.id("audio_fal_state") }
        ui.add(fal, falState, bottom = 16)
        saveKey = ui.action(fal, ui.s("audio_home_add_key"), "audio_save_fal_key", primary = true) { editKey(AudioLiveProvider.GROK) }
        removeKey = ui.action(fal, ui.s("audio_home_remove_key"), "audio_remove_fal_key") { confirmRemoveKey(AudioLiveProvider.GROK) }
        model = ui.action(fal, ui.s("audio_home_default_model"), "audio_model") { selectModel() }
        ui.add(fal, ui.text(ui.s("audio_home_fal_summary"), 12), 4)

        ui.section(root, ui.s("audio_home_live_section"))
        val live = ui.card(root)
        liveProvider = ui.action(live, ui.s("audio_home_live_provider"), "audio_live_provider") { selectLiveProvider() }
        liveService = ui.text("", 12)
        ui.add(live, liveService, bottom = 4)
        ui.add(live, ui.text(ui.s("audio_home_live_next"), 12), bottom = 14)
        ui.rule(live)
        geminiState = ui.text("", 13, AudioUi.INK).apply { id = ui.id("audio_gemini_state") }
        ui.add(live, geminiState, 14)
        saveGeminiKey = ui.action(live, ui.s("audio_home_add_gemini_key"), "audio_save_gemini_key", primary = true) { editKey(AudioLiveProvider.GEMINI) }
        removeGeminiKey = ui.action(live, ui.s("audio_home_remove_gemini_key"), "audio_remove_gemini_key") { confirmRemoveKey(AudioLiveProvider.GEMINI) }
        ui.rule(live)
        mossState = ui.text("", 13, AudioUi.INK).apply { id = ui.id("audio_moss_state") }
        ui.add(live, mossState, 14)
        saveMossKey = ui.action(live, ui.s("audio_home_add_moss_key"), "audio_save_moss_key", primary = true) { editKey(AudioLiveProvider.MOSS) }
        removeMossKey = ui.action(live, ui.s("audio_home_remove_moss_key"), "audio_remove_moss_key") { confirmRemoveKey(AudioLiveProvider.MOSS) }
        ui.rule(live)
        standby = ui.toggle(live, ui.s("audio_home_live_standby"), ui.s("audio_home_live_standby_summary"), "audio_live_standby") { enabled ->
            if (!rendering && snapshot != null) request(AudioSettingsEdits.standbyEnabled(enabled))
        }
        lockWake = ui.toggle(live, ui.s("audio_home_live_lock_wake"), ui.s("audio_home_live_lock_wake_summary"), "audio_live_lock_wake") { enabled ->
            if (!rendering && snapshot != null) request(AudioSettingsEdits.standbyLockWake(enabled))
        }
        alwaysWake = ui.toggle(live, ui.s("audio_home_always_wake"), ui.s("audio_home_always_wake_summary"), "audio_always_wake") { enabled ->
            if(!rendering && snapshot?.live?.standby != null) {
                if(enabled && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),11);render()
                } else request(AudioSettingsEdits.wakeEnabled(enabled))
            }
        }
        wakeStatus=ui.text("",12);ui.add(live,wakeStatus,bottom=4)
        wakePause=ui.action(live,ui.s("audio_home_wake_pause"),"audio_wake_pause") {
            request(AudioSettingsCommand.WakeControl(if(AlwaysOnWake.state=="paused")"resume" else "pause"))
        }
        wakeMode = ui.action(live, ui.s("audio_home_wake_mode"), "audio_wake_mode") {
            // The mode the user asked for is the other one than the page shows; only the mode travels.
            snapshot?.live?.standby?.let { request(AudioSettingsEdits.wakeMode(if(it.wakeMode=="keyword") "speech" else "keyword")) }
        }
        wakeWords = ui.action(live, "Hey Taku / 嘿 Taku", "audio_wake_words") {
            val current=snapshot?.live?.standby ?: return@action
            val choices=listOf(WakeKeywords.defaults,listOf("Hey Taku"),listOf("嘿 Taku"))
            AlertDialog.Builder(this).setTitle(ui.s("audio_home_wake_words")).setSingleChoiceItems(
                choices.map { it.joinToString(" / ") }.toTypedArray(), choices.indexOf(current.keywords)) { dialog,index ->
                dialog.dismiss();request(AudioSettingsEdits.wakeKeywords(choices[index]))
            }.show()
        }
        standbyTimeouts = ui.action(live, ui.s("audio_home_live_standby_timeouts"), "audio_live_standby_timeouts") { selectStandbyTimeouts() }

        ui.section(root, ui.s("audio_home_robot_section"))
        val robot = ui.card(root)
        robotEnabled = ui.toggle(robot, ui.s("audio_home_robot_enable"), ui.s("audio_home_robot_enable_summary"), "audio_robot_enabled") { enabled ->
            // Only the switch travels; the address and the frame rate stay whatever is saved now.
            if (!rendering) snapshot?.live?.robot?.let {
                if (enabled && it.endpoint.isEmpty()) explain("audio_home_robot_endpoint_required") else request(AudioSettingsEdits.robotEnabled(enabled))
            }
        }
        ui.rule(robot)
        robotEndpoint = ui.action(robot, ui.s("audio_home_robot_endpoint"), "audio_robot_endpoint") { editRobotEndpoint() }
        ui.add(robot, ui.text(ui.s("audio_home_robot_endpoint_summary"), 12), bottom = 14)
        ui.rule(robot)
        robotState = ui.text("", 13, AudioUi.INK).apply { id = ui.id("audio_robot_state") }
        ui.add(robot, robotState, 14)
        saveRobotToken = ui.action(robot, ui.s("audio_home_add_robot_token"), "audio_save_robot_token", primary = true) { editRobotToken() }
        removeRobotToken = ui.action(robot, ui.s("audio_home_remove_robot_token"), "audio_remove_robot_token") { confirmRemoveRobotToken() }
        ui.rule(robot)
        robotFps = ui.action(robot, ui.s("audio_home_robot_fps"), "audio_robot_fps") { selectRobotFps() }

        ui.rule(robot)
        astraEnabled = ui.toggle(robot, ui.s("astra_label"), ui.s("astra_summary"), "audio_astra_enabled") { enabled ->
            if (!rendering) changeAstra(if (enabled) "enable" else "disable")
        }
        saveAstra = ui.action(robot, ui.s("astra_add"), "audio_astra_save") {
            if (busy || keyDialog != null) return@action
            val hint = ui.s("astra_hint")
            keyDialog = ui.keyDialog(saveAstra.text.toString(), ui.s("astra_summary"), hint, hint,
                ui.s("audio_home_cancel"), ui.s("audio_home_save"), "audio_astra_input", { keyDialog = null }) {
                changeAstra("save", it)
            }
        }
        removeAstra = ui.action(robot, ui.s("astra_remove"), "audio_astra_remove") {
            AlertDialog.Builder(this).setTitle(ui.s("astra_remove"))
                .setNegativeButton(ui.s("audio_home_cancel"), null)
                .setPositiveButton(ui.s("audio_home_remove")) { _, _ -> changeAstra("remove") }.show()
        }
        ui.section(root, ui.s("audio_home_features_section"))
        val features = ui.card(root)
        ui.navigation(features, ui.s("audio_home_dictation"), ui.s("audio_home_dictation_summary"), "audio_dictation") { openPage("dictation") }
        ui.rule(features)
        ui.navigation(features, ui.s("audio_home_media"), ui.s("audio_home_media_summary"), "audio_media") { openPage("media") }
        ui.rule(features)
        ui.navigation(features, ui.s("audio_home_call"), ui.s("audio_home_call_summary"), "audio_call") { openPage("call") }
        ui.rule(features)
        ui.navigation(features, ui.s("audio_home_reading"), ui.s("audio_home_reading_summary"), "audio_reading") { openPage("reading") }
        ui.rule(features)
        ui.navigation(features, ui.s("audio_home_status"), ui.s("audio_home_status_summary"), "audio_status") { openPage("status") }
        render()
        if (savedInstanceState == null) intent.getStringExtra("page")?.let { openPage(it) }
        if (savedInstanceState == null) takeRearm(intent)
    }

    /** Opened from the post-reboot reminder: re-arm once the saved settings are read, if wake is still wanted. */
    private var pendingRearm=false
    private fun takeRearm(intent: Intent?) {
        if(intent?.getBooleanExtra(EarReminder.EXTRA_REARM,false)!=true)return
        intent.removeExtra(EarReminder.EXTRA_REARM)
        pendingRearm=true
        EarReminder.dismiss(this)
    }
    private fun rearmIfPending() {
        if(!pendingRearm || busy)return
        val standby=snapshot?.live?.standby ?: return
        pendingRearm=false
        if(standby.alwaysOnWake && !AlwaysOnWake.armed)submit(read = false, quiet = false) { AudioSettingsEdits.rearm(applicationContext) { AlwaysOnWake.armed } }
    }

    private val wakeStatusHandler=android.os.Handler(android.os.Looper.getMainLooper())
    private val wakeStatusTick=object: Runnable {
        override fun run() {
            wakeStatus.text = AlwaysOnWake.label(this@AudioHomeActivity,AlwaysOnWake.effectiveState(snapshot?.live?.standby?.alwaysOnWake==true))
            wakePause.text = ui.s(if(AlwaysOnWake.state=="paused")"audio_home_wake_resume" else "audio_home_wake_pause")
            wakePause.isEnabled = !busy && AlwaysOnWake.armed
            if(!busy && snapshot?.live?.standby?.alwaysOnWake==true) {
                rendering=true
                alwaysWake.isChecked=AlwaysOnWake.effectiveState(true)!="rearm_required"
                rendering=false
            }
            wakeStatusHandler.postDelayed(this,500)
        }
    }

    override fun onResume() {
        super.onResume()
        AstraSettings.prefs(this).registerOnSharedPreferenceChangeListener(astraChanged)
        AlwaysOnWake.settingsForeground=true
        wakeStatusHandler.post(wakeStatusTick)
        render()
        if (!busy && failure == null) request(AudioSettingsCommand.Read)
        follow.reset()
        watching = true
        watch.attach(pushed)
    }

    /** The revisions of the settings the page shows, or null while it shows none. */
    private fun shown(): AudioSettingsRevisions? = snapshot?.let { it.systemRevision to it.audioRevision }

    /** The configuration service pushed a snapshot: when the page is not level with it, the page reads the settings again. */
    private fun settingsPushed(frame: String) {
        if (!watching || isFinishing || isDestroyed) return
        if (follow.pushed(frame, shown(), busy)) request(AudioSettingsCommand.Read, quiet = true)
    }

    // Pulling down the shade (for example to tap the wake notification's Stop) does not pause this page,
    // so it reads again when it regains focus, whether or not the pushed snapshot for that change arrived.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !busy && failure == null && snapshot != null) request(AudioSettingsCommand.Read, quiet = true)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if(requestCode==11 && grantResults.firstOrNull()==PackageManager.PERMISSION_GRANTED) {
            if(snapshot?.live?.standby != null) request(AudioSettingsEdits.wakeEnabled(true))
        }
        if (requestCode == 10) {
            if (grantResults.isNotEmpty()) getPreferences(MODE_PRIVATE).edit().putBoolean("microphoneAsked", true).apply()
            render()
        }
    }

    override fun onNewIntent(next: Intent) {
        super.onNewIntent(next)
        setIntent(next)
        next.getStringExtra("page")?.let { openPage(it) }
        takeRearm(next)
    }

    private fun openPage(page: String) {
        val destination = when (page) {
            "dictation" -> Intent(this, DictationSettingsActivity::class.java)
            "media", "call" -> Intent(this, MediaTranslationActivity::class.java).putExtra("page", page)
            "reading" -> Intent(this, AudioSettingsActivity::class.java)
            "status" -> Intent(this, AudioStatusActivity::class.java)
            else -> return
        }
        startActivity(destination)
    }

    /** [quiet]: a read the page started by itself after a change elsewhere; it leaves the status line alone. */
    private fun request(command: AudioSettingsCommand, quiet: Boolean = false) =
        submit(command === AudioSettingsCommand.Read, quiet) { AudioSettings.execute(applicationContext, command) }

    private fun submit(read: Boolean, quiet: Boolean, work: () -> AudioSettingsSnapshot) {
        if (busy || isFinishing || isDestroyed) return
        busy = true
        failure = null
        if (!quiet) notice = ui.s(if (read) "audio_home_loading" else "audio_home_saving")
        render()
        io.execute {
            try {
                val next = work()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    busy = false
                    snapshot = next
                    if (!quiet) notice = ui.s(if (read) "audio_home_refreshed" else "audio_home_saved")
                    render()
                    if (read) rearmIfPending()
                    // A change made elsewhere arrived while this request ran and its answer is older than that: show it.
                    if (!busy && follow.idle(shown())) request(AudioSettingsCommand.Read, quiet = true)
                }
            } catch (error: AudioSettingsFailure) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    busy = false
                    snapshot = null
                    failure = error
                    notice = ui.s("audio_home_retry_notice")
                    render()
                    // The page shows an error, not settings; a later push asks for a read by itself.
                    follow.idle(null)
                }
            }
        }
    }

    private fun render() {
        val current = snapshot
        val editable = current != null && !busy && failure == null
        rendering = true
        state.text = failure?.let { "${it.message}\n$notice" } ?: notice
        state.setTextColor(if (failure != null) AudioUi.ORANGE else AudioUi.MUTED)
        refresh.isEnabled = !busy
        audioEnabled.isChecked = current?.audioEnabled == true
        audioEnabled.isEnabled = editable
        val microphoneGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        microphone.text = ui.s(if (microphoneGranted) "audio_home_microphone_granted" else "audio_home_microphone_allow")
        globalState.text = when {
            current == null -> ui.s("audio_home_global_pending")
            !current.enabled -> ui.s("audio_home_system_paused")
            current.audioEnabled && !microphoneGranted -> ui.s("audio_home_microphone_required")
            current.audioEnabled -> ui.s("audio_home_voice_enabled")
            else -> ui.s("audio_home_voice_paused")
        }
        falState.text = current?.fal?.let { fal ->
            val status = if (fal.configured) ui.s("audio_home_key_saved", fal.masked ?: ui.s("audio_home_key_hidden")) else ui.s("audio_home_key_missing")
            val problem = when (fal.error) {
                AudioFalError.KEY_UNREADABLE -> "\n" + ui.s("audio_home_key_unreadable")
                AudioFalError.MODEL_UNREADABLE -> "\n" + ui.s("audio_home_model_unreadable")
                null -> ""
            }
            status + problem
        } ?: ui.s("audio_home_key_pending")
        saveKey.text = ui.s(if (current?.fal?.configured == true || current?.fal?.error == AudioFalError.KEY_UNREADABLE) "audio_home_replace_key" else "audio_home_add_key")
        saveKey.isEnabled = editable
        removeKey.isEnabled = editable && (current?.fal?.configured == true || current?.fal?.error == AudioFalError.KEY_UNREADABLE)
        model.text = current?.fal?.let { fal -> ui.s("audio_home_default_model_value", fal.models.firstOrNull { it.id == fal.model }?.name ?: fal.model) } ?: ui.s("audio_home_default_model")
        model.isEnabled = editable && current?.fal?.let { it.configured && it.models.isNotEmpty() } == true
        val live = current?.live
        liveProvider.text = live?.let { ui.s("audio_home_live_provider_value", providerName(it.provider)) } ?: ui.s("audio_home_live_provider")
        liveProvider.isEnabled = editable
        liveService.text = when (live?.provider) {
            AudioLiveProvider.GROK -> ui.s(if (live.configured) "audio_home_live_grok_summary" else "audio_home_live_grok_missing")
            AudioLiveProvider.GEMINI -> ui.s(if (live.configured) "audio_home_live_gemini_summary" else "audio_home_live_gemini_missing")
            AudioLiveProvider.MOSS -> ui.s(if (live.configured) "audio_home_live_moss_summary" else "audio_home_live_moss_missing")
            null -> ui.s("audio_home_live_pending")
        }
        val gemini = live?.gemini
        val geminiHasKey = gemini?.configured == true || gemini?.error == AudioGeminiError.KEY_UNREADABLE
        geminiState.text = when {
            gemini == null -> ui.s("audio_home_gemini_key_pending")
            gemini.configured -> ui.s("audio_home_gemini_key_saved", gemini.masked ?: ui.s("audio_home_key_hidden"))
            gemini.error == AudioGeminiError.KEY_UNREADABLE -> ui.s("audio_home_key_unreadable")
            else -> ui.s("audio_home_gemini_key_missing")
        }
        saveGeminiKey.text = ui.s(if (geminiHasKey) "audio_home_replace_gemini_key" else "audio_home_add_gemini_key")
        saveGeminiKey.isEnabled = editable
        removeGeminiKey.isEnabled = editable && geminiHasKey
        val moss = live?.moss
        val mossHasKey = moss?.configured == true || moss?.error == AudioGeminiError.KEY_UNREADABLE
        mossState.text = when {
            moss == null -> ui.s("audio_home_moss_key_pending")
            moss.configured -> ui.s("audio_home_moss_key_saved", moss.masked ?: ui.s("audio_home_key_hidden"))
            moss.error == AudioGeminiError.KEY_UNREADABLE -> ui.s("audio_home_key_unreadable")
            else -> ui.s("audio_home_moss_key_missing")
        }
        saveMossKey.text = ui.s(if (mossHasKey) "audio_home_replace_moss_key" else "audio_home_add_moss_key")
        saveMossKey.isEnabled = editable
        removeMossKey.isEnabled = editable && mossHasKey
        val standbySettings = live?.standby
        alwaysWake.isChecked = standbySettings?.alwaysOnWake == true && AlwaysOnWake.effectiveState(true)!="rearm_required"
        wakeStatus.text = AlwaysOnWake.label(this@AudioHomeActivity,AlwaysOnWake.effectiveState(snapshot?.live?.standby?.alwaysOnWake==true))
            wakePause.text = ui.s(if(AlwaysOnWake.state=="paused")"audio_home_wake_resume" else "audio_home_wake_pause")
            wakePause.isEnabled = !busy && AlwaysOnWake.armed
        alwaysWake.isEnabled = editable && standbySettings!=null
        wakeMode.isEnabled = editable && standbySettings!=null
        wakeWords.isEnabled = editable && standbySettings!=null
        wakeMode.text = ui.s("audio_home_wake_mode") + ": " + ui.s(if(standbySettings?.wakeMode=="speech")"audio_home_wake_speech" else "audio_home_wake_keyword")
        wakeWords.text = ui.s("audio_home_wake_words") + ": " + (standbySettings?.keywords ?: WakeKeywords.defaults).joinToString(" / ")
        standby.isChecked = standbySettings?.enabled == true
        standby.isEnabled = editable && standbySettings != null
        lockWake.isChecked = standbySettings?.lockScreenWakeEnabled == true
        lockWake.isEnabled = editable && standbySettings?.enabled == true
        standbyTimeouts.text = standbySettings?.let { ui.s("audio_home_live_standby_timeouts_value", it.hotTimeoutSec, it.coldTimeoutSec) }
            ?: ui.s("audio_home_live_standby_timeouts")
        standbyTimeouts.isEnabled = editable && standbySettings?.enabled == true
        val robot = live?.robot
        robotEnabled.isChecked = robot?.enabled == true
        robotEnabled.isEnabled = editable && robot != null
        robotEndpoint.text = robot?.endpoint?.takeIf { it.isNotEmpty() }?.let { ui.s("audio_home_robot_endpoint_value", it) } ?: ui.s("audio_home_robot_endpoint")
        robotEndpoint.isEnabled = editable && robot != null
        // Only whether a token is saved and its masked tail are ever read back.
        robotState.text = when {
            robot == null -> ui.s("audio_home_robot_token_pending")
            robot.tokenConfigured -> ui.s("audio_home_robot_token_saved", robot.tokenMasked ?: ui.s("audio_home_key_hidden"))
            else -> ui.s("audio_home_robot_token_missing")
        }
        saveRobotToken.text = ui.s(if (robot?.tokenConfigured == true) "audio_home_replace_robot_token" else "audio_home_add_robot_token")
        saveRobotToken.isEnabled = editable && robot != null
        removeRobotToken.isEnabled = editable && robot?.tokenConfigured == true
        robotFps.text = robot?.let { ui.s("audio_home_robot_fps_value", it.fps) } ?: ui.s("audio_home_robot_fps")
        robotFps.isEnabled = editable && robot != null
        val hasAstra = AstraSettings.configured(this)
        astraEnabled.isChecked = AstraSettings.enabled(this)
        astraEnabled.isEnabled = editable && hasAstra
        saveAstra.text = ui.s(if (hasAstra) "astra_replace" else "astra_add")
        saveAstra.isEnabled = editable
        removeAstra.isEnabled = editable && hasAstra
        rendering = false
    }

    private fun editKey(provider: AudioLiveProvider) {
        if (busy || snapshot == null || keyDialog != null) return
        val hint = ui.s(when (provider) {
            AudioLiveProvider.GEMINI -> "audio_home_gemini_key_hint"
            AudioLiveProvider.MOSS -> "audio_home_moss_key_hint"
            AudioLiveProvider.GROK -> "audio_home_key_hint"
        })
        keyDialog = ui.keyDialog(
            title = when (provider) { AudioLiveProvider.GEMINI -> saveGeminiKey; AudioLiveProvider.MOSS -> saveMossKey; AudioLiveProvider.GROK -> saveKey }.text.toString(),
            privacy = ui.s("audio_home_key_privacy"),
            hint = hint,
            required = hint,
            cancel = ui.s("audio_home_cancel"),
            save = ui.s("audio_home_save"),
            inputId = when (provider) { AudioLiveProvider.GEMINI -> "audio_gemini_key_input"; AudioLiveProvider.MOSS -> "audio_moss_key_input"; AudioLiveProvider.GROK -> "audio_fal_key_input" },
            onDismiss = { keyDialog = null }
        ) { value -> request(when (provider) {
            AudioLiveProvider.GEMINI -> AudioSettingsCommand.SaveLiveKey(value)
            AudioLiveProvider.MOSS -> AudioSettingsCommand.SaveMossKey(value)
            AudioLiveProvider.GROK -> AudioSettingsCommand.SaveFalKey(value)
        }) }
    }

    /**
     * The same command and rules the Agent's `configureLiveRobot` uses, carrying only what the user
     * changed; a refused value is explained and nothing is saved.
     */
    private fun configureRobot(invalid: String, build: () -> AudioSettingsCommand) {
        val command = try { build() } catch (_: AudioSettingsFailure) { return explain(invalid) }
        request(command)
    }

    /** Shows why a robot value was not saved; the controls go back to the saved settings. */
    private fun explain(message: String) {
        notice = ui.s(message)
        render()
        state.setTextColor(AudioUi.ORANGE)
    }

    private fun editRobotEndpoint() {
        val current = snapshot?.live?.robot ?: return
        if (busy) return
        val input = android.widget.EditText(this).apply {
            id = ui.id("audio_robot_endpoint_input")
            hint = ui.s("audio_home_robot_endpoint_hint")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(current.endpoint)
            textSize = 15f
            setTextColor(AudioUi.INK)
            setHintTextColor(AudioUi.MUTED)
        }
        val content = ui.col().apply {
            setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0)
            addView(input)
        }
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_robot_endpoint")).setView(content)
            .setNegativeButton(ui.s("audio_home_cancel"), null).setPositiveButton(ui.s("audio_home_save")) { _, _ ->
                val value = input.text.toString().trim()
                // Only the address travels (clearing it also turns robot control off: it cannot run without one).
                if (value != current.endpoint) configureRobot("audio_home_robot_endpoint_invalid") { AudioSettingsEdits.robotEndpoint(value) }
            }.show()
    }

    private fun changeAstra(action: String, key: String? = null) {
        submit(false, false) {
            AstraSettings.update(applicationContext, action, key)
            AudioSettings.execute(applicationContext, AudioSettingsCommand.Read)
        }
    }

    private fun editRobotToken() {
        if (busy || snapshot == null || keyDialog != null) return
        val hint = ui.s("audio_home_robot_token_hint")
        keyDialog = ui.keyDialog(
            title = saveRobotToken.text.toString(),
            privacy = ui.s("audio_home_key_privacy"),
            hint = hint,
            required = hint,
            cancel = ui.s("audio_home_cancel"),
            save = ui.s("audio_home_save"),
            inputId = "audio_robot_token_input",
            onDismiss = { keyDialog = null }
        ) { value ->
            val command = try { AudioSettings.robotToken(value.trim()) } catch (_: AudioSettingsFailure) { null }
            if (command != null) request(command) else explain("audio_home_robot_token_invalid")
        }
    }

    private fun confirmRemoveRobotToken() {
        if (busy || snapshot == null) return
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_remove_robot_token_title"))
            .setMessage(ui.s("audio_home_remove_robot_token_summary"))
            .setNegativeButton(ui.s("audio_home_cancel"), null).setPositiveButton(ui.s("audio_home_remove")) { _, _ ->
                request(AudioSettingsCommand.RemoveRobotToken)
            }.show()
    }

    private fun selectRobotFps() {
        val current = snapshot?.live?.robot ?: return
        if (busy) return
        val choices = AudioRobotSettings.FPS_RANGE.toList()
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_robot_fps"))
            .setSingleChoiceItems(choices.map { it.toString() }.toTypedArray(), choices.indexOf(current.fps)) { dialog, index ->
                dialog.dismiss()
                // The rate the user picked is sent on its own, also when the dialog (opened earlier) showed it as selected.
                configureRobot("audio_home_robot_endpoint_invalid") { AudioSettingsEdits.robotFps(choices[index]) }
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    private fun confirmRemoveKey(provider: AudioLiveProvider) {
        if (busy || snapshot == null) return
        val prefix = when (provider) { AudioLiveProvider.GEMINI -> "audio_home_remove_gemini_key"; AudioLiveProvider.MOSS -> "audio_home_remove_moss_key"; AudioLiveProvider.GROK -> "audio_home_remove_key" }
        AlertDialog.Builder(this).setTitle(ui.s("${prefix}_title"))
            .setMessage(ui.s("${prefix}_summary"))
            .setNegativeButton(ui.s("audio_home_cancel"), null).setPositiveButton(ui.s("audio_home_remove")) { _, _ ->
                request(when (provider) {
                    AudioLiveProvider.GEMINI -> AudioSettingsCommand.RemoveLiveKey
                    AudioLiveProvider.MOSS -> AudioSettingsCommand.RemoveMossKey
                    AudioLiveProvider.GROK -> AudioSettingsCommand.RemoveFalKey
                })
            }.show()
    }

    private fun providerName(provider: AudioLiveProvider): String = ui.s(when (provider) {
        AudioLiveProvider.GROK -> "audio_home_live_grok"
        AudioLiveProvider.GEMINI -> "audio_home_live_gemini"
        AudioLiveProvider.MOSS -> "audio_home_live_moss"
    })

    private fun selectLiveProvider() {
        val selected = snapshot?.live?.provider ?: return
        if (busy) return
        val providers = AudioLiveProvider.entries
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_live_provider"))
            .setSingleChoiceItems(providers.map(::providerName).toTypedArray(), providers.indexOf(selected)) { dialog, index ->
                dialog.dismiss()
                if (providers[index] != selected) request(AudioSettingsCommand.SelectLiveProvider(providers[index]))
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    /** Hot keeps the provider connected; cold disconnects and listens on the device until you speak. */
    private fun selectStandbyTimeouts() {
        val current = snapshot?.live?.standby ?: return
        if (busy) return
        val choices = listOf(10 to 30, 15 to 60, 30 to 120, 60 to 300)
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_live_standby_timeouts"))
            .setSingleChoiceItems(choices.map { (hot, cold) -> ui.s("audio_home_live_standby_timeouts_value", hot, cold) }.toTypedArray(),
                choices.indexOf(current.hotTimeoutSec to current.coldTimeoutSec)) { dialog, index ->
                dialog.dismiss()
                // The pair the user picked is sent as picked, also when the dialog (opened earlier) showed it as selected.
                val (hot, cold) = choices[index]
                request(AudioSettingsEdits.standbyTimeouts(hot, cold))
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    private fun selectModel() {
        val fal = snapshot?.fal ?: return
        if (busy || !fal.configured) return
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_default_model"))
            .setSingleChoiceItems(fal.models.map { it.name }.toTypedArray(), fal.models.indexOfFirst { it.id == fal.model }) { dialog, index ->
                dialog.dismiss()
                if (fal.models[index].id != fal.model || fal.error == AudioFalError.MODEL_UNREADABLE)
                    request(AudioSettingsCommand.SelectFalModel(fal.models[index].id))
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    override fun onPause() {
        AstraSettings.prefs(this).unregisterOnSharedPreferenceChangeListener(astraChanged)
        AlwaysOnWake.settingsForeground=false
        wakeStatusHandler.removeCallbacks(wakeStatusTick)
        watching = false
        watch.detach(pushed)
        super.onPause()
    }

    override fun onDestroy() {
        keyDialog?.dismiss()
        io.shutdownNow()
        super.onDestroy()
    }

    private companion object {
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        /** The page's one subscription in this process; it outlives a single visit, see [AudioSettingsWatch]. */
        val watch = AudioSettingsWatch(
            open = { deliver -> EngineConfig({ next -> deliver(next.toString()) }, {}).also { it.start() } },
            post = { block -> main.post(block) }, later = { ms, block -> main.postDelayed(block, ms) })
    }
}
