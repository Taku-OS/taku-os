// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Video and call translation settings, the floating entry and the session itself, for Taku Agent's
 * Settings › Voice and for Agents (`content://org.agentos.audio.open-access` `settings` with these
 * actions). The session still lives in [MediaTranslationController]; this is its one settings owner.
 *
 * - `readTranslation {}`: both pages, the launchable apps, the floating entry and the session.
 * - `configureTranslation {page, …fields}`: changes some fields of `video` or `call`; the reply is a read.
 * - `startTranslation {page}`, `stopTranslation {}`, `setTranslationOverlay {enabled}`.
 */
internal object TranslationSettings {
    val LANGUAGES = listOf("en-US", "zh-CN", "ja-JP", "ko-KR")
    val VIDEO_PROFILES = listOf("fal-kotoba", "fal-grok", "local-hybrid", "fal-whisper")
    val CALL_PROFILES = listOf("fal-kotoba", "fal-grok", "local-hybrid")
    private val LOCAL_LANGUAGES = setOf("en-US", "zh-CN")
    private const val FILE = "translation-settings"
    private val FIELDS = mapOf(
        "video" to setOf("target", "language", "targetLanguage", "profileId", "voiceId", "speech", "replace"),
        "call" to setOf("target", "language", "targetLanguage", "profileId", "voiceId", "outgoingProfileId", "outgoingVoiceId"),
    )

    data class Page(
        val target: String, val language: String, val targetLanguage: String, val profileId: String, val voiceId: String,
        val speech: Boolean, val replace: Boolean, val outgoingProfileId: String, val outgoingVoiceId: String,
    ) {
        fun json(call: Boolean): JSONObject = JSONObject().put("target", target).put("language", language)
            .put("targetLanguage", targetLanguage).put("profileId", profileId).put("voiceId", voiceId).apply {
                if (call) put("outgoingProfileId", outgoingProfileId).put("outgoingVoiceId", outgoingVoiceId)
                else put("speech", speech).put("replace", replace)
            }
    }

    fun execute(context: Context, request: JSONObject): JSONObject {
        val action = request.optString("action")
        val allowed = when (action) {
            "readTranslation", "stopTranslation" -> setOf("action")
            "startTranslation" -> setOf("action", "page")
            "setTranslationOverlay" -> setOf("action", "enabled")
            "configureTranslation" -> setOf("action", "page") + (FIELDS[request.optString("page")] ?: invalid())
            else -> throw AudioSettings.failure("UNSUPPORTED_OPERATION")
        }
        val keys = request.keys().asSequence().toSet()
        if (!allowed.containsAll(keys)) invalid()
        if (action == "configureTranslation" && keys.size <= 2) invalid()
        val ctx = context.applicationContext
        when (action) {
            "configureTranslation" -> configure(ctx, request)
            "startTranslation" -> start(ctx, page(request))
            "stopTranslation" -> onMain { MediaTranslationController.stop() }
            "setTranslationOverlay" -> overlay(ctx, request.opt("enabled") as? Boolean ?: invalid())
        }
        return read(ctx)
    }

    fun read(context: Context): JSONObject {
        val falModel = runCatching { EngineConfig.control(JSONObject().put("op", "read")).optJSONObject("fal")?.optString("model") }.getOrNull()
        val video = load(context, false, falModel)
        val call = load(context, true, falModel)
        val snapshot = MediaTranslationController.snapshot()
        val apps = JSONArray()
        for ((pkg, label) in apps(context)) apps.put(JSONObject().put("package", pkg).put("label", label))
        return JSONObject()
            .put("video", video.json(false).put("voices", voices(video.profileId, video.targetLanguage)))
            .put("call", call.json(true).put("voices", voices(call.profileId, call.targetLanguage))
                .put("outgoingVoices", voices(call.outgoingProfileId, call.language)))
            .put("languages", JSONArray(LANGUAGES))
            .put("profiles", JSONObject().put("video", JSONArray(VIDEO_PROFILES)).put("call", JSONArray(CALL_PROFILES)))
            .put("apps", apps)
            .put("overlay", JSONObject().put("enabled", OverlayPreference.enabled(context)).put("permitted", Settings.canDrawOverlays(context)))
            .put("session", JSONObject().put("active", snapshot.active).put("status", snapshot.status)
                .put("page", snapshot.request?.let { if (it.call) "call" else "video" } ?: JSONObject.NULL))
    }

    private fun page(request: JSONObject): Boolean = when (request.optString("page")) {
        "video" -> false
        "call" -> true
        else -> invalid()
    }

