package org.agentos.assistant

import android.util.Log
import java.io.IOException
import org.json.JSONObject

/** The broker's ChatGPT sign-in start for Settings, the Home card and Agents, with one set of failure codes. */
internal object ChatGptLogin {
    private const val TAG = "TakuChatGptLogin"

    /** Starts a sign-in of [type]; [account] reads the broker's account view, where a failed attempt left its reason. */
    @JvmStatic
    fun start(type: String, account: () -> JSONObject) {
        try {
            TaskRequests.control("account/login/start", JSONObject().put("type", type))
        } catch (e: Exception) {
            Log.w(TAG, "login start refused: ${e.message}")
            throw IOException(when (e.message) {
                "execution active" -> "TASK_RUNNING"
                "account operation failed" -> runCatching(account).fold(::failureCode) { "ACCOUNT_UNAVAILABLE" }
                // Refused or unanswered before an attempt: the view can still hold an earlier sign-in's reason.
                else -> "LOGIN_UNAVAILABLE"
            })
        }
    }

    /** The code for a failed attempt's account [view]. */
    @JvmStatic
    fun failureCode(view: JSONObject): String = when (view.optString("failure")) {
        "network" -> "LOGIN_UNREACHABLE"
        "blocked" -> "LOGIN_BLOCKED"
        else -> "LOGIN_UNAVAILABLE"
    }
}
