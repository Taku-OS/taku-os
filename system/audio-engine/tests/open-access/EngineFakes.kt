// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Stands in for the broker socket: records every forwarded request and answers with a settings snapshot. */
class EngineConfig {
    companion object {
        val requests: MutableList<JSONObject> = java.util.Collections.synchronizedList(ArrayList<JSONObject>())
        @Volatile internal var standby = AudioLiveStandby()
        @Synchronized fun control(request: JSONObject): JSONObject {
            requests.add(JSONObject(request.toString()))
            if (request.optString("action") == "configureWake")
                standby = standby.copy(alwaysOnWake = request.getBoolean("alwaysOnWake"), wakeMode = request.getString("wakeMode"),
                    keywords = WakeKeywords.parse(request.getJSONArray("keywords"))!!)
            return JSONObject().put("enabled", true).put("audioEnabled", true).put("systemRevision", 1).put("audioRevision", requests.size)
                .put("reading", JSONObject()).put("dictation", JSONObject())
                .put("fal", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("model", "m")
                    .put("models", JSONArray()).put("realtimeAvailable", false).put("error", JSONObject.NULL))
                .put("live", JSONObject().put("profileId", AudioProfiles.LIVE_MOSS).put("configured", true)
                    .put("gemini", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("error", JSONObject.NULL))
                    .put("standby", standby.toJson()))
        }
    }
}
/** The real one asks the platform for its echo canceller; the `capabilities` read is not under test here. */
internal object AudioCapabilities { fun json(): JSONObject = JSONObject().put("schema", "taku.audio-capabilities/1") }
/** Arming needs the real service and notification; this host test covers the settings boundary only. */
internal object AlwaysOnWake {
    var armed = false
    var state = "off"
    var controlled: MutableList<Boolean> = java.util.Collections.synchronizedList(ArrayList<Boolean>())
    /** Lets a test hold or fail the service step after the preference is saved. */
    @Volatile var onControl: ((Boolean) -> Unit)? = null
    fun effectiveState(enabled: Boolean) = if (enabled) "listening" else "off"
    fun locked(context: Context) = false
    fun visible(context: Context) = true
    fun requireForeground() {}
    fun pauseResume(context: Context, pause: Boolean) { state = if (pause) "paused" else "listening" }
    fun control(context: Context, enabled: Boolean) { onControl?.invoke(enabled); controlled.add(enabled); armed = enabled; state = if (enabled) "listening" else "off" }
}
internal class DictationResolver(private val context: Context) {
    fun inspect(snapshot: JSONObject) = DictationSettingsView(null, null, null, null, true, null, emptyList())
}
internal fun DictationSettingsView.toJson(): JSONObject = JSONObject().put("isDefault", isDefault)
/** The real transition log is file backed and has its own test; here only the provider's routing to it is checked. */
class LiveTransitionLog {
    fun read(): org.json.JSONObject = org.json.JSONObject().put("transitions", org.json.JSONArray())
    companion object { fun shared(context: Context) = LiveTransitionLog() }
}
/** The CLI socket transport has its own tests; openFile is not exercised here. */
internal object AudioSocket { fun isCallerAuthorized(uid: Int) = false }
internal object AudioCliHost {
    fun attachPipe(context: Context, uid: Int): android.os.ParcelFileDescriptor = error("CLI attach not under test")
}