    private fun configure(context: Context, request: JSONObject) {
        if (MediaTranslationController.isActive()) throw AudioSettingsFailure("SESSION_ACTIVE", "Stop translation before changing its settings")
        val call = page(request)
        val current = load(context, call, null)
        fun text(key: String, fallback: String) = if (request.has(key)) request.opt(key) as? String ?: invalid() else fallback
        fun flag(key: String, fallback: Boolean) = if (request.has(key)) request.opt(key) as? Boolean ?: invalid() else fallback
        val profiles = if (call) CALL_PROFILES else VIDEO_PROFILES
        val target = text("target", current.target)
        if (target.isNotEmpty() && apps(context).none { it.first == target }) throw AudioSettingsFailure("APP_NOT_FOUND", "Choose an installed app")
        val language = text("language", current.language).also { if (it !in LANGUAGES) invalid() }
        val targetLanguage = text("targetLanguage", current.targetLanguage).also { if (it !in LANGUAGES) invalid() }
        val profileId = text("profileId", current.profileId).also { if (it !in profiles) invalid() }
        val outgoingProfileId = text("outgoingProfileId", current.outgoingProfileId).also { if (call && it !in CALL_PROFILES) invalid() }
        // A voice belongs to a model and a language; one that no longer fits goes back to the default.
        val voiceId = text("voiceId", current.voiceId).let { if (validVoice(profileId, targetLanguage, it)) it else if (request.has("voiceId")) invalid() else "" }
        val outgoingVoiceId = text("outgoingVoiceId", current.outgoingVoiceId)
            .let { if (!call || validVoice(outgoingProfileId, language, it)) it else if (request.has("outgoingVoiceId")) invalid() else "" }
        // Whisper gives captions only; replacing the original audio needs translated speech.
        val speech = !call && profileId != "fal-whisper" && flag("speech", current.speech)
        val replace = !call && speech && flag("replace", current.replace)
        save(context, call, Page(target, language, targetLanguage, profileId, voiceId, speech, replace, outgoingProfileId, outgoingVoiceId))
    }

    private fun start(context: Context, call: Boolean) {
        if (MediaTranslationController.isActive()) return
        val falModel = runCatching { EngineConfig.control(JSONObject().put("op", "read")).optJSONObject("fal")?.optString("model") }.getOrNull()
        val page = load(context, call, falModel)
        if (page.target.isEmpty() || apps(context).none { it.first == page.target })
            throw AudioSettingsFailure("APP_NOT_SET", "Choose the app to translate first")
        if (page.language == page.targetLanguage) throw AudioSettingsFailure("SAME_LANGUAGES", "Choose two different languages")
        val local = page.profileId == "local-hybrid" || call && page.outgoingProfileId == "local-hybrid"
        if (local && (page.language !in LOCAL_LANGUAGES || page.targetLanguage !in LOCAL_LANGUAGES))
            throw AudioSettingsFailure("UNSUPPORTED_LANGUAGE", "On-phone translation supports Chinese and English only")
        if (!Settings.canDrawOverlays(context)) throw AudioSettingsFailure("OVERLAY_PERMISSION_REQUIRED", "Allow Taku Audio to display over other apps")
        val label = string(context, when (page.profileId) {
            "fal-whisper" -> "media_model_whisper"
            "local-hybrid" -> "media_model_local"
            "fal-grok" -> "media_model_grok"
            else -> "media_model_kotoba"
        })
        val languageLabel = string(context, "media_language_" + page.targetLanguage.substringBefore('-'))
        val request = MediaTranslationController.Request(
            call = call, targetPackage = page.target, language = page.language, targetLanguage = page.targetLanguage,
            profileId = page.profileId, voiceId = page.voiceId,
            output = if (call || page.speech) "SPEECH" else "CAPTIONS",
            originalAudio = if (call || page.replace) "REPLACE" else "KEEP",
            outgoingProfileId = if (call) page.outgoingProfileId else "", outgoingVoiceId = if (call) page.outgoingVoiceId else "",
            providerLabel = label,
            title = if (call) string(context, "media_call_session_title") else string(context, "media_video_session_title", languageLabel),
        )
        var started = false
        onMain { started = runCatching { MediaTranslationController.start(context, request) }.getOrDefault(false) }
        if (!started && !MediaTranslationController.isActive())
            throw AudioSettingsFailure("TRANSLATION_NOT_STARTED", MediaTranslationController.snapshot().status.ifBlank { "Translation could not start" })
    }

    private fun overlay(context: Context, enabled: Boolean) {
        if (enabled) {
            if (!Settings.canDrawOverlays(context)) throw AudioSettingsFailure("OVERLAY_PERMISSION_REQUIRED", "Allow Taku Audio to display over other apps")
            OverlayPreference.set(context, true)
            runCatching { context.startService(Intent(context, TranslationOverlayService::class.java)) }
        } else onMain { MediaTranslationController.closeOverlay(context) }
    }

