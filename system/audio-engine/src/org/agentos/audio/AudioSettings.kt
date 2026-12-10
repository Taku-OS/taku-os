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
internal data class AudioLiveSettings(val provider: AudioLiveProvider, val configured: Boolean, val gemini: AudioGeminiSettings,
    val moss: AudioGeminiSettings = AudioGeminiSettings(false, null, null), val standby: AudioLiveStandby = AudioLiveStandby(),
    val robot: AudioRobotSettings = AudioRobotSettings())
internal data class AudioSettingsSnapshot(
    val enabled: Boolean,
    val audioEnabled: Boolean,
    val systemRevision: Long,
    val audioRevision: Long,
    val reading: Map<String, AudioReadingSettings>,
    val fal: AudioFalSettings,
    val live: AudioLiveSettings,
    val dictation: DictationSettingsView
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
                .put("gemini", JSONObject().put("configured", live.gemini.configured)
                    .put("masked", live.gemini.masked ?: JSONObject.NULL).put("error", live.gemini.error?.name ?: JSONObject.NULL))
                .put("moss", JSONObject().put("configured", live.moss.configured)
                    .put("masked", live.moss.masked ?: JSONObject.NULL).put("error", live.moss.error?.name ?: JSONObject.NULL))
                .put("standby", live.standby.toJson().put("alwaysOnState", AlwaysOnWake.effectiveState(live.standby.alwaysOnWake)))
                .put("robot", live.robot.toJson())
                .put("providers", AudioSettings.liveProviders()))
    }
}

