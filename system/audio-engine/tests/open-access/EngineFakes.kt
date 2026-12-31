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
        @Volatile var qwen = false
        @Volatile var localKey = false
        /** Like the Broker: unset until configureLiveTalk stores it; the snapshot then publishes the default, true. */
        @Volatile var allowLockedReads: Boolean? = null
        /** The broker's `wake` setting, defaults off and allowed when locked. */
        @Volatile var wakeEnabled = false
        @Volatile var wakeWhenLocked = true
        /** The Broker refuses the next requests with this code. */
        @Volatile var refusal: String? = null
        @Synchronized fun control(request: JSONObject): JSONObject {
            requests.add(JSONObject(request.toString()))
            refusal?.let { throw AudioFailure(it, "refused") }
            if (request.optString("action") == "selectLiveProvider") provider = request.getString("profileId")
            if (request.optString("action") == "configureLiveTalk") allowLockedReads = request.getBoolean("allowLockedReads")
            if (request.optString("action") == "configureWake") {
                if (request.has("enabled")) wakeEnabled = request.getBoolean("enabled")
                if (request.has("allowWhenLocked")) wakeWhenLocked = request.getBoolean("allowWhenLocked")
            }
            if (request.optString("action") == "saveQwenKey") qwen = true
            if (request.optString("action") == "removeQwenKey") qwen = false
            if (request.optString("action") == "saveLocalKey") localKey = true
            if (request.optString("action") == "removeLocalKey") localKey = false
            return JSONObject().put("enabled", true).put("audioEnabled", true).put("systemRevision", 1).put("audioRevision", requests.size)
                .put("reading", JSONObject()).put("dictation", JSONObject())
                .put("fal", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("model", "m")
                    .put("models", JSONArray()).put("realtimeAvailable", false).put("error", JSONObject.NULL))
                .put("live", JSONObject().put("skydiveAuthorization", "broker:1").put("profileId", provider).put("configured", true)
                    .put("gemini", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("error", JSONObject.NULL))
                    .put("qwen", JSONObject().put("configured", qwen).put("masked", JSONObject.NULL).put("error", JSONObject.NULL).put("workspace", JSONObject.NULL))
                    .put("local", JSONObject().put("configured", false).put("endpoint", JSONObject.NULL).put("model", JSONObject.NULL)
                        .put("key", JSONObject().put("configured", localKey).put("masked", JSONObject.NULL).put("error", JSONObject.NULL)))
                    .put("chatgptLiveSignedIn", true)
                    .put("allowLockedReads", allowLockedReads ?: true))
                .put("wake", JSONObject().put("enabled", wakeEnabled).put("allowWhenLocked", wakeWhenLocked))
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
/**
 * The engine's runtime side of "Hey Taku" needs the service, the microphone and device-protected storage;
 * this host test covers the settings boundary: what reaches it and the state it reports.
 */
internal object WakeRuntime {
    val controls: MutableList<String> = java.util.Collections.synchronizedList(ArrayList<String>())
    @Volatile var stopped = false
    @Volatile var paused = false
    fun status(context: Context, setting: WakeSetting): WakeStatus =
        WakePolicy.status(WakeConditions(setting.enabled, setting.allowWhenLocked, stopped, paused, voiceEnabled = setting.voiceEnabled, armed = true, setupReady = true))
    fun control(context: Context, mode: String) {
        controls.add(mode)
        when (mode) { "pause" -> paused = true; "resume" -> paused = false; "stop" -> { stopped = true; paused = false } }
    }
    fun configured(context: Context, enabled: Boolean?, setting: WakeSetting?) { if (enabled == true) { stopped = false; paused = false } }
}
