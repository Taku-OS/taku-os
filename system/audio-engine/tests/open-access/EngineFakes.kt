// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stands in for the broker socket: records every forwarded request and answers with a settings
 * snapshot. Like the broker, configureLiveStandby and configureWake are patches: a field the request
 * carries replaces the stored one, every other stored field stays.
 */
class EngineConfig {
    companion object {
        val requests: MutableList<JSONObject> = java.util.Collections.synchronizedList(ArrayList<JSONObject>())
        @Volatile internal var standby = AudioLiveStandby()
        /** Runs when a request has reached the broker and is not applied yet: another client's write landing just before it. */
        var before: ((JSONObject) -> Unit)? = null
        @Synchronized fun control(request: JSONObject): JSONObject {
            before?.invoke(request)
            requests.add(JSONObject(request.toString()))
            RobotFakes.apply(request)
            if (request.optString("action") == "configureLiveStandby") {
                check(STANDBY.any(request::has)) { "the broker refuses a patch without a field" }
                standby = standby.copy(enabled = if (request.has("enabled")) request.getBoolean("enabled") else standby.enabled,
                    hotTimeoutSec = if (request.has("hotTimeoutSec")) request.getInt("hotTimeoutSec") else standby.hotTimeoutSec,
                    coldTimeoutSec = if (request.has("coldTimeoutSec")) request.getInt("coldTimeoutSec") else standby.coldTimeoutSec,
                    lockScreenWakeEnabled = if (request.has("lockScreenWakeEnabled")) request.getBoolean("lockScreenWakeEnabled") else standby.lockScreenWakeEnabled)
            }
            if (request.optString("action") == "selectLiveProvider") profile = request.getString("profileId")
            if (request.optString("action") == "configureWake") {
                check(WAKE.any(request::has)) { "the broker refuses a patch without a field" }
                standby = standby.copy(alwaysOnWake = if (request.has("alwaysOnWake")) request.getBoolean("alwaysOnWake") else standby.alwaysOnWake,
                    wakeMode = if (request.has("wakeMode")) request.getString("wakeMode") else standby.wakeMode,
                    keywords = if (request.has("keywords")) WakeKeywords.parse(request.getJSONArray("keywords"))!! else standby.keywords)
            }
            return JSONObject().put("enabled", true).put("audioEnabled", true).put("systemRevision", 1).put("audioRevision", requests.size)
                .put("reading", JSONObject()).put("dictation", JSONObject())
                .put("fal", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("model", "m")
                    .put("models", JSONArray()).put("realtimeAvailable", false).put("error", JSONObject.NULL))
                .put("live", JSONObject().put("profileId", profile).put("configured", true)
                    .put("gemini", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("error", JSONObject.NULL))
                    .put("standby", standby.toJson()).put("robot", RobotFakes.robot.toJson()))
        }
        /** The Live provider the broker has saved; `selectLiveProvider` changes it and nothing else. */
        var profile = AudioProfiles.LIVE_MOSS
        val STANDBY = listOf("enabled", "hotTimeoutSec", "coldTimeoutSec", "lockScreenWakeEnabled")
        val WAKE = listOf("alwaysOnWake", "wakeMode", "keywords")
    }
}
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
    /** The code arming fails with (the page is not in front, the phone is locked), or null. */
    var refuse: String? = null
    fun control(context: Context, enabled: Boolean) {
        if (enabled) refuse?.let { throw AudioFailure(it, "scripted") }
        onControl?.invoke(enabled)
        controlled.add(enabled); armed = enabled; state = if (enabled) "listening" else "off"
    }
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
