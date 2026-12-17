// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Collections

internal data class AudioReadingSettings(val voiceId: String, val speed: Double)
internal data class AudioFalModel(val id: String, val name: String)
internal enum class AudioFalError { KEY_UNREADABLE, MODEL_UNREADABLE }
internal data class AudioFalSettings(
    val configured: Boolean,
    val masked: String?,
    val model: String,
    val models: List<AudioFalModel>,
    val error: AudioFalError?
)
internal enum class AudioLiveProvider(val profileId: String) {
    GROK(AudioProfiles.LIVE_GROK),
    GEMINI(AudioProfiles.LIVE_GEMINI),
    MOSS(AudioProfiles.LIVE_MOSS)
}
internal enum class AudioGeminiError { KEY_UNREADABLE }
internal data class AudioGeminiSettings(val configured: Boolean, val masked: String?, val error: AudioGeminiError?)
/**
 * [allowLockedReads]: while the phone is locked, Live Talk may still read task status, history and results
 * aloud. The Broker stores it (`liveTalk.allowLockedReads` in `audio-settings.json`, on when unset) and always
 * publishes a boolean; a snapshot without one reads as not allowed (see [AudioSettings.allowLockedReads]).
 */
internal data class AudioLiveSettings(val provider: AudioLiveProvider, val configured: Boolean, val gemini: AudioGeminiSettings,
    val moss: AudioGeminiSettings = AudioGeminiSettings(false, null, null), val allowLockedReads: Boolean)
/**
 * "Hey Taku": the saved setting (`wake` in `audio-settings.json`) and the engine's live runtime [state]
 * (`off`, `listening`, `paused`, `stopped`, `blocked`) with [blockedReason] when blocked.
 */
internal data class AudioWakeSettings(val enabled: Boolean, val allowWhenLocked: Boolean, val state: String, val blockedReason: String?)
internal data class AudioSettingsSnapshot(
    val enabled: Boolean,
    val audioEnabled: Boolean,
    val systemRevision: Long,
    val audioRevision: Long,
    val reading: Map<String, AudioReadingSettings>,
    val fal: AudioFalSettings,
    val live: AudioLiveSettings,
    val dictation: DictationSettingsView,
    val wake: AudioWakeSettings
) {
    fun toJson(): JSONObject {
        val profiles = JSONObject()
        for ((language, settings) in reading) profiles.put(language, JSONObject()
            .put("voiceId", settings.voiceId).put("speed", settings.speed))
        val models = JSONArray()
        for (model in fal.models) models.put(JSONObject().put("id", model.id).put("name", model.name))
        return JSONObject().put("enabled", enabled).put("audioEnabled", audioEnabled)
            .put("systemRevision", systemRevision).put("audioRevision", audioRevision).put("reading", profiles)
            .put("dictation", JSONObject().put(DICTATION_SCOPE, dictation.toJson()))
            .put("fal", JSONObject().put("configured", fal.configured).put("masked", fal.masked ?: JSONObject.NULL)
                .put("model", fal.model).put("models", models).put("realtimeAvailable", false)
                .put("error", fal.error?.name ?: JSONObject.NULL))
            .put("live", JSONObject().put("configured", live.configured).put("profileId", live.provider.profileId)
                .put("allowLockedReads", live.allowLockedReads)
                .put("gemini", JSONObject().put("configured", live.gemini.configured)
                    .put("masked", live.gemini.masked ?: JSONObject.NULL).put("error", live.gemini.error?.name ?: JSONObject.NULL))
                .put("moss", JSONObject().put("configured", live.moss.configured)
                    .put("masked", live.moss.masked ?: JSONObject.NULL).put("error", live.moss.error?.name ?: JSONObject.NULL)))
            .put("wake", JSONObject().put("enabled", wake.enabled).put("allowWhenLocked", wake.allowWhenLocked)
                .put("state", wake.state).put("blockedReason", wake.blockedReason ?: JSONObject.NULL))
    }
}

