package org.agentos.assistant

import android.content.SharedPreferences
import java.util.UUID
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal object ComposerPreferences {
    /**
     * The chat's New task page before its first message creates a thread. Its draft has a slot of its own, under
     * an ID no thread has, apart from "", the draft TAKU's empty conversation and Home share.
     */
    const val NEW_TASK = "6e657774-6173-4b00-8000-000000000001"

    /** Whether [thread] is the draft slot of a conversation that has no thread yet: the only drafts that move into one. */
    fun isUnsent(thread: String) = thread.isEmpty() || thread == NEW_TASK

    fun key(thread: String, field: String) = "composer.$thread.$field"

    @JvmStatic
    fun get(prefs: SharedPreferences, thread: String, field: String, fallback: String): String =
        prefs.getString(key(thread, field), prefs.getString(field, fallback)) ?: fallback

    fun attachments(prefs: SharedPreferences, thread: String): JSONArray =
        readList(prefs, key(thread, "attachments"))

    /** Plugins attached to the next message, as `{id, name, tools}`; a missing key is none. */
    fun plugins(prefs: SharedPreferences, thread: String): JSONArray =
        readList(prefs, key(thread, "plugins"))

    /** The earlier item the next message quotes (`{id, kind, text, title?}`, [ComposerQuote]); a missing key is none. */
    fun quote(prefs: SharedPreferences, thread: String): JSONObject? = try {
        prefs.getString(key(thread, "quote"), null)?.let(::JSONObject)
    } catch (_: JSONException) {
        null
    }

    fun draftTextKey(thread: String) = "draft-$thread"
    fun draftRevisionKey(thread: String) = key(thread, "draftRevision")
    fun draftText(prefs: SharedPreferences, thread: String) = prefs.getString(draftTextKey(thread), "").orEmpty()
    fun draftRevision(prefs: SharedPreferences, thread: String) = prefs.getString(draftRevisionKey(thread), "").orEmpty()

    fun putDraftText(editor: SharedPreferences.Editor, thread: String, text: String) {
        editor.putString(draftTextKey(thread), text).putString(draftRevisionKey(thread), UUID.randomUUID().toString())
    }

    fun draft(prefs: SharedPreferences, thread: String) = ComposerDraft(
        thread, draftRevision(prefs, thread), draftText(prefs, thread), attachments(prefs, thread).toString(),
        plugins(prefs, thread).toString(), quote(prefs, thread)?.toString().orEmpty()
    )

    fun stashDraft(prefs: SharedPreferences, editor: SharedPreferences.Editor, draft: ComposerDraft) {
        val recovery = key(draft.thread, "failedDeliveries")
        val record = JSONObject().put("token", UUID.randomUUID().toString()).put("revision", draft.revision)
            .put("text", draft.text).put("attachments", JSONArray(draft.attachments)).put("status", "saved-draft")
        if (draft.plugins != "[]") record.put("plugins", JSONArray(draft.plugins))
        if (draft.quote.isNotEmpty()) record.put("quote", JSONObject(draft.quote))
        editor.putString(recovery, readList(prefs, recovery).put(record).toString())
    }

    private fun readList(prefs: SharedPreferences, key: String): JSONArray = try {
        JSONArray(prefs.getString(key, "[]") ?: "[]")
    } catch (_: JSONException) {
        JSONArray()
    }
}

internal data class ComposerDraft(val thread: String, val revision: String, val text: String, val attachments: String, val plugins: String = "[]",
                                   val quote: String = "") {
    val isEmpty: Boolean get() = text.isBlank() && attachments == "[]" && plugins == "[]" && quote.isEmpty()
    /** Nothing beyond the text: no attachment, plugin or quote. */
    val bare: Boolean get() = attachments == "[]" && plugins == "[]" && quote.isEmpty()
}
