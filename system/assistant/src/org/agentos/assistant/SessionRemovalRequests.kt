package org.agentos.assistant

import org.json.JSONObject
import java.io.IOException

/** `sessions/removals` as the broker takes it. The broker can be older than this app, which is also updated on its own. */
internal object SessionRemovalRequests {
    @JvmStatic
    @Throws(Exception::class)
    fun exchange(input: JSONObject): JSONObject {
        val request = JSONObject(input.toString()).put("op", "sessionRemovals")
        // An older broker ignores `requireIdle` and would archive over running work, so the condition is part of the action.
        val idle = request.has("requireIdle") && idleRequired(request)
        request.remove("requireIdle")
        if (idle) request.put("action", "submitIdle")
        try {
            return NativeClient.exchange(request)
        } catch (failure: IOException) {
            if (idle && failure.message == "UNKNOWN_SESSION_REMOVAL_ACTION") throw IOException("SESSION_IDLE_UNCONFIRMED")
            throw failure
        }
    }

    private fun idleRequired(request: JSONObject): Boolean {
        val required = request.opt("requireIdle") as? Boolean
        if (required == null || request.optString("action") != "submit" || request.optString("target") != "archive")
            throw IOException("INVALID_ARGUMENT")
        return required
    }
}
