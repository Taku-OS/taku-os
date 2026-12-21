// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONObject

/** Stands in for the Android-bound translation owner: the provider test checks only who reaches it. */
internal object TranslationSettings {
    val requests = mutableListOf<String>()
    fun execute(context: Context, request: JSONObject): JSONObject {
        requests.add(request.toString())
        return JSONObject().put("translation", request.getString("action"))
    }
}
