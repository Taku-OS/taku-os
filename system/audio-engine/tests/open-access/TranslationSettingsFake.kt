// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONObject

/**
 * Stands in for the Android-bound translation owner: the provider test checks who reaches it. Like the
 * real controller it holds one shared session, and every reply carries it with the saved page.
 */
internal object TranslationSettings {
    val requests = mutableListOf<String>()
    var session: String? = null
    var target = ""
    fun execute(context: Context, request: JSONObject): JSONObject {
        requests.add(request.toString())
        when (request.getString("action")) {
            "startTranslation" -> session = request.getString("page")
            "stopTranslation" -> session = null
            "configureTranslation" -> target = request.optString("target", target)
        }
        return JSONObject().put("translation", request.getString("action"))
            .put("session", JSONObject().put("active", session != null).put("page", session ?: JSONObject.NULL))
            .put("video", JSONObject().put("target", target))
    }
}
