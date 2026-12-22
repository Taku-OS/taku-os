// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/**
 * Which `settings` actions are video and call translation ([TranslationSettings]). The controller owns one
 * shared session with no caller identity, and every reply carries that session and the user's page choices,
 * so all of them (reads included) are for trusted callers only: a `taku.control` grant does not reach them.
 */
internal object TranslationAccess {
    val ACTIONS = setOf("readTranslation", "configureTranslation", "startTranslation", "stopTranslation", "setTranslationOverlay")

    /** The request when it is a translation action, else null (an ordinary [AudioSettings] action or not JSON). */
    fun request(arg: String?): JSONObject? = runCatching { JSONObject(arg ?: "") }.getOrNull()?.takeIf { it.opt("action") in ACTIONS }
}