internal sealed class AudioSettingsCommand {
    /** Saves, replaces or removes a provider key: trusted callers only, never a Permission Center grant. */
    open val isCredential: Boolean get() = false
    /**
     * Loosens a user privacy choice: picking the Live provider (which cloud hears the user's audio and can see
     * a shared screen), turning locked reads on, or turning "Hey Taku" listening on, allowing it while locked
     * or resuming it. Trusted callers and the Taku Audio page only; an app with a `taku.control` grant may only
     * tighten these (turn locked reads or listening off, pause or stop listening).
     */
    open val isUserPrivacy: Boolean get() = false
    object Read : AudioSettingsCommand()
    class SaveFalKey(private val key: String) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key) }
        override fun toString() = "SaveFalKey([redacted])"
    }
    object RemoveFalKey : AudioSettingsCommand() { override val isCredential get() = true }
    data class SelectFalModel(val model: String) : AudioSettingsCommand()
    class SaveLiveKey(private val key: String) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key) }
        override fun toString() = "SaveLiveKey([redacted])"
    }
    object RemoveLiveKey : AudioSettingsCommand() { override val isCredential get() = true }
    class SaveMossKey(private val key: String) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key) }
        override fun toString() = "SaveMossKey([redacted])"
    }
    object RemoveMossKey : AudioSettingsCommand() { override val isCredential get() = true }
    data class SelectLiveProvider(val provider: AudioLiveProvider) : AudioSettingsCommand() {
        override val isUserPrivacy get() = true
    }
    data class SetAudioEnabled(val enabled: Boolean) : AudioSettingsCommand()
    data class ConfigureLiveTalk(val allowLockedReads: Boolean) : AudioSettingsCommand() {
        override val isUserPrivacy get() = allowLockedReads
    }
    /** At least one field is set. Turning listening on also ends a Stop or Pause. */
    data class ConfigureWake(val enabled: Boolean?, val allowWhenLocked: Boolean?) : AudioSettingsCommand() {
        override val isUserPrivacy get() = enabled == true || allowWhenLocked == true
    }
    /** The notification's Pause, Resume and Stop; engine runtime state, not a saved setting. */
    data class WakeControl(val mode: String) : AudioSettingsCommand() {
        override val isUserPrivacy get() = mode == "resume"
    }
    /** Writes only the fields that are set; the rest keep their saved values. At least one is set. */
    data class ConfigureReading(val language: String, val voiceId: String? = null, val speed: Double? = null) : AudioSettingsCommand() {
        init { require(voiceId != null || speed != null) }
    }
    data class ResetReading(val language: String) : AudioSettingsCommand()
    /**
     * Writes only the fields that are set; the rest keep their saved values. [fallback] wraps the
     * fallback so "no fallback" (a null profile) differs from "unchanged" (no wrapper).
     */
    data class ConfigureDictation(
        val scope: String,
        val primaryProfileId: String? = null,
        val fallback: DictationFallback? = null,
        val language: String? = null
    ) : AudioSettingsCommand() {
        init { require(primaryProfileId != null || fallback != null || language != null) }
    }
    data class DictationFallback(val profileId: String?)
    data class ResetDictation(val scope: String) : AudioSettingsCommand()
}

internal class AudioSettingsFailure(val code: String, message: String) : Exception(message)

