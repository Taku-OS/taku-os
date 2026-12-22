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

/**
 * Video and call translation settings, the floating entry and the session itself, for Taku Agent's
 * Settings › Voice and for Agents (`content://org.agentos.audio.open-access` `settings` with these
 * actions). The session still lives in [MediaTranslationController]; this is its one settings owner, and
 * [TranslationPages] orders every page edit with session start.
 *
 * - `readTranslation {}`: both pages, the launchable apps, the floating entry and the session.
 * - `configureTranslation {page, …fields}`: changes some fields of `video` or `call`; the reply is a read.
 * - `startTranslation {page}`, `stopTranslation {}`, `setTranslationOverlay {enabled}`.
 */
internal object TranslationSettings {
    private val LANGUAGES = TranslationPages.LANGUAGES
    private val LOCAL_LANGUAGES = setOf("en-US", "zh-CN")
    private const val FILE = "translation-settings"
    @Volatile private var owner: TranslationPages? = null

    /** The one page owner for this process, over the `translation-settings` preferences. */
    private fun pages(context: Context): TranslationPages = owner ?: synchronized(this) {
        owner ?: TranslationPages(object : TranslationPages.Store {
            override fun read(call: Boolean) = prefs(context).getString(key(call), null)?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: legacy(context, call)
            override fun write(call: Boolean, page: JSONObject) = prefs(context).edit().putString(key(call), page.toString()).commit()
        }).also { owner = it }
    }

    fun execute(context: Context, request: JSONObject): JSONObject {
        val action = request.optString("action")
        val allowed = when (action) {
            "readTranslation", "stopTranslation" -> setOf("action")
            "startTranslation" -> setOf("action", "page")
            "setTranslationOverlay" -> setOf("action", "enabled")
            "configureTranslation" -> setOf("action", "page") + (TranslationPages.FIELDS[request.optString("page")] ?: invalid())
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
        val falModel = falModel()
        val video = pages(context).load(false, falModel)
        val call = pages(context).load(true, falModel)
        val snapshot = MediaTranslationController.snapshot()
        val apps = JSONArray()
        for ((pkg, label) in apps(context)) apps.put(JSONObject().put("package", pkg).put("label", label))
        return JSONObject()
            .put("video", video.json(false).put("voices", voices(video.profileId, video.targetLanguage)))
            .put("call", call.json(true).put("voices", voices(call.profileId, call.targetLanguage))
                .put("outgoingVoices", voices(call.outgoingProfileId, call.language)))
            .put("languages", JSONArray(LANGUAGES))
            .put("profiles", JSONObject().put("video", JSONArray(TranslationPages.VIDEO_PROFILES)).put("call", JSONArray(TranslationPages.CALL_PROFILES)))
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

    /** The fal model chosen in Settings › Voice: what an unsaved page's model follows on read, edit and start alike. */
    private fun falModel(): String? =
        runCatching { EngineConfig.control(JSONObject().put("op", "read")).optJSONObject("fal")?.optString("model") }.getOrNull()

    private fun configure(context: Context, request: JSONObject) {
        val call = page(request)
        // Both lookups are IPC, so they happen before the page owner takes its lock.
        val falModel = falModel()
        val apps = if (request.optString("target").isNotEmpty()) apps(context).mapTo(HashSet()) { it.first } else emptySet()
        pages(context).configure(call, request, falModel, apps) { MediaTranslationController.isActive() }
    }

    private fun start(context: Context, call: Boolean) {
        val falModel = falModel()
        val apps = apps(context).mapTo(HashSet()) { it.first }
        pages(context).start(call, falModel, { MediaTranslationController.isActive() }) { page -> launch(context, call, page, apps) }
    }

    /** Opens the session from [page] while the page owner holds edits off. */
    private fun launch(context: Context, call: Boolean, page: TranslationPages.Page, apps: Set<String>) {
        if (page.target.isEmpty() || page.target !in apps)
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
        val started = onMain { runCatching { MediaTranslationController.start(context, request) }.getOrDefault(false) }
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

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun key(call: Boolean) = if (call) "call" else "video"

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

    /**
     * The controller and its windows belong to the main thread; a provider call waits for it there. Work the
     * main thread has not reached in 10 s is cancelled before the caller hears `CONFIG_UNAVAILABLE` ([runQueued]).
     */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val main = Handler(Looper.getMainLooper())
        return runQueued({ main.post(it) }, 10_000, block)
    }

    private fun invalid(): Nothing = throw AudioSettings.failure("INVALID_ARGUMENT")
}
