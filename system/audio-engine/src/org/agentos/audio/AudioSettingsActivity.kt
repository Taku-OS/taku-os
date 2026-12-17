// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.TextView
import java.util.concurrent.Executors
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuListRow
import org.agentos.design.TakuSpace

class AudioSettingsActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private var language = "zh-CN"
    private var snapshot: AudioSettingsSnapshot? = null
    private var busy = false
    private var failure: AudioSettingsFailure? = null
    private var notice = ""
    private lateinit var status: TextView
    private lateinit var policy: TextView
    private lateinit var refresh: TakuListRow
    private lateinit var voice: TakuListRow
    private lateinit var speed: TakuListRow
    private lateinit var reset: TextView
    private val languageChips = linkedMapOf<String, TakuListRow>()
    private lateinit var ui: AudioUi

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        state?.getString("language")?.takeIf { it in setOf("zh-CN", "en-US") }?.let { language = it }
        ui = AudioUi(this)
        val subtitle = ui.s(if (ModelResources.ttsReady(ModelResources.root(this))) "audio_reading_ready" else "audio_reading_not_ready")
        val root = ui.page(ui.s("audio_reading_title"), subtitle, "audio_reading_page", back = true)

        val settings = ui.section(root, ui.s("audio_reading_settings_section"))
        val notes = ui.block(settings)
        status = ui.text("").apply {
            id = ui.id("audio_settings_state")
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        ui.add(notes, status)
        policy = ui.caption("")
        ui.add(notes, policy, top = TakuSpace.SMALL)
        refresh = ui.action(settings, ui.s("audio_reading_refresh"), "audio_refresh") { request(AudioSettingsCommand.Read) }

        val preferences = ui.section(root, ui.s("audio_reading_preferences_section"))
        ui.label(preferences, ui.s("audio_reading_language"))
        for ((id, label) in listOf("zh-CN" to ui.s("audio_reading_chinese"), "en-US" to ui.s("audio_reading_english"))) {
            languageChips[id] = ui.choice(preferences, label, if (id == "zh-CN") "reading_language_zh" else "reading_language_en") {
                language = id; render()
            }
        }
        voice = ui.navigation(preferences, ui.s("audio_reading_voice"), "", "reading_voice") { selectVoice() }
        speed = ui.navigation(preferences, ui.s("audio_reading_speed"), "", "reading_speed") { selectSpeed() }
        ui.add(ui.block(preferences), ui.caption(ui.s("audio_reading_next_notice")))
        reset = ui.button(root, ui.s("audio_reading_reset"), TakuButtonHierarchy.SECONDARY, "reading_reset") { request(AudioSettingsCommand.ResetReading(language)) }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (!busy && failure == null) request(AudioSettingsCommand.Read)
    }

    private fun render() {
        val current = snapshot
        val editable = current != null && !busy && failure == null
        status.text = failure?.let { "${it.message}\n$notice" } ?: notice
        status.setTextColor(if (failure != null) ui.colors.labelsDestructive else ui.colors.labelsSecondary)
        refresh.isEnabled = !busy
        policy.text = when {
            current == null -> ui.s("audio_reading_policy_pending")
            !current.enabled -> ui.s("audio_reading_system_paused")
            !current.audioEnabled -> ui.s("audio_reading_voice_paused")
            else -> ""
        }
        policy.visibility = if (policy.text.isEmpty()) View.GONE else View.VISIBLE
        for ((id, chip) in languageChips) {
            ui.select(chip, language == id)
            chip.isEnabled = !busy && language != id
        }
        val settings = current?.reading?.get(language)
        val selected = runCatching { VoiceCatalog.select(language, settings?.voiceId ?: "") }.getOrNull()
        voice.text = when {
            current == null -> ui.s("audio_reading_voice")
            selected != null -> ui.s("audio_reading_voice_value", voiceLabel(selected))
            else -> ui.s("audio_reading_voice_unsupported", settings?.voiceId.orEmpty())
        }
        speed.text = if (current == null) ui.s("audio_reading_speed") else ui.s("audio_reading_speed_value", settings?.speed ?: 1.0)
        voice.isEnabled = editable
        speed.isEnabled = editable
        reset.isEnabled = editable
    }

    private fun voiceLabel(voice: LocalVoice): String = when (voice.id) {
        "zh-CN-local-3" -> ui.s("audio_reading_voice_zh_female_one")
        "zh-CN-local-20" -> ui.s("audio_reading_voice_zh_female_two")
        "zh-CN-local-58" -> ui.s("audio_reading_voice_zh_male_one")
        "zh-CN-local-80" -> ui.s("audio_reading_voice_zh_male_two")
        "en-US-local-0" -> ui.s("audio_reading_voice_en_female_one")
        "en-US-local-1" -> ui.s("audio_reading_voice_en_female_two")
        else -> voice.label
    }

    private fun selectVoice() {
        val current = snapshot ?: return
        if (busy) return
        val settings = current.reading[language]
        val selected = runCatching { VoiceCatalog.select(language, settings?.voiceId ?: "") }.getOrNull()
        val choices = VoiceCatalog.voices.filter { it.language == language }
        ui.choose(ui.s("audio_reading_choose_voice"), choices.map { voiceLabel(it) }, choices.indexOfFirst { it.id == selected?.id }, ui.s("audio_reading_cancel")) { index ->
            request(AudioSettingsCommand.ConfigureReading(language, choices[index].id, settings?.speed ?: 1.0))
        }
    }

    private fun selectSpeed() {
        val current = snapshot ?: return
        if (busy) return
        val settings = current.reading[language]
        val voiceId = settings?.voiceId?.takeIf { it.isNotEmpty() } ?: VoiceCatalog.select(language, "").id
        val speeds = listOf(.75, 1.0, 1.25, 1.5)
        ui.choose(ui.s("audio_reading_choose_speed"), speeds.map { ui.s("audio_reading_speed_option", it) }, speeds.indexOf(settings?.speed ?: 1.0), ui.s("audio_reading_cancel")) { index ->
            request(AudioSettingsCommand.ConfigureReading(language, voiceId, speeds[index]))
        }
    }

    private fun request(command: AudioSettingsCommand) {
        if (busy || isFinishing || isDestroyed) return
        busy = true
        failure = null
        notice = ui.s(if (command === AudioSettingsCommand.Read) "audio_reading_loading" else "audio_reading_saving")
        render()
        io.execute {
            try {
                val next = AudioSettings.execute(applicationContext, command)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    busy = false
                    snapshot = next
                    notice = ui.s(if (command === AudioSettingsCommand.Read) "audio_reading_refreshed" else "audio_reading_saved")
                    render()
                }
            } catch (error: AudioSettingsFailure) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    busy = false
                    snapshot = null
                    failure = error
                    notice = ui.s("audio_reading_retry_notice")
                    render()
                }
            }
        }
    }

    override fun onSaveInstanceState(state: Bundle) {
        state.putString("language", language)
        super.onSaveInstanceState(state)
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }
}