internal object AudioSettings {
    fun decode(arg: String?): AudioSettingsCommand {
        try {
            if (arg == null) invalid()
            val tokens = JSONTokener(arg)
            val request = tokens.nextValue() as? JSONObject ?: invalid()
            if (tokens.nextClean() != '\u0000') invalid()
            val action = string(request, "action")
            val fields = when (action) {
                "read", "removeFalKey", "removeLiveKey", "removeMossKey" -> setOf("action")
                "saveFalKey", "saveLiveKey", "saveMossKey" -> setOf("action", "key")
                "selectFalModel" -> setOf("action", "model")
                "selectLiveProvider" -> setOf("action", "profileId")
                "setAudioEnabled" -> setOf("action", "enabled")
                "configureLiveTalk" -> setOf("action", "allowLockedReads")
                "configureWake" -> setOf("action") + request.keys().asSequence().filter { it in WAKE_FIELDS }.toSet()
                "wakeControl" -> setOf("action", "mode")
                "configureReading" -> setOf("action", "language", "voiceId", "speed")
                "resetReading" -> setOf("action", "language")
                "configureDictation" -> setOf("action", "scope", "primaryProfileId", "fallbackProfileId", "language")
                "resetDictation" -> setOf("action", "scope")
                else -> throw failure("UNSUPPORTED_OPERATION")
            }
            // Configure actions name only the fields they change, at least one of them.
            val optional = when (action) {
                "configureReading" -> setOf("voiceId", "speed")
                "configureDictation" -> setOf("primaryProfileId", "fallbackProfileId", "language")
                else -> emptySet()
            }
            val keys = request.keys().asSequence().toSet()
            if (!fields.containsAll(keys) || !keys.containsAll(fields - optional)) invalid()
            if (optional.isNotEmpty() && keys.none { it in optional }) invalid()
            if (action == "configureWake" && fields.size == 1) invalid()
            return when (action) {
                "read" -> AudioSettingsCommand.Read
                "saveFalKey" -> AudioSettingsCommand.SaveFalKey(string(request, "key"))
                "removeFalKey" -> AudioSettingsCommand.RemoveFalKey
                "selectFalModel" -> AudioSettingsCommand.SelectFalModel(string(request, "model"))
                "saveLiveKey" -> AudioSettingsCommand.SaveLiveKey(string(request, "key"))
                "removeLiveKey" -> AudioSettingsCommand.RemoveLiveKey
                "saveMossKey" -> AudioSettingsCommand.SaveMossKey(string(request, "key"))
                "removeMossKey" -> AudioSettingsCommand.RemoveMossKey
                "selectLiveProvider" -> AudioSettingsCommand.SelectLiveProvider(liveProvider(string(request, "profileId")) ?: invalid())
                "setAudioEnabled" -> AudioSettingsCommand.SetAudioEnabled(request.opt("enabled") as? Boolean ?: invalid())
                "configureLiveTalk" -> AudioSettingsCommand.ConfigureLiveTalk(request.opt("allowLockedReads") as? Boolean ?: invalid())
                "configureWake" -> AudioSettingsCommand.ConfigureWake(
                    if (request.has("enabled")) request.opt("enabled") as? Boolean ?: invalid() else null,
                    if (request.has("allowWhenLocked")) request.opt("allowWhenLocked") as? Boolean ?: invalid() else null)
                "wakeControl" -> AudioSettingsCommand.WakeControl(string(request, "mode").takeIf { it in WAKE_MODES } ?: invalid())
                "configureReading" -> {
                    val speed = if (request.has("speed")) (request.opt("speed") as? Number)?.toDouble() ?: invalid() else null
                    if (speed?.isFinite() == false) invalid()
                    AudioSettingsCommand.ConfigureReading(
                        string(request, "language"), if (request.has("voiceId")) string(request, "voiceId") else null, speed
                    )
                }
                "configureDictation" -> {
                    val fallback = when {
                        !request.has("fallbackProfileId") -> null
                        request.isNull("fallbackProfileId") -> AudioSettingsCommand.DictationFallback(null)
                        else -> AudioSettingsCommand.DictationFallback(string(request, "fallbackProfileId"))
                    }
                    AudioSettingsCommand.ConfigureDictation(
                        string(request, "scope"),
                        if (request.has("primaryProfileId")) string(request, "primaryProfileId") else null,
                        fallback,
                        if (request.has("language")) string(request, "language") else null
                    )
                }
                "resetDictation" -> AudioSettingsCommand.ResetDictation(string(request, "scope"))
                else -> AudioSettingsCommand.ResetReading(string(request, "language"))
            }
        } catch (error: AudioSettingsFailure) {
            throw error
        } catch (_: Exception) {
            invalid()
        }
    }

    fun execute(context: Context, command: AudioSettingsCommand): AudioSettingsSnapshot {
        try {
            if (command is AudioSettingsCommand.WakeControl) {
                WakeRuntime.control(context, command.mode)
                return snapshot(EngineConfig.control(JSONObject().put("op", "settings").put("action", "read")), context)
            }
            val request = encode(command).put("op", "settings")
            val value = EngineConfig.control(request)
            if (command is AudioSettingsCommand.ConfigureWake) WakeRuntime.configured(context, command.enabled, WakeSetting.from(value))
            return snapshot(value, context)
        } catch (error: AudioSettingsFailure) {
            throw error
        } catch (error: AudioFailure) {
            throw failure(error.code)
        } catch (_: Exception) {
            throw failure("CONFIG_UNAVAILABLE")
        }
    }

