package org.agentos.assistant

import android.content.SharedPreferences
import org.json.JSONObject
import java.io.IOException

/**
 * Which conversation is TAKU, the one persistent main conversation (Single Chat), kept here so every
 * entry reads the same answer: the chat, the Home bottom entry and the in-app side-key overlay send
 * TAKU's messages into it (BUG-0063), and agents read it with `manageAssistant mainThread/get`.
 *
 * Three states: never recorded (an older install; the chat then promotes a conversation), recorded
 * empty (TAKU was started afresh or never wrote: its next first message creates and claims a
 * thread), or a conversation ID. A recorded conversation that has since left the list (archived or
 * deleted) reads as never recorded.
 */
internal object MainThread {
    const val KEY = "main-thread"

    /** `{threadId: String | null}`: null when nothing usable is recorded, "" when TAKU has no thread yet. */
    @JvmStatic
    fun read(prefs: SharedPreferences): JSONObject {
        if (!prefs.contains(KEY)) return JSONObject().put("threadId", JSONObject.NULL)
        val id = prefs.getString(KEY, "").orEmpty()
        if (id.isEmpty()) return JSONObject().put("threadId", "")
        val rows = TaskRequests.control("thread/list", JSONObject()).optJSONArray("data")
        val listed = rows != null && (0 until rows.length()).any { rows.optJSONObject(it)?.optString("id") == id }
        return JSONObject().put("threadId", if (listed) id else JSONObject.NULL)
    }

    /** Records [threadId] ("" for none yet) as TAKU's conversation. */
    @JvmStatic
    fun write(prefs: SharedPreferences, threadId: String): JSONObject {
        if (threadId.isNotEmpty() && !AgentGatewayProtocol.isUuid(threadId)) throw IOException("INVALID_threadId")
        if (!prefs.edit().putString(KEY, threadId).commit()) throw IOException("SELECTION_SAVE_FAILED")
        return JSONObject().put("threadId", threadId)
    }
}
