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
    private val busy get() = requests.busy
    private var rendering = false
    private var failure: AudioSettingsFailure? = null
    private var notice = ""
    private var keyDialog: AlertDialog? = null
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
    private lateinit var lockedRead: Switch
    private lateinit var wakeEnabled: Switch
    private lateinit var wakeLocked: Switch
    private lateinit var wakeStatus: TextView
    private var resumed = false
    /** ENSURE_WAKE is sent at most once per visit, so a refused start never repeats in a loop. */
    private var wakeEnsured = false
    private lateinit var refresh: TextView
    private lateinit var ui: AudioUi

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = AudioUi(this)
        val root = ui.page(ui.s("audio_home_title"), ui.s("audio_home_subtitle"), "audio_home_page")

        ui.section(root, ui.s("audio_home_settings_section"))
        val settings = ui.card(root)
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
        // Same settings action and Broker file as the Agent's configureLiveTalk.
        lockedRead = ui.toggle(live, ui.s("audio_live_locked_read"), ui.s("audio_live_locked_read_summary"), "audio_live_locked_read") { allowed ->
            if (!rendering) request(AudioSettingsCommand.ConfigureLiveTalk(allowed))
        }

        ui.section(root, ui.s("audio_home_wake_section"))
        val wake = ui.card(root)
        // The same configureWake action and Broker file as an Agent's; only this page or a trusted caller may turn it on.
        wakeEnabled = ui.toggle(wake, ui.s("audio_home_wake_enabled"), ui.s("audio_home_wake_enabled_summary"), "audio_wake_enabled") { enabled ->
            if (rendering) return@toggle
            if (!enabled) request(AudioSettingsCommand.ConfigureWake(enabled = false, allowWhenLocked = null))
            else {
                val missing = WAKE_PERMISSIONS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                if (missing.isEmpty()) { wakeEnsured = false; request(AudioSettingsCommand.ConfigureWake(enabled = true, allowWhenLocked = null)) }
                else { requestPermissions(missing.toTypedArray(), WAKE_PERMISSION_REQUEST); render() }
            }
        }
        wakeLocked = ui.toggle(wake, ui.s("audio_home_wake_locked"), ui.s("audio_home_wake_locked_summary"), "audio_wake_locked") { allowed ->
            if (!rendering) request(AudioSettingsCommand.ConfigureWake(enabled = null, allowWhenLocked = allowed))
        }
        wakeStatus = ui.text("", 12).apply { id = ui.id("audio_wake_status") }
        ui.add(wake, wakeStatus, top = 4)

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
    }

    private val wakeChanged: () -> Unit = {
        runOnUiThread {
            if (resumed) requests.refreshOnFocus(shows = failure == null && snapshot != null)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        WakeRuntime.observe(wakeChanged)
        wakeEnsured = false
        render()
        if (!busy && failure == null) request(AudioSettingsCommand.Read)
    }

    // Pulling down the shade does not pause this page, so re-read when it regains focus; an Agent may have
    // changed settings meanwhile.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            render()
            requests.refreshOnFocus(shows = failure == null && snapshot != null)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == WAKE_PERMISSION_REQUEST) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED })
                request(AudioSettingsCommand.ConfigureWake(enabled = true, allowWhenLocked = null))
            else { notice = ui.s("audio_home_wake_permissions"); render() }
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

    private val requests: AudioHomeRequests = AudioHomeRequests(
        execute = { AudioSettings.execute(applicationContext, it) },
        background = { io.execute(it) },
        main = { runOnUiThread(it) },
        gone = { isFinishing || isDestroyed },
        started = { command ->
            failure = null
            notice = ui.s(if (command === AudioSettingsCommand.Read) "audio_home_loading" else "audio_home_saving")
            render()
        },
        finished = { command, next, error ->
            snapshot = next
            failure = error
            notice = ui.s(when {
                error != null -> "audio_home_retry_notice"
                command === AudioSettingsCommand.Read -> "audio_home_refreshed"
                else -> "audio_home_saved"
            })
            render()
            if (next != null) startWakeIfDue(next.wake)
        },
    )

    /**
     * This page is visible, so Android lets the engine start its microphone service now: listening that is
     * on but not started in this boot starts here (as it does when Taku Agent's home screen is shown).
     */
    private fun startWakeIfDue(wake: AudioWakeSettings) {
        if (requests.refreshDue) return
        if (!wake.enabled) wakeEnsured = false
        if (!resumed || wakeEnsured || !wake.enabled || wake.state != WakeStatus.OFF) return
        wakeEnsured = true
        WakeRuntime.ensure(applicationContext)
        wakeStatus.postDelayed({ if (resumed && !busy && failure == null) request(AudioSettingsCommand.Read) }, WAKE_REFRESH_MS)
    }
    private fun request(command: AudioSettingsCommand) = requests.request(command)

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
        // On by default: an unset choice reads as allowed in the snapshot.
        lockedRead.isChecked = live?.allowLockedReads == true
        lockedRead.isEnabled = editable
        val wake = current?.wake
        // A Stop (notification or Agent) reads as off here; switching on again is what ends it.
        wakeEnabled.isChecked = wake != null && wake.enabled && wake.state != WakeStatus.STOPPED
        wakeEnabled.isEnabled = editable
        wakeLocked.isChecked = wake?.allowWhenLocked ?: true
        wakeLocked.isEnabled = editable
        wakeStatus.text = when {
            wake == null -> ""
            wake.state == WakeStatus.BLOCKED -> ui.s("audio_wake_blocked_${wake.blockedReason ?: "unsupported"}")
            wake.enabled && wake.state == WakeStatus.OFF -> ui.s("audio_home_wake_pending")
            else -> ui.s("audio_wake_state_${wake.state}")
        }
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
        resumed = false
        WakeRuntime.unobserve(wakeChanged)
        requests.left()
        super.onPause()
    }

    private companion object {
        const val WAKE_PERMISSION_REQUEST = 11
        const val WAKE_REFRESH_MS = 1_500L
        val WAKE_PERMISSIONS = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onDestroy() {
        keyDialog?.dismiss()
        io.shutdownNow()
        super.onDestroy()
    }
}
