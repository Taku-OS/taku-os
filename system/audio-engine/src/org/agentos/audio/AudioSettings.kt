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
internal enum class AudioGeminiError { KEY_UNREADABLE }
internal data class AudioGeminiSettings(val configured: Boolean, val masked: String?, val error: AudioGeminiError?)
/** The user's own model server: an address in their own network, a model name, and a [key] for a server that asks for one. */
internal data class AudioLocalModelSettings(val configured: Boolean, val endpoint: String?, val model: String?, val key: AudioGeminiSettings)
/**
 * [allowLockedReads]: while the phone is locked, Live Talk may still read task status, history and results
 * aloud. The Broker stores it (`liveTalk.allowLockedReads` in `audio-settings.json`, on when unset) and always
 * publishes a boolean; a snapshot without one reads as not allowed (see [AudioSettings.allowLockedReads]).
 */
internal data class AudioLiveSettings(
    /** As it was saved, also when this build does not know it; [profile] is null then. */
    val profileId: String, val configured: Boolean, val gemini: AudioGeminiSettings,
    val moss: AudioGeminiSettings, val qwen: AudioGeminiSettings, val qwenWorkspace: String?, val local: AudioLocalModelSettings,
    /** Whether this phone holds a ChatGPT login that Skydive can use, whatever the main assistant runs on. */
    val chatgptLiveSignedIn: Boolean, val configuredProfiles: Set<String>, val allowLockedReads: Boolean) {
    val profile: LiveProfile? get() = AudioProfiles.live(profileId)
}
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
            .put("live", JSONObject().put("configured", live.configured).put("profileId", live.profileId)
                .put("error", if (live.profile == null) "UNSUPPORTED_PROFILE" else JSONObject.NULL)
                .put("allowLockedReads", live.allowLockedReads)
                .put("gemini", key(live.gemini)).put("moss", key(live.moss))
                .put("qwen", key(live.qwen).put("workspace", live.qwenWorkspace ?: JSONObject.NULL))
                .put("local", JSONObject().put("configured", live.local.configured).put("endpoint", live.local.endpoint ?: JSONObject.NULL)
                    .put("model", live.local.model ?: JSONObject.NULL).put("key", key(live.local.key)))
                .put("chatgptLiveSignedIn", live.chatgptLiveSignedIn)
                .put("profiles", JSONArray().apply {
                    for (profile in AudioProfiles.liveProfiles) put(profile.toJson().put("configured", profile.id in live.configuredProfiles))
                }))
            .put("wake", JSONObject().put("enabled", wake.enabled).put("allowWhenLocked", wake.allowWhenLocked)
                .put("state", wake.state).put("blockedReason", wake.blockedReason ?: JSONObject.NULL))
            // The on-phone reading voices, so a settings page can offer them for each `reading` language.
            .put("localVoices", JSONArray().apply {
                for (voice in VoiceCatalog.voices) put(JSONObject().put("id", voice.id).put("language", voice.language).put("label", voice.label))
            })
    }

    private fun key(settings: AudioGeminiSettings) = JSONObject().put("configured", settings.configured)
        .put("masked", settings.masked ?: JSONObject.NULL).put("error", settings.error?.name ?: JSONObject.NULL)
}

/** What a caller may know about a Live model before it opens a call. */
internal fun LiveProfile.toJson(): JSONObject = JSONObject().put("profileId", id).put("modelId", modelId).put("endpointRef", endpointRef)
    .put("account", account).put("processing", processing).put("capabilities", JSONArray(capabilities.sorted().map { it.id }))