    fun failure(code: String): AudioSettingsFailure = when (code) {
        "INVALID_ARGUMENT" -> AudioSettingsFailure(code, "Invalid settings parameters. Check and retry")
        "UNSUPPORTED_OPERATION" -> AudioSettingsFailure(code, "This audio settings operation is not supported")
        "PROVIDER_NOT_CONFIGURED" -> AudioSettingsFailure(code, "First add or save your fal Key again in Taku Audio")
        "SETTINGS_UNREADABLE" -> AudioSettingsFailure(code, "Saved audio settings cannot be read. Select them again in Taku Audio")
        "UNSUPPORTED_LANGUAGE" -> AudioSettingsFailure(code, "The recognition language is not supported. Select Chinese or English")
        "SETTINGS_NOT_SAVED" -> AudioSettingsFailure(code, "Could not confirm settings were saved. Refresh to check the current state")
        else -> AudioSettingsFailure("CONFIG_UNAVAILABLE", "Audio configuration service temporarily unavailable. Refresh and retry")
    }

    private fun encode(command: AudioSettingsCommand): JSONObject = JSONObject().apply {
        when (command) {
            AudioSettingsCommand.Read -> put("action", "read")
            is AudioSettingsCommand.SaveFalKey -> { put("action", "saveFalKey"); command.addKey(this) }
            AudioSettingsCommand.RemoveFalKey -> put("action", "removeFalKey")
            is AudioSettingsCommand.SelectFalModel -> put("action", "selectFalModel").put("model", command.model)
            is AudioSettingsCommand.SaveLiveKey -> { put("action", "saveLiveKey"); command.addKey(this) }
            AudioSettingsCommand.RemoveLiveKey -> put("action", "removeLiveKey")
            is AudioSettingsCommand.SaveMossKey -> { put("action", "saveMossKey"); command.addKey(this) }
            AudioSettingsCommand.RemoveMossKey -> put("action", "removeMossKey")
            is AudioSettingsCommand.SelectLiveProvider -> put("action", "selectLiveProvider").put("profileId", command.provider.profileId)
            is AudioSettingsCommand.SetAudioEnabled -> put("action", "setAudioEnabled").put("enabled", command.enabled)
            is AudioSettingsCommand.ConfigureLiveTalk -> put("action", "configureLiveTalk").put("allowLockedReads", command.allowLockedReads)
            is AudioSettingsCommand.ConfigureWake -> {
                put("action", "configureWake")
                command.enabled?.let { put("enabled", it) }
                command.allowWhenLocked?.let { put("allowWhenLocked", it) }
            }
            is AudioSettingsCommand.WakeControl -> error("wakeControl is engine runtime state")
            is AudioSettingsCommand.ConfigureReading -> {
                put("action", "configureReading").put("language", command.language)
                command.voiceId?.let { put("voiceId", it) }
                command.speed?.let { put("speed", it) }
            }
            is AudioSettingsCommand.ResetReading -> put("action", "resetReading").put("language", command.language)
            is AudioSettingsCommand.ConfigureDictation -> {
                put("action", "configureDictation").put("scope", command.scope)
                command.primaryProfileId?.let { put("primaryProfileId", it) }
                command.fallback?.let { put("fallbackProfileId", it.profileId ?: JSONObject.NULL) }
                command.language?.let { put("language", it) }
            }
            is AudioSettingsCommand.ResetDictation -> put("action", "resetDictation").put("scope", command.scope)
        }
    }

