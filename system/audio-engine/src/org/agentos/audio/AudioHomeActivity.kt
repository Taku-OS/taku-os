// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.app.Dialog
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import java.util.concurrent.Executors
import org.agentos.design.TakuListRow
import org.agentos.design.TakuSpace

class AudioHomeActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private var snapshot: AudioSettingsSnapshot? = null
    private val busy get() = requests.busy
    private var rendering = false
    private var failure: AudioSettingsFailure? = null
    private var notice = ""
    private var keyDialog: Dialog? = null
    private lateinit var state: TextView
    private lateinit var globalState: TextView
    private lateinit var audioEnabled: TakuListRow
    private lateinit var microphone: TakuListRow
    private lateinit var falState: TextView
    private lateinit var saveKey: TakuListRow
    private lateinit var removeKey: TakuListRow
    private lateinit var model: TakuListRow
    private lateinit var liveProvider: TakuListRow
    private lateinit var liveService: TextView
    private lateinit var geminiState: TextView
    private lateinit var saveGeminiKey: TakuListRow
    private lateinit var removeGeminiKey: TakuListRow
    private lateinit var mossState: TextView
    private lateinit var saveMossKey: TakuListRow
    private lateinit var removeMossKey: TakuListRow
    private lateinit var lockedRead: TakuListRow
    private lateinit var wakeEnabled: TakuListRow
    private lateinit var wakeLocked: TakuListRow
    private lateinit var wakeStatus: TextView
    private var resumed = false
    /** ENSURE_WAKE is sent at most once per visit, so a refused start never repeats in a loop. */
    private var wakeEnsured = false
    private lateinit var refresh: TakuListRow
    private lateinit var ui: AudioUi

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = AudioUi(this)
        val root = ui.page(ui.s("audio_home_title"), ui.s("audio_home_subtitle"), "audio_home_page")

        val settings = ui.section(root, ui.s("audio_home_settings_section"))
        state = ui.text("").apply {
            id = ui.id("audio_settings_state")
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        ui.add(ui.block(settings), state)
        refresh = ui.action(settings, ui.s("audio_home_refresh"), "audio_refresh") { request(AudioSettingsCommand.Read) }

        val voice = ui.section(root, ui.s("audio_home_voice_section"))
        audioEnabled = ui.toggle(voice, ui.s("audio_home_enable_voice"), ui.s("audio_home_enable_summary"), "audio_enabled") { enabled ->
            if (!rendering) request(AudioSettingsCommand.SetAudioEnabled(enabled))
        }
        globalState = ui.text("")
        ui.add(ui.block(voice), globalState)
        microphone = ui.action(voice, "", "audio_microphone_permission") {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ||
                (getPreferences(MODE_PRIVATE).getBoolean("microphoneAsked", false) &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } else {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 10)
            }
        }

        val fal = ui.section(root, ui.s("audio_home_fal_section"))
        falState = ui.text("", color = ui.colors.labelsPrimary).apply { id = ui.id("audio_fal_state") }
        ui.add(ui.block(fal), falState)
        saveKey = ui.action(fal, ui.s("audio_home_add_key"), "audio_save_fal_key") { editKey(AudioLiveProvider.GROK) }
        removeKey = ui.action(fal, ui.s("audio_home_remove_key"), "audio_remove_fal_key", destructive = true) { confirmRemoveKey(AudioLiveProvider.GROK) }
        model = ui.navigation(fal, ui.s("audio_home_default_model"), "", "audio_model") { selectModel() }
        ui.add(ui.block(fal), ui.caption(ui.s("audio_home_fal_summary")))

        val live = ui.section(root, ui.s("audio_home_live_section"))
        liveProvider = ui.navigation(live, ui.s("audio_home_live_provider"), "", "audio_live_provider") { selectLiveProvider() }
        val liveNotes = ui.block(live)
        liveService = ui.text("")
        ui.add(liveNotes, liveService, bottom = TakuSpace.TIGHT)
        ui.add(liveNotes, ui.caption(ui.s("audio_home_live_next")))
        geminiState = ui.text("", color = ui.colors.labelsPrimary).apply { id = ui.id("audio_gemini_state") }
        ui.add(ui.block(live), geminiState)
        saveGeminiKey = ui.action(live, ui.s("audio_home_add_gemini_key"), "audio_save_gemini_key") { editKey(AudioLiveProvider.GEMINI) }
        removeGeminiKey = ui.action(live, ui.s("audio_home_remove_gemini_key"), "audio_remove_gemini_key", destructive = true) { confirmRemoveKey(AudioLiveProvider.GEMINI) }
        mossState = ui.text("", color = ui.colors.labelsPrimary).apply { id = ui.id("audio_moss_state") }
        ui.add(ui.block(live), mossState)
        saveMossKey = ui.action(live, ui.s("audio_home_add_moss_key"), "audio_save_moss_key") { editKey(AudioLiveProvider.MOSS) }
        removeMossKey = ui.action(live, ui.s("audio_home_remove_moss_key"), "audio_remove_moss_key", destructive = true) { confirmRemoveKey(AudioLiveProvider.MOSS) }
        // Same settings action and Broker file as the Agent's configureLiveTalk.
        lockedRead = ui.toggle(live, ui.s("audio_live_locked_read"), ui.s("audio_live_locked_read_summary"), "audio_live_locked_read") { allowed ->
            if (!rendering) request(AudioSettingsCommand.ConfigureLiveTalk(allowed))
        }

        val wake = ui.section(root, ui.s("audio_home_wake_section"))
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
        wakeStatus = ui.caption("").apply { id = ui.id("audio_wake_status") }
        ui.add(ui.block(wake), wakeStatus)

        val features = ui.section(root, ui.s("audio_home_features_section"))
        ui.navigation(features, ui.s("audio_home_dictation"), ui.s("audio_home_dictation_summary"), "audio_dictation") { openPage("dictation") }
        ui.navigation(features, ui.s("audio_home_media"), ui.s("audio_home_media_summary"), "audio_media") { openPage("media") }
        ui.navigation(features, ui.s("audio_home_call"), ui.s("audio_home_call_summary"), "audio_call") { openPage("call") }
        ui.navigation(features, ui.s("audio_home_reading"), ui.s("audio_home_reading_summary"), "audio_reading") { openPage("reading") }
        ui.navigation(features, ui.s("audio_home_status"), ui.s("audio_home_status_summary"), "audio_status") { openPage("status") }
        render()
        if (savedInstanceState == null) intent.getStringExtra("page")?.let { openPage(it) }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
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
        state.setTextColor(if (failure != null) ui.colors.labelsDestructive else ui.colors.labelsSecondary)
        refresh.isEnabled = !busy
        audioEnabled.checked = current?.audioEnabled == true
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
        lockedRead.checked = live?.allowLockedReads == true
        lockedRead.isEnabled = editable
        val wake = current?.wake
        // A Stop (notification or Agent) reads as off here; switching on again is what ends it.
        wakeEnabled.checked = wake != null && wake.enabled && wake.state != WakeStatus.STOPPED
        wakeEnabled.isEnabled = editable
        wakeLocked.checked = wake?.allowWhenLocked ?: true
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
        ui.confirm(ui.s("${prefix}_title"), ui.s("${prefix}_summary"), ui.s("audio_home_cancel"), ui.s("audio_home_remove")) {
            request(when (provider) {
                AudioLiveProvider.GEMINI -> AudioSettingsCommand.RemoveLiveKey
                AudioLiveProvider.MOSS -> AudioSettingsCommand.RemoveMossKey
                AudioLiveProvider.GROK -> AudioSettingsCommand.RemoveFalKey
            })
        }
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
        ui.choose(ui.s("audio_home_live_provider"), providers.map(::providerName), providers.indexOf(selected), ui.s("audio_home_cancel")) { index ->
            if (providers[index] != selected) request(AudioSettingsCommand.SelectLiveProvider(providers[index]))
        }
    }

    private fun selectModel() {
        val fal = snapshot?.fal ?: return
        if (busy || !fal.configured) return
        ui.choose(ui.s("audio_home_default_model"), fal.models.map { it.name }, fal.models.indexOfFirst { it.id == fal.model }, ui.s("audio_home_cancel")) { index ->
            if (fal.models[index].id != fal.model || fal.error == AudioFalError.MODEL_UNREADABLE)
                request(AudioSettingsCommand.SelectFalModel(fal.models[index].id))
        }
    }

    override fun onPause() {
        resumed = false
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
