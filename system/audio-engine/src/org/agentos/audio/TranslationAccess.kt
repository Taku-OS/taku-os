// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/** Which `settings` actions are video and call translation ([TranslationSettings]) and which of them only trusted callers may send. */
internal object TranslationAccess {
    val ACTIONS = setOf("readTranslation", "configureTranslation", "startTranslation", "stopTranslation", "setTranslationOverlay")

    /** The request when it is a translation action, else null (an ordinary [AudioSettings] action or not JSON). */
    fun request(arg: String?): JSONObject? = runCatching { JSONObject(arg ?: "") }.getOrNull()?.takeIf { it.opt("action") in ACTIONS }

    /** Starting a session captures another app's audio and showing the entry draws over apps: trusted callers only. */
    fun isUserPrivacy(request: JSONObject): Boolean = when (request.optString("action")) {
        "startTranslation" -> true
        "setTranslationOverlay" -> request.opt("enabled") == true
        else -> false
    }
}