    /** Apps the translation can listen to: launchable or user-installed, without Taku Audio itself, by label. */
    private fun apps(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        return pm.getInstalledApplications(0).filter {
            it.uid != context.applicationInfo.uid && (pm.getLaunchIntentForPackage(it.packageName) != null || it.flags and ApplicationInfo.FLAG_SYSTEM == 0)
        }.map { it.packageName to pm.getApplicationLabel(it).toString() }.sortedBy { it.second.lowercase() }
    }

    private fun voices(profileId: String, language: String): JSONArray = JSONArray().apply {
        when (profileId) {
            "fal-grok" -> for ((id, label) in AudioProfiles.grokVoices) put(JSONObject().put("id", id).put("label", label))
            "local-hybrid" -> {
                put(JSONObject().put("id", "").put("label", "").put("followsReading", true))
                for (voice in VoiceCatalog.voices.filter { it.language == language }) put(JSONObject().put("id", voice.id).put("label", voice.label))
            }
            else -> put(JSONObject().put("id", "").put("label", ""))
        }
    }

    private fun validVoice(profileId: String, language: String, id: String): Boolean = when (profileId) {
        "fal-grok" -> id in AudioProfiles.grokVoices
        "local-hybrid" -> id.isEmpty() || VoiceCatalog.voices.any { it.id == id && it.language == language }
        else -> id.isEmpty()
    }

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun load(context: Context, call: Boolean, falModel: String?): Page {
        val stored = prefs(context).getString(if (call) "call" else "video", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: legacy(context, call)
        val profiles = if (call) CALL_PROFILES else VIDEO_PROFILES
        val fallbackProfile = AudioProfiles.defaultMedia(falModel, call).takeIf { it in profiles } ?: profiles[0]
        val profileId = stored.optString("profileId").takeIf { it in profiles } ?: fallbackProfile
        val language = stored.optString("language").takeIf { it in LANGUAGES } ?: "en-US"
        val targetLanguage = stored.optString("targetLanguage").takeIf { it in LANGUAGES } ?: "zh-CN"
        val outgoing = stored.optString("outgoingProfileId").takeIf { it in CALL_PROFILES } ?: CALL_PROFILES[0]
        val voiceId = stored.optString("voiceId").takeIf { validVoice(profileId, targetLanguage, it) } ?: ""
        val outgoingVoice = stored.optString("outgoingVoiceId").takeIf { validVoice(outgoing, language, it) } ?: ""
        val speech = !call && profileId != "fal-whisper" && stored.optBoolean("speech", false)
        return Page(stored.optString("target"), language, targetLanguage, profileId, voiceId, speech,
            speech && stored.optBoolean("replace", false), outgoing, outgoingVoice)
    }

    private fun save(context: Context, call: Boolean, page: Page) {
        if (!prefs(context).edit().putString(if (call) "call" else "video", page.json(call).toString()).commit())
            throw AudioSettings.failure("SETTINGS_NOT_SAVED")
    }

    /** The choices the old Taku Audio pages saved by list position, read once until a page is saved here. */
    private fun legacy(context: Context, call: Boolean): JSONObject {
        val old = context.getSharedPreferences(if (call) "MediaTranslationActivity" else "media-translation", Context.MODE_PRIVATE)
        if (!old.contains("target")) return JSONObject()
        val profiles = listOf("fal-kotoba", "fal-grok", "local-hybrid", "fal-whisper")
        val target = LANGUAGES.getOrNull(old.getInt("targetLanguage", 1)) ?: "zh-CN"
        val profile = profiles.getOrNull(old.getInt("profile", 0)) ?: "fal-kotoba"
        return JSONObject().put("target", old.getString("target", "") ?: "")
            .put("language", LANGUAGES.getOrNull(old.getInt("sourceLanguage", 0)) ?: "en-US").put("targetLanguage", target)
            .put("profileId", profile).put("voiceId", old.getString("voice-${profiles.indexOf(profile)}-$target", "") ?: "")
            .put("speech", old.getBoolean("speech", false)).put("replace", old.getBoolean("replace", false))
    }

    private fun string(context: Context, name: String, vararg args: Any): String {
        val id = context.resources.getIdentifier(name, "string", context.packageName)
        return if (id == 0) name else context.getString(id, *args)
    }

    /** The controller and its windows belong to the main thread; a provider call waits for it there. */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) { block(); return }
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        Handler(Looper.getMainLooper()).post { try { block() } catch (error: Throwable) { failure = error } finally { done.countDown() } }
        if (!done.await(10, TimeUnit.SECONDS)) throw AudioSettings.failure("CONFIG_UNAVAILABLE")
        failure?.let { throw it }
    }

    private fun invalid(): Nothing = throw AudioSettings.failure("INVALID_ARGUMENT")
}