internal sealed class AudioSettingsCommand {
    /** Saves, replaces or removes a provider key: trusted callers only, never a Permission Center grant. */
    open val isCredential: Boolean get() = false
    /**
     * Loosens a user privacy choice: picking the Live provider (which cloud hears the user's audio and can see
     * a shared screen), changing or removing the address of the user's own model server, turning locked reads on, or turning "Hey Taku" listening on, allowing it while locked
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
    class SaveQwenKey(private val key: String, private val workspace: String?) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key); workspace?.let { request.put("workspace", it) } }
        override fun toString() = "SaveQwenKey([redacted])"
    }
    object RemoveQwenKey : AudioSettingsCommand() { override val isCredential get() = true }
    /** Decides which computer hears the user once `local` is selected. */
    data class SaveLocalEndpoint(val endpoint: String, val model: String) : AudioSettingsCommand() {
        override val isUserPrivacy get() = true
    }
    object RemoveLocalEndpoint : AudioSettingsCommand() { override val isUserPrivacy get() = true }
    /** [expectedEndpoint] is the address the user typed the key for; the Broker refuses it once the server has another. */
    class SaveLocalKey(private val key: String, private val expectedEndpoint: String) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key).put("expectedEndpoint", expectedEndpoint) }
        override fun toString() = "SaveLocalKey([redacted])"
    }
    object RemoveLocalKey : AudioSettingsCommand() { override val isCredential get() = true }
    data class SelectLiveProvider(val profile: LiveProfile) : AudioSettingsCommand() {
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
    data class ConfigureReading(val language: String, val voiceId: String, val speed: Double) : AudioSettingsCommand()
    data class ResetReading(val language: String) : AudioSettingsCommand()
    data class ConfigureDictation(
        val scope: String,
        val primaryProfileId: String,
        val fallbackProfileId: String?,
        val language: String
    ) : AudioSettingsCommand()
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
                "read", "removeFalKey", "removeLiveKey", "removeMossKey", "removeQwenKey", "removeLocalEndpoint", "removeLocalKey" -> setOf("action")
                "saveFalKey", "saveLiveKey", "saveMossKey" -> setOf("action", "key")
                "saveLocalKey" -> setOf("action", "key", "expectedEndpoint")
                "saveQwenKey" -> setOf("action", "key") + if (request.has("workspace")) setOf("workspace") else emptySet()
                "saveLocalEndpoint" -> setOf("action", "endpoint", "model")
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
            if (request.keys().asSequence().toSet() != fields) invalid()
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
                "saveQwenKey" -> AudioSettingsCommand.SaveQwenKey(string(request, "key"), if (request.has("workspace")) string(request, "workspace") else null)
                "removeQwenKey" -> AudioSettingsCommand.RemoveQwenKey
                "saveLocalEndpoint" -> AudioSettingsCommand.SaveLocalEndpoint(string(request, "endpoint"), string(request, "model"))
                "removeLocalEndpoint" -> AudioSettingsCommand.RemoveLocalEndpoint
                "saveLocalKey" -> AudioSettingsCommand.SaveLocalKey(string(request, "key"), string(request, "expectedEndpoint"))
                "removeLocalKey" -> AudioSettingsCommand.RemoveLocalKey
                "selectLiveProvider" -> AudioSettingsCommand.SelectLiveProvider(AudioProfiles.live(string(request, "profileId")) ?: invalid())
                "setAudioEnabled" -> AudioSettingsCommand.SetAudioEnabled(request.opt("enabled") as? Boolean ?: invalid())
                "configureLiveTalk" -> AudioSettingsCommand.ConfigureLiveTalk(request.opt("allowLockedReads") as? Boolean ?: invalid())
                "configureWake" -> AudioSettingsCommand.ConfigureWake(
                    if (request.has("enabled")) request.opt("enabled") as? Boolean ?: invalid() else null,
                    if (request.has("allowWhenLocked")) request.opt("allowWhenLocked") as? Boolean ?: invalid() else null)
                "wakeControl" -> AudioSettingsCommand.WakeControl(string(request, "mode").takeIf { it in WAKE_MODES } ?: invalid())
                "configureReading" -> {
                    val speed = (request.opt("speed") as? Number)?.toDouble() ?: invalid()
                    if (!speed.isFinite()) invalid()
                    AudioSettingsCommand.ConfigureReading(string(request, "language"), string(request, "voiceId"), speed)
                }
                "configureDictation" -> {
                    val fallback = if (request.isNull("fallbackProfileId")) null else string(request, "fallbackProfileId")
                    AudioSettingsCommand.ConfigureDictation(
                        string(request, "scope"), string(request, "primaryProfileId"), fallback, string(request, "language")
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
        "UNSUPPORTED_PROFILE" -> AudioSettingsFailure(code, "This version does not know the selected Live Talk model. Select one again in Taku Audio")
        "SETTINGS_UNREADABLE" -> AudioSettingsFailure(code, "Saved audio settings cannot be read. Select them again in Taku Audio")
        "UNSUPPORTED_LANGUAGE" -> AudioSettingsFailure(code, "The recognition language is not supported. Select Chinese or English")
        "SERVER_CHANGED" -> AudioSettingsFailure(code, "The address of the model server has changed. Check it and save the key again")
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
            is AudioSettingsCommand.SaveQwenKey -> { put("action", "saveQwenKey"); command.addKey(this) }
            AudioSettingsCommand.RemoveQwenKey -> put("action", "removeQwenKey")
            is AudioSettingsCommand.SaveLocalEndpoint -> put("action", "saveLocalEndpoint").put("endpoint", command.endpoint).put("model", command.model)
            AudioSettingsCommand.RemoveLocalEndpoint -> put("action", "removeLocalEndpoint")
            is AudioSettingsCommand.SaveLocalKey -> { put("action", "saveLocalKey"); command.addKey(this) }
            AudioSettingsCommand.RemoveLocalKey -> put("action", "removeLocalKey")
            is AudioSettingsCommand.SelectLiveProvider -> put("action", "selectLiveProvider").put("profileId", command.profile.id)
            is AudioSettingsCommand.SetAudioEnabled -> put("action", "setAudioEnabled").put("enabled", command.enabled)
            is AudioSettingsCommand.ConfigureLiveTalk -> put("action", "configureLiveTalk").put("allowLockedReads", command.allowLockedReads)
            is AudioSettingsCommand.ConfigureWake -> {
                put("action", "configureWake")
                command.enabled?.let { put("enabled", it) }
                command.allowWhenLocked?.let { put("allowWhenLocked", it) }
            }
            is AudioSettingsCommand.WakeControl -> error("wakeControl is engine runtime state")
            is AudioSettingsCommand.ConfigureReading -> put("action", "configureReading").put("language", command.language)
                .put("voiceId", command.voiceId).put("speed", command.speed)
            is AudioSettingsCommand.ResetReading -> put("action", "resetReading").put("language", command.language)
            is AudioSettingsCommand.ConfigureDictation -> put("action", "configureDictation")
                .put("scope", command.scope).put("primaryProfileId", command.primaryProfileId)
                .put("fallbackProfileId", command.fallbackProfileId ?: JSONObject.NULL).put("language", command.language)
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
        fun optional(objectValue: JSONObject, key: String) = if (objectValue.isNull(key)) null else text(objectValue, key)
        fun key(entry: JSONObject?): AudioGeminiSettings {
            if (entry == null) return AudioGeminiSettings(false, null, null)
            return AudioGeminiSettings(boolean(entry, "configured"), optional(entry, "masked"), optional(entry, "error")?.let(AudioGeminiError::valueOf))
        }
        val local = live.optJSONObject("local")?.let { AudioLocalModelSettings(boolean(it, "configured"), optional(it, "endpoint"), optional(it, "model"), key(it.optJSONObject("key"))) }
            ?: AudioLocalModelSettings(false, null, null, key(null))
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
            AudioLiveSettings(text(live, "profileId"), boolean(live, "configured"), key(live.optJSONObject("gemini")), key(live.optJSONObject("moss")), key(live.optJSONObject("qwen")),
                live.optJSONObject("qwen")?.let { optional(it, "workspace") }, local, live.opt("chatgptLiveSignedIn") == true,
                AudioProfiles.liveProfiles.filter { liveConfigured(value, it) }.mapTo(HashSet()) { it.id }, allowLockedReads),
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

    /** The Live model the user selected; null without a snapshot or when it names one this build does not know. */
    fun liveProfile(snapshot: JSONObject?): LiveProfile? = AudioProfiles.live(snapshot?.optJSONObject("live")?.opt("profileId") as? String)

    /** The ChatGPT sign-in a Skydive call is bound to, as the Broker names it; null while there is none. */
    fun skydiveAuthorization(snapshot: JSONObject?): String? = snapshot?.optJSONObject("live")?.opt("skydiveAuthorization") as? String

    /** Counts the changes of the user's own model server and of its key, as the Broker does; 0 without a snapshot. */
    fun localRevision(snapshot: JSONObject?): Long = snapshot?.optJSONObject("live")?.optLong("localRevision") ?: 0

    /** Whether the key, login or address [profile] needs is there. */
    fun liveConfigured(snapshot: JSONObject?, profile: LiveProfile): Boolean {
        val live = snapshot?.optJSONObject("live")
        return when (profile.account) {
            "fal" -> snapshot?.optJSONObject("fal")?.opt("configured") == true
            "chatgpt" -> live?.opt("chatgptLiveSignedIn") == true
            else -> live?.optJSONObject(profile.account)?.opt("configured") == true
        }
    }

    /**
     * The Live models whose calls cannot go on once [current] has become [next], each with the reason to end them:
     * `PROVIDER_REMOVED` when the key, login or address is gone, `PROVIDER_CHANGED` when Skydive's sign-in is another
     * one, or the user's own server or its key was changed, however alike it looks. A call never changes accounts,
     * however good the new one is, but a new call can start at once.
     */
    fun endedLive(current: JSONObject?, next: JSONObject): Map<String, String> {
        val changed = if (current == null) emptySet() else setOfNotNull(
            AudioProfiles.LIVE_SKYDIVE.takeIf { skydiveAuthorization(current) != skydiveAuthorization(next) },
            AudioProfiles.LIVE_LOCAL.takeIf { localRevision(current) != localRevision(next) })
        return AudioProfiles.liveProfiles.mapNotNull { profile ->
            when {
                !liveConfigured(next, profile) -> profile.id to "PROVIDER_REMOVED"
                profile.id in changed -> profile.id to "PROVIDER_CHANGED"
                else -> null
            }
        }.toMap()
    }

    private val WAKE_FIELDS = setOf("enabled", "allowWhenLocked")
    private val WAKE_MODES = setOf("pause", "resume", "stop")

    private fun string(request: JSONObject, key: String): String = request.opt(key) as? String ?: invalid()
    private fun invalid(): Nothing = throw failure("INVALID_ARGUMENT")
}