    private fun snapshot(value: JSONObject, context: Context): AudioSettingsSnapshot {
        fun boolean(objectValue: JSONObject, key: String) = objectValue.get(key) as? Boolean ?: error("Invalid settings state")
        fun text(objectValue: JSONObject, key: String) = objectValue.get(key) as? String ?: error("Invalid settings state")
        fun revision(key: String): Long {
            val number = value.get(key)
            check(number is Int || number is Long)
            return (number as Number).toLong().also { check(it >= 0) }
        }
        val profiles = value.getJSONObject("reading")
        val reading = linkedMapOf<String, AudioReadingSettings>()
        for (language in profiles.keys()) {
            val profile = profiles.getJSONObject(language)
            val speed = profile.get("speed") as? Number ?: error("Invalid reading state")
            check(speed.toDouble().isFinite())
            reading[language] = AudioReadingSettings(text(profile, "voiceId"), speed.toDouble())
        }
        val fal = value.getJSONObject("fal")
        val entries = fal.getJSONArray("models")
        val models = ArrayList<AudioFalModel>(entries.length())
        for (index in 0 until entries.length()) {
            val model = entries.getJSONObject(index)
            models.add(AudioFalModel(text(model, "id"), text(model, "name")))
        }
        check(!boolean(fal, "realtimeAvailable"))
        val masked = if (fal.isNull("masked")) null else text(fal, "masked")
        val falError = if (fal.isNull("error")) null else AudioFalError.valueOf(text(fal, "error"))
        val live = value.getJSONObject("live")
        val provider = liveProvider(text(live, "profileId")) ?: error("Invalid Live Talk provider")
        val gemini = live.getJSONObject("gemini")
        val geminiMasked = if (gemini.isNull("masked")) null else text(gemini, "masked")
        val geminiError = if (gemini.isNull("error")) null else AudioGeminiError.valueOf(text(gemini, "error"))
        val moss = live.optJSONObject("moss")
        val mossSettings = if (moss == null) AudioGeminiSettings(false, null, null) else AudioGeminiSettings(boolean(moss, "configured"),
            if (moss.isNull("masked")) null else text(moss, "masked"),
            if (moss.isNull("error")) null else AudioGeminiError.valueOf(text(moss, "error")))
        // The Broker always publishes a boolean; one that is missing reads as not allowed, and any other
        // value than a boolean is an unreadable state.
        val allowLockedReads = if (live.has("allowLockedReads")) boolean(live, "allowLockedReads") else false
        val wake = value.getJSONObject("wake")
        val setting = WakeSetting(boolean(wake, "enabled"), boolean(wake, "allowWhenLocked"),
            boolean(value, "enabled") && boolean(value, "audioEnabled"))
        val status = WakeRuntime.status(context, setting)
        return AudioSettingsSnapshot(boolean(value, "enabled"), boolean(value, "audioEnabled"),
            revision("systemRevision"), revision("audioRevision"), Collections.unmodifiableMap(reading),
            AudioFalSettings(boolean(fal, "configured"), masked, text(fal, "model"), Collections.unmodifiableList(models), falError),
            AudioLiveSettings(provider, boolean(live, "configured"), AudioGeminiSettings(boolean(gemini, "configured"), geminiMasked, geminiError), mossSettings,
                allowLockedReads),
            DictationResolver(context).inspect(value),
            AudioWakeSettings(setting.enabled, setting.allowWhenLocked, status.state, status.blockedReason))
    }

    /**
     * Whether Live Talk may read task status, history and results while the phone is locked, from the engine's
     * subscribed settings [snapshot]: only a published `live.allowLockedReads` of `true` allows it. The Broker
     * always publishes a boolean (on unless the user turned it off), so no snapshot, no value or a value that
     * is not a boolean means the snapshot is unusable, and the privacy switch refuses. The Agent gateway and
     * Taku Agent read the published field with this same rule.
     */
    fun allowLockedReads(snapshot: JSONObject?): Boolean = snapshot?.optJSONObject("live")?.opt("allowLockedReads") == true

    private val WAKE_FIELDS = setOf("enabled", "allowWhenLocked")
    private val WAKE_MODES = setOf("pause", "resume", "stop")

    private fun liveProvider(profileId: String): AudioLiveProvider? = AudioLiveProvider.entries.firstOrNull { it.profileId == profileId }

    private fun string(request: JSONObject, key: String): String = request.opt(key) as? String ?: invalid()
    private fun invalid(): Nothing = throw failure("INVALID_ARGUMENT")
}