internal sealed class AudioSettingsCommand {
    /** Saves, replaces or removes a provider key: trusted callers only, never a Permission Center grant. */
    open val isCredential: Boolean get() = false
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
    /**
     * Robot remote control for Live Talk, as a patch: only the fields that are not null are sent, and
     * the configuration service keeps the stored value of every other one (it merges and validates
     * under its own lock). At least one field is set. [endpoint] is already in the canonical form of
     * [RobotEndpoint.normalize]. The address decides where the pairing token is sent, so the
     * open-access provider lets only trusted callers send one that differs from the saved address;
     * `enabled` and `fps` are ordinary settings.
     */
    data class ConfigureLiveRobot(val enabled: Boolean? = null, val endpoint: String? = null, val fps: Int? = null) : AudioSettingsCommand()
    /** The robot gateway's pairing token: a credential like the provider keys. */
    class SaveRobotToken(private val key: String) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key) }
        override fun toString() = "SaveRobotToken([redacted])"
    }
    object RemoveRobotToken : AudioSettingsCommand() { override val isCredential get() = true }
    data class SelectLiveProvider(val provider: AudioLiveProvider) : AudioSettingsCommand()
    data class SetAudioEnabled(val enabled: Boolean) : AudioSettingsCommand()
    /**
     * Live Talk standby, as a patch like [ConfigureLiveRobot]: only the fields that are not null are
     * sent and the configuration service keeps the stored value of every other one. At least one is set.
     */
    data class ConfigureLiveStandby(val enabled: Boolean? = null, val hotTimeoutSec: Int? = null, val coldTimeoutSec: Int? = null,
        val lockScreenWakeEnabled: Boolean? = null) : AudioSettingsCommand()
    /**
     * Wake listening, as a patch of the same kind: [enabled] is `alwaysOnWake`, [mode] `wakeMode`, and
     * [keywords], when set, replaces the whole list. At least one is set.
     */
    data class ConfigureWake(val enabled: Boolean? = null, val mode: String? = null, val keywords: List<String>? = null) : AudioSettingsCommand()
    data class WakeControl(val mode: String) : AudioSettingsCommand()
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
    /**
     * `live.providers`: what each Live provider's driver supports, keyed by profile id, as the settings read
     * and `audio.capabilities` report it. It is [AudioProfiles.liveProviders] and nothing else, so the GUI,
     * an Agent and Live Talk read the same table the engine decides by.
     */
    fun liveProviders(): JSONObject = JSONObject().apply {
        for(provider in AudioProfiles.liveProviders.values) put(provider.profileId, JSONObject()
            .put("camera", provider.supportsCamera).put("screen", provider.supportsScreen).put("robot", provider.supportsRobot)
            .put("videoTransport", provider.videoTransport.wire).put("maxCameraFps", provider.maxCameraFps)
            .put("standby", provider.supportsStandby).put("engineReconnect", provider.engineReconnect).put("silentContext", provider.silentContext))
    }

    fun decode(arg: String?): AudioSettingsCommand {
        try {
            if (arg == null) invalid()
            val tokens = JSONTokener(arg)
            val request = tokens.nextValue() as? JSONObject ?: invalid()
            if (tokens.nextClean() != '\u0000') invalid()
            val action = string(request, "action")
            val fields = when (action) {
                "read", "removeFalKey", "removeLiveKey", "removeMossKey", "removeRobotToken" -> setOf("action")
                "saveFalKey", "saveLiveKey", "saveMossKey", "saveRobotToken" -> setOf("action", "key")
                "configureLiveRobot" -> setOf("action", "enabled", "endpoint", "fps")
                "selectFalModel" -> setOf("action", "model")
                "selectLiveProvider" -> setOf("action", "profileId")
                "wakeControl" -> setOf("action","mode")
                "configureWake" -> setOf("action", "alwaysOnWake", "wakeMode", "keywords")
                "configureLiveStandby" -> setOf("action", "enabled", "hotTimeoutSec", "coldTimeoutSec", "lockScreenWakeEnabled")
                "setAudioEnabled" -> setOf("action", "enabled")
                "configureReading" -> setOf("action", "language", "voiceId", "speed")
                "resetReading" -> setOf("action", "language")
                "configureDictation" -> setOf("action", "scope", "primaryProfileId", "fallbackProfileId", "language")
                "resetDictation" -> setOf("action", "scope")
                else -> throw failure("UNSUPPORTED_OPERATION")
            }
            val given = request.keys().asSequence().toSet()
            // These three are patches: any non-empty subset of their fields. Every other action takes exactly its fields.
            if (action in PATCHES) { if (!fields.containsAll(given) || given.size < 2) invalid() }
            else if (given != fields) invalid()
            return when (action) {
                "read" -> AudioSettingsCommand.Read
                "saveFalKey" -> AudioSettingsCommand.SaveFalKey(string(request, "key"))
                "removeFalKey" -> AudioSettingsCommand.RemoveFalKey
                "selectFalModel" -> AudioSettingsCommand.SelectFalModel(string(request, "model"))
                "saveLiveKey" -> AudioSettingsCommand.SaveLiveKey(string(request, "key"))
                "removeLiveKey" -> AudioSettingsCommand.RemoveLiveKey
                "saveMossKey" -> AudioSettingsCommand.SaveMossKey(string(request, "key"))
                "removeMossKey" -> AudioSettingsCommand.RemoveMossKey
                "saveRobotToken" -> robotToken(string(request, "key"))
                "removeRobotToken" -> AudioSettingsCommand.RemoveRobotToken
                // A field that is present has its exact type; null is not a way to leave one out.
                "configureLiveRobot" -> liveRobot(
                    if (request.has("enabled")) request.opt("enabled") as? Boolean ?: invalid() else null,
                    if (request.has("endpoint")) string(request, "endpoint") else null,
                    if (request.has("fps")) request.opt("fps") as? Int ?: invalid() else null)
                "selectLiveProvider" -> AudioSettingsCommand.SelectLiveProvider(liveProvider(string(request, "profileId")) ?: invalid())
                "setAudioEnabled" -> AudioSettingsCommand.SetAudioEnabled(request.opt("enabled") as? Boolean ?: invalid())
                "wakeControl" -> AudioSettingsCommand.WakeControl(string(request,"mode").takeIf { it in setOf("pause","resume") } ?: invalid())
                "configureWake" -> wake(
                    if (request.has("alwaysOnWake")) request.opt("alwaysOnWake") as? Boolean ?: invalid() else null,
                    if (request.has("wakeMode")) string(request, "wakeMode") else null,
                    if (request.has("keywords")) WakeKeywords.parse(request.optJSONArray("keywords")) ?: invalid() else null)
                "configureLiveStandby" -> liveStandby(
                    if (request.has("enabled")) request.opt("enabled") as? Boolean ?: invalid() else null,
                    if (request.has("hotTimeoutSec")) request.opt("hotTimeoutSec") as? Int ?: invalid() else null,
                    if (request.has("coldTimeoutSec")) request.opt("coldTimeoutSec") as? Int ?: invalid() else null,
                    if (request.has("lockScreenWakeEnabled")) request.opt("lockScreenWakeEnabled") as? Boolean ?: invalid() else null)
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

    /**
     * The robot settings command for the GUI and the Agent alike, carrying only the fields to change
     * (at least one): the address in canonical form ([RobotEndpoint.normalize]), 1 to 5 frames per
     * second, and no "on" together with an empty address. Whether "on" fits the address already
     * saved is the configuration service's decision, made on the merged settings.
     */
    fun liveRobot(enabled: Boolean? = null, endpoint: String? = null, fps: Int? = null): AudioSettingsCommand.ConfigureLiveRobot {
        if (enabled == null && endpoint == null && fps == null) invalid()
        val address = endpoint?.let { RobotEndpoint.normalize(it) ?: invalid() }
        if (fps != null && fps !in AudioRobotSettings.FPS_RANGE || enabled == true && address?.isEmpty() == true) invalid()
        return AudioSettingsCommand.ConfigureLiveRobot(enabled, address, fps)
    }

    /**
     * The standby command for the GUI and the Agent alike, carrying only the fields to change (at
     * least one). Each timeout is checked against its own range here; the configuration service
     * validates the merged settings.
     */
    fun liveStandby(enabled: Boolean? = null, hotTimeoutSec: Int? = null, coldTimeoutSec: Int? = null,
        lockScreenWakeEnabled: Boolean? = null): AudioSettingsCommand.ConfigureLiveStandby {
        if (enabled == null && hotTimeoutSec == null && coldTimeoutSec == null && lockScreenWakeEnabled == null) invalid()
        if (hotTimeoutSec != null && hotTimeoutSec !in AudioLiveStandby.HOT_RANGE || coldTimeoutSec != null && coldTimeoutSec !in AudioLiveStandby.COLD_RANGE) invalid()
        return AudioSettingsCommand.ConfigureLiveStandby(enabled, hotTimeoutSec, coldTimeoutSec, lockScreenWakeEnabled)
    }

    /**
     * The wake command for the GUI and the Agent alike, carrying only the fields to change (at least
     * one): the mode is `keyword` or `speech`, and the keywords are one or both presets, each once.
     */
    fun wake(enabled: Boolean? = null, mode: String? = null, keywords: List<String>? = null): AudioSettingsCommand.ConfigureWake {
        if (enabled == null && mode == null && keywords == null) invalid()
        if (mode != null && mode !in WAKE_MODES || keywords != null && WakeKeywords.parse(JSONArray(keywords)) != keywords) invalid()
        return AudioSettingsCommand.ConfigureWake(enabled, mode, keywords)
    }

    /** The robot token command for the GUI and the Agent alike: 1 to 256 visible ASCII characters. */
    fun robotToken(token: String): AudioSettingsCommand.SaveRobotToken =
        AudioSettingsCommand.SaveRobotToken(token.takeIf(RobotEndpoint::tokenValid) ?: invalid())

    fun execute(context: Context, command: AudioSettingsCommand): AudioSettingsSnapshot {
        try {
            if(command is AudioSettingsCommand.WakeControl) {
                if(!AlwaysOnWake.armed) throw failure("WAKE_NOT_ARMED")
                AlwaysOnWake.pauseResume(context,command.mode=="pause")
                return snapshot(EngineConfig.control(JSONObject().put("op","settings").put("action","read")),context)
            }
            if(command is AudioSettingsCommand.ConfigureWake) return synchronized(wakeWrites) { configureWake(context, command) }
            val result = snapshot(EngineConfig.control(encode(command).put("op", "settings")), context)
            // A session already running holds the old token in memory: it stops the robot and gives robot mode up.
            if(command is AudioSettingsCommand.SaveRobotToken || command === AudioSettingsCommand.RemoveRobotToken) RobotRemote.tokenChanged()
            return result
        } catch (error: AudioSettingsFailure) {
            throw error
        } catch (error: AudioFailure) {
            throw failure(error.code)
        } catch (_: Exception) {
            throw failure("CONFIG_UNAVAILABLE")
        }
    }

    /** Wake listening may be on only on an unlocked phone, with the microphone and notifications allowed, set from the open page or while already armed. */
    private fun wakeAllowed(context: Context) {
        if(AlwaysOnWake.locked(context)) throw failure("DEVICE_LOCKED")
        if(!AlwaysOnWake.visible(context)) throw failure("PERMISSION_DENIED")
        AlwaysOnWake.requireForeground()
    }

    // The GUI, the open-access provider and the service's own STOP all configure wake through here. One lock
    // orders each read -> save -> arm -> rollback, so a failed request only restores what it read itself and
    // never overwrites a later successful write. AlwaysOnWake.control only posts a service intent.
    // The rollback is still a patch of the fields this command changed: the lock orders this process only,
    // and the configuration service has other clients whose writes to the other fields must stay.
    private val wakeWrites = Any()

    /**
     * The service's own Stop (notification action): turns listening off and keeps the wake mode and keywords
     * saved at the moment it runs. It reads them under [wakeWrites], so a mode or keyword change saved by the
     * GUI or an Agent after Stop was tapped is never written back to an older value. Not a settings action.
     */
    fun stopWake(context: Context) {
        try {
            synchronized(wakeWrites) {
                val current = readStandby(context)
                // The switch alone: a writer outside this process keeps its mode and keywords too.
                if(current.alwaysOnWake) configureWake(context, wake(enabled = false))
            }
        } catch (error: AudioSettingsFailure) {
            throw error
        } catch (error: AudioFailure) {
            throw failure(error.code)
        } catch (_: Exception) {
            throw failure("CONFIG_UNAVAILABLE")
        }
    }

    private fun readStandby(context: Context): AudioLiveStandby =
        snapshot(EngineConfig.control(JSONObject().put("op","settings").put("action","read")), context).live.standby

    private fun configureWake(context: Context, command: AudioSettingsCommand.ConfigureWake): AudioSettingsSnapshot {
        if(command.enabled == true) wakeAllowed(context)
        // The stored wake settings before the change: what a failed arming goes back to, and whether a
        // patch that leaves `alwaysOnWake` out changes the mode or the keywords of a listener that is on.
        val previous = readStandby(context)
        if(command.enabled == null && previous.alwaysOnWake) wakeAllowed(context)
        val result = snapshot(EngineConfig.control(encode(command).put("op", "settings")), context)
        // The listener follows the merged setting, which is the command's own switch when it carries one.
        try { AlwaysOnWake.control(context, result.live.standby.alwaysOnWake) }
        catch(error: Exception) {
            // Only what this command changed goes back.
            EngineConfig.control(encode(AudioSettingsCommand.ConfigureWake(previous.alwaysOnWake.takeIf { command.enabled != null },
                previous.wakeMode.takeIf { command.mode != null }, previous.keywords.takeIf { command.keywords != null })).put("op","settings"))
            throw error
        }
        return result
    }

    fun failure(code: String): AudioSettingsFailure = when (code) {
        "WAKE_NOT_ARMED" -> AudioSettingsFailure(code, "Enable wake word listening first")
        "PERMISSION_DENIED" -> AudioSettingsFailure(code, "Allow microphone and notifications before enabling wake word")
        "FOREGROUND_REQUIRED" -> AudioSettingsFailure(code, "Open Taku Audio to enable wake word listening while it is visible")
        "DEVICE_LOCKED" -> AudioSettingsFailure(code, "Unlock before enabling wake word listening")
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
            is AudioSettingsCommand.SaveRobotToken -> { put("action", "saveRobotToken"); command.addKey(this) }
            AudioSettingsCommand.RemoveRobotToken -> put("action", "removeRobotToken")
            is AudioSettingsCommand.ConfigureLiveRobot -> {
                put("action", "configureLiveRobot")
                command.enabled?.let { put("enabled", it) }; command.endpoint?.let { put("endpoint", it) }; command.fps?.let { put("fps", it) }
            }
            is AudioSettingsCommand.SelectLiveProvider -> put("action", "selectLiveProvider").put("profileId", command.provider.profileId)
            is AudioSettingsCommand.SetAudioEnabled -> put("action", "setAudioEnabled").put("enabled", command.enabled)
            is AudioSettingsCommand.WakeControl -> error("WakeControl is service-local")
            is AudioSettingsCommand.ConfigureWake -> {
                put("action", "configureWake")
                command.enabled?.let { put("alwaysOnWake", it) }; command.mode?.let { put("wakeMode", it) }; command.keywords?.let { put("keywords", JSONArray(it)) }
            }
            is AudioSettingsCommand.ConfigureLiveStandby -> {
                put("action", "configureLiveStandby")
                command.enabled?.let { put("enabled", it) }; command.hotTimeoutSec?.let { put("hotTimeoutSec", it) }
                command.coldTimeoutSec?.let { put("coldTimeoutSec", it) }; command.lockScreenWakeEnabled?.let { put("lockScreenWakeEnabled", it) }
            }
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
        val provider = liveProvider(text(live, "profileId")) ?: error("Invalid Live Talk provider")
        val gemini = live.getJSONObject("gemini")
        val geminiMasked = if (gemini.isNull("masked")) null else text(gemini, "masked")
        val geminiError = if (gemini.isNull("error")) null else AudioGeminiError.valueOf(text(gemini, "error"))
        val moss = live.optJSONObject("moss")
        val mossSettings = if (moss == null) AudioGeminiSettings(false, null, null) else AudioGeminiSettings(boolean(moss, "configured"),
            if (moss.isNull("masked")) null else text(moss, "masked"),
            if (moss.isNull("error")) null else AudioGeminiError.valueOf(text(moss, "error")))
        return AudioSettingsSnapshot(boolean(value, "enabled"), boolean(value, "audioEnabled"),
            revision("systemRevision"), revision("audioRevision"), Collections.unmodifiableMap(reading),
            AudioFalSettings(boolean(fal, "configured"), masked, text(fal, "model"), Collections.unmodifiableList(models), falError),
            AudioLiveSettings(provider, boolean(live, "configured"), AudioGeminiSettings(boolean(gemini, "configured"), geminiMasked, geminiError), mossSettings,
                AudioLiveStandby.from(live.optJSONObject("standby")), AudioRobotSettings.from(live.optJSONObject("robot"))),
            DictationResolver(context).inspect(value))
    }

    private fun liveProvider(profileId: String): AudioLiveProvider? = AudioLiveProvider.entries.firstOrNull { it.profileId == profileId }

    private val PATCHES = setOf("configureLiveRobot", "configureLiveStandby", "configureWake")
    private val WAKE_MODES = setOf("keyword", "speech")
    private fun string(request: JSONObject, key: String): String = request.opt(key) as? String ?: invalid()
    private fun invalid(): Nothing = throw failure("INVALID_ARGUMENT")
}
