// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Stands in for the broker socket: records every forwarded request and answers with a settings snapshot. */
class EngineConfig {
    companion object {
        val requests: MutableList<JSONObject> = java.util.Collections.synchronizedList(ArrayList<JSONObject>())
        @Volatile var provider = AudioProfiles.LIVE_MOSS
        /** Like the Broker: unset until configureLiveTalk stores it; the snapshot then publishes the default, true. */
        @Volatile var allowLockedReads: Boolean? = null
        @Synchronized fun control(request: JSONObject): JSONObject {
            requests.add(JSONObject(request.toString()))
            if (request.optString("action") == "selectLiveProvider") provider = request.getString("profileId")
            if (request.optString("action") == "configureLiveTalk") allowLockedReads = request.getBoolean("allowLockedReads")
            return JSONObject().put("enabled", true).put("audioEnabled", true).put("systemRevision", 1).put("audioRevision", requests.size)
                .put("reading", JSONObject()).put("dictation", JSONObject())
                .put("fal", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("model", "m")
                    .put("models", JSONArray()).put("realtimeAvailable", false).put("error", JSONObject.NULL))
                .put("live", JSONObject().put("profileId", provider).put("configured", true)
                    .put("gemini", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("error", JSONObject.NULL))
                    .put("allowLockedReads", allowLockedReads ?: true))
        }
    }
}
/** The real one asks the platform for its echo canceller; the `capabilities` read is not under test here. */
internal object AudioCapabilities { fun json(): JSONObject = JSONObject().put("schema", "taku.audio-capabilities/1") }
internal class DictationResolver(private val context: Context) {
    fun inspect(snapshot: JSONObject) = DictationSettingsView(null, null, null, null, true, null, emptyList())
}
internal fun DictationSettingsView.toJson(): JSONObject = JSONObject().put("isDefault", isDefault)
/** The CLI socket transport has its own tests; openFile is not exercised here. */
internal object AudioSocket { fun isCallerAuthorized(uid: Int) = false }
internal object AudioCliHost {
    fun attachPipe(context: Context, uid: Int): android.os.ParcelFileDescriptor = error("CLI attach not under test")
}
