// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Android-free core of [TranslationSettings]: the saved `video` and `call` pages, partial edits and their
 * order with a session start. Every load, edit and start snapshot goes through one lock, so two overlapping
 * edits (Settings and an Agent) apply one after the other to the latest page, and an edit cannot slip in
 * between the idle check and the start. Callers fetch what needs IPC (the fal model, the installed apps)
 * before calling in; the lock never waits on another process or on the main thread.
 */
internal class TranslationPages(private val store: Store) {
    /** Where the pages live (SharedPreferences on the phone): the stored JSON of one page, or an empty object. */
    interface Store {
        fun read(call: Boolean): JSONObject
        fun write(call: Boolean, page: JSONObject): Boolean
    }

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

    private val lock = Any()
    /** A start has taken its page and is opening the session on the main thread: edits wait for the session. */
    private var starting = false

    /** The page as read, configured and started: an unsaved model follows the selected fal model ([falModel]). */
    fun load(call: Boolean, falModel: String?): Page = synchronized(lock) { parse(store.read(call), call, falModel) }

    /**
     * Applies the fields of [request] to the latest saved page and commits the whole page. [apps] are the
     * packages a new `target` may name (a start checks the saved one); [active] reports a running session.
     */
    fun configure(call: Boolean, request: JSONObject, falModel: String?, apps: Set<String>, active: () -> Boolean) = synchronized(lock) {
        if (starting || active()) throw AudioSettingsFailure("SESSION_ACTIVE", "Stop translation before changing its settings")
        val current = parse(store.read(call), call, falModel)
        fun text(key: String, fallback: String) = if (request.has(key)) request.opt(key) as? String ?: invalid() else fallback
        fun flag(key: String, fallback: Boolean) = if (request.has(key)) request.opt(key) as? Boolean ?: invalid() else fallback
        val profiles = if (call) CALL_PROFILES else VIDEO_PROFILES
        val target = text("target", current.target)
        if (request.has("target") && target.isNotEmpty() && target !in apps) throw AudioSettingsFailure("APP_NOT_FOUND", "Choose an installed app")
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
        val next = Page(target, language, targetLanguage, profileId, voiceId, speech, replace, outgoingProfileId, outgoingVoiceId)
        if (!store.write(call, next.json(call))) throw AudioSettings.failure("SETTINGS_NOT_SAVED")
    }

    /**
     * Takes the page a session starts from and runs [launch] with it, holding edits off until it returns.
     * Returns null without launching when a session is running or another start is under way.
     */
    fun <T> start(call: Boolean, falModel: String?, active: () -> Boolean, launch: (Page) -> T): T? {
        val page = synchronized(lock) {
            if (starting || active()) return null
            starting = true
            parse(store.read(call), call, falModel)
        }
        try {
            return launch(page)
        } finally {
            synchronized(lock) { starting = false }
        }
    }

    private fun parse(stored: JSONObject, call: Boolean, falModel: String?): Page {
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

    companion object {
        val LANGUAGES = listOf("en-US", "zh-CN", "ja-JP", "ko-KR")
        val VIDEO_PROFILES = listOf("fal-kotoba", "fal-grok", "local-hybrid", "fal-whisper")
        val CALL_PROFILES = listOf("fal-kotoba", "fal-grok", "local-hybrid")
        val FIELDS = mapOf(
            "video" to setOf("target", "language", "targetLanguage", "profileId", "voiceId", "speech", "replace"),
            "call" to setOf("target", "language", "targetLanguage", "profileId", "voiceId", "outgoingProfileId", "outgoingVoiceId"),
        )

        fun validVoice(profileId: String, language: String, id: String): Boolean = when (profileId) {
            "fal-grok" -> id in AudioProfiles.grokVoices
            "local-hybrid" -> id.isEmpty() || VoiceCatalog.voices.any { it.id == id && it.language == language }
            else -> id.isEmpty()
        }

        private fun invalid(): Nothing = throw AudioSettings.failure("INVALID_ARGUMENT")
    }
}

/**
 * Runs [block] through [post] (the main thread) and waits up to [timeoutMs] for it. Work still queued when
 * the wait ends is expired in the same step and never runs, so a caller told `CONFIG_UNAVAILABLE` never sees
 * a session start or stop afterwards. Work that has already begun is waited for and reports its real outcome.
 */
internal fun <T> runQueued(post: (Runnable) -> Unit, timeoutMs: Long, block: () -> T): T {
    val state = AtomicInteger(QUEUED)
    val done = CountDownLatch(1)
    var result: Result<T>? = null
    post(Runnable {
        if (!state.compareAndSet(QUEUED, RUNNING)) return@Runnable
        result = runCatching(block)
        done.countDown()
    })
    if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
        if (state.compareAndSet(QUEUED, EXPIRED)) throw AudioSettings.failure("CONFIG_UNAVAILABLE")
        done.await()
    }
    return result!!.getOrThrow()
}

private const val QUEUED = 0
private const val RUNNING = 1
private const val EXPIRED = 2
