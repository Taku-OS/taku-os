// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Stands in for the broker socket: records every forwarded request and answers with a settings snapshot. */
class EngineConfig {
    companion object {
        val requests = ArrayList<JSONObject>()
        internal var standby = AudioLiveStandby()
        fun control(request: JSONObject): JSONObject {
            requests.add(JSONObject(request.toString()))
            RobotFakes.apply(request)
            if (request.optString("action") == "configureLiveStandby")
                standby = standby.copy(enabled = request.getBoolean("enabled"), hotTimeoutSec = request.getInt("hotTimeoutSec"),
                    coldTimeoutSec = request.getInt("coldTimeoutSec"), lockScreenWakeEnabled = request.getBoolean("lockScreenWakeEnabled"))
            if (request.optString("action") == "configureWake")
                standby = standby.copy(alwaysOnWake = request.getBoolean("alwaysOnWake"), wakeMode = request.getString("wakeMode"),
                    keywords = WakeKeywords.parse(request.getJSONArray("keywords"))!!)
            return JSONObject().put("enabled", true).put("audioEnabled", true).put("systemRevision", 1).put("audioRevision", requests.size)
                .put("reading", JSONObject()).put("dictation", JSONObject())
                .put("fal", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("model", "m")
                    .put("models", JSONArray()).put("realtimeAvailable", false).put("error", JSONObject.NULL))
                .put("live", JSONObject().put("profileId", AudioProfiles.LIVE_MOSS).put("configured", true)
                    .put("gemini", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("error", JSONObject.NULL))
                    .put("standby", standby.toJson()).put("robot", RobotFakes.robot.toJson()))
        }
    }
}
/** Arming needs the real service and notification; this host test covers the settings boundary only. */
internal object AlwaysOnWake {
    var armed = false
    var state = "off"
    var controlled = ArrayList<Boolean>()
    fun effectiveState(enabled: Boolean) = if (enabled) "listening" else "off"
    fun locked(context: Context) = false
    fun visible(context: Context) = true
    fun requireForeground() {}
    fun pauseResume(context: Context, pause: Boolean) { state = if (pause) "paused" else "listening" }
    fun control(context: Context, enabled: Boolean) { controlled.add(enabled); armed = enabled; state = if (enabled) "listening" else "off" }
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
/** The CLI socket transport has its own tests; openFile is not exercised here. The rule is the real one. */
internal object AudioSocket { fun isCallerAuthorized(uid: Int) = uid == 0 || uid == 2000 }
/** The camera pipeline needs a device; this records what the provider hands to the viewfinder. */
internal object LiveViewfinder {
    var code: String? = null
    val attached = ArrayList<Triple<android.view.Surface, Int, Int>>()
    var detached = 0
    fun attach(surface: android.view.Surface, width: Int, height: Int): String? {
        if (code != null) { surface.release(); return code }
        attached.add(Triple(surface, width, height)); return null
    }
    fun detach() { detached++ }
}
internal object AudioCliHost {
    fun attachPipe(context: Context, uid: Int): android.os.ParcelFileDescriptor = error("CLI attach not under test")
}
