// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.Binder
import org.json.JSONArray
import org.json.JSONObject

/** Runs the real provider gate and AudioSettings decode for `settings` / configureWake / wakeControl, and the `live` views. */
fun main() {
    val context = android.content.Context()
    val provider = AudioOpenAccessProvider().apply { this.context = context }
    val pm = context.packageManager
    val permissions = context.contentResolver
    val thirdParty = 10_123
    val platform = 10_200
    pm.packages[thirdParty] = arrayOf("com.example.thirdparty")
    pm.packages[platform] = arrayOf("org.agentos.example")
    pm.platformSigned.add("org.agentos.example")

    fun call(uid: Int, arg: String?): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call("settings", arg, null).getString("result")!!)
    }
    fun wake(vararg pairs: Pair<String, Any>) =
        JSONObject().put("action", "configureWake").apply { pairs.forEach { (k, v) -> put(k, v) } }.toString()

    // An ordinary app without a taku.control grant is refused before anything reaches the broker.
    permissions.allowed = false
    var answer = call(thirdParty, wake("alwaysOnWake" to false, "wakeMode" to "speech", "keywords" to JSONArray(listOf("Hey Taku"))))
    check(!answer.getBoolean("ok") && answer.getString("code") == "PERMISSION_DENIED") { "unauthorized caller refused: $answer" }
    check(EngineConfig.requests.isEmpty()) { "refused call must not reach the broker" }
    check(permissions.checks.single().contains("\"scope\":\"taku.control\"") && permissions.checks.single().contains("\"uid\":$thirdParty")) {
        "permission center consulted for taku.control: ${permissions.checks}"
    }
    answer = call(thirdParty, JSONObject().put("action", "read").toString())
    check(answer.getString("code") == "PERMISSION_DENIED" && EngineConfig.requests.isEmpty()) { "read also gated" }

    // With the grant, configureWake forwards exactly wakeMode and keywords and returns live.standby.
    permissions.allowed = true
    answer = call(thirdParty, wake("alwaysOnWake" to false, "wakeMode" to "speech", "keywords" to JSONArray(listOf("嘿 Taku"))))
    check(answer.getBoolean("ok")) { "granted caller accepted: $answer" }
    val forwarded = EngineConfig.requests.last()
    check(forwarded.keySet() == setOf("op", "action", "alwaysOnWake", "wakeMode", "keywords")) { "only wake fields forwarded: $forwarded" }
    check(forwarded.getString("op") == "settings" && forwarded.getJSONArray("keywords").toString() == "[\"嘿 Taku\"]")
    val standby = answer.getJSONObject("result").getJSONObject("live").getJSONObject("standby")
    check(standby.getString("wakeMode") == "speech" && !standby.getBoolean("alwaysOnWake") && standby.getString("alwaysOnState") == "off") { "live.standby returned: $standby" }

    // Shell, system and platform-signed callers do not need the Permission Center.
    permissions.allowed = false
    permissions.checks.clear()
    for (uid in listOf(0, 1000, 2000, platform)) {
        answer = call(uid, wake("alwaysOnWake" to false, "wakeMode" to "keyword", "keywords" to JSONArray(WakeKeywords.defaults)))
        check(answer.getBoolean("ok")) { "trusted uid $uid accepted: $answer" }
    }
    check(permissions.checks.isEmpty()) { "trusted callers skip the Permission Center" }

    // Strict rules on the provider boundary; nothing invalid is forwarded.
    val before = EngineConfig.requests.size
    val keywords = JSONArray(listOf("Hey Taku"))
    val invalid = listOf(
        wake(), wake("alwaysOnWake" to false, "wakeMode" to "speech"), wake("keywords" to keywords),
        wake("wakeMode" to "speech", "keywords" to keywords), wake("alwaysOnWake" to "true", "wakeMode" to "speech", "keywords" to keywords), wake("alwaysOnWake" to false, "wakeMode" to "loud", "keywords" to keywords),
        wake("alwaysOnWake" to false, "wakeMode" to "speech", "keywords" to JSONArray()), wake("alwaysOnWake" to false, "wakeMode" to "speech", "keywords" to JSONArray(listOf("Hello"))),
        wake("alwaysOnWake" to false, "wakeMode" to "speech", "keywords" to JSONArray(listOf("Hey Taku", "Hey Taku"))),
        wake("alwaysOnWake" to false, "wakeMode" to "speech", "keywords" to keywords, "enabled" to true),
    )
    for (arg in invalid) {
        answer = call(2000, arg)
        check(answer.getString("code") == "INVALID_ARGUMENT") { "rejected $arg: $answer" }
    }
    for (action in listOf("configureLiveProactive")) {
        answer = call(2000, JSONObject().put("action", action).toString())
        check(answer.getString("code") == "UNSUPPORTED_OPERATION") { "removed action $action: $answer" }
    }
    check(EngineConfig.requests.size == before) { "invalid requests never reach the broker" }
    check(AudioSettings.decode(wake("alwaysOnWake" to false, "wakeMode" to "speech", "keywords" to keywords)) == AudioSettingsCommand.ConfigureWake(false, "speech", listOf("Hey Taku")))
    // Turning always-on wake on saves the preference, then arms the listener; wakeControl needs an armed listener.
    answer = call(2000, wake("alwaysOnWake" to true, "wakeMode" to "keyword", "keywords" to JSONArray(WakeKeywords.defaults)))
    check(answer.getBoolean("ok") && AlwaysOnWake.controlled.last() && EngineConfig.requests.last().getBoolean("alwaysOnWake")) { "arm: $answer" }
    answer = call(2000, JSONObject().put("action", "wakeControl").put("mode", "pause").toString())
    check(answer.getBoolean("ok") && AlwaysOnWake.state == "paused") { "pause: $answer" }
    check(call(2000, JSONObject().put("action", "wakeControl").put("mode", "stop").toString()).getString("code") == "INVALID_ARGUMENT") { "unknown wakeControl mode" }
    AlwaysOnWake.armed = false
    check(call(2000, JSONObject().put("action", "wakeControl").put("mode", "resume").toString()).getString("code") == "WAKE_NOT_ARMED") { "wakeControl without an armed listener" }
    println("PASS AudioOpenAccessProviderTest: configureWake and wakeControl are gated by taku.control and validated before the broker")

    // `live` / `ear`: the cold-standby listener counters, under the same caller rule; unknown views are refused.
    fun live(uid: Int, arg: String?): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call("live", arg, null).getString("result")!!)
    }
    EarDiagnostics.clear()
    EarDiagnostics.hit("always_on", true, 99L)
    permissions.allowed = false
    answer = live(thirdParty, "ear")
    check(!answer.getBoolean("ok") && answer.getString("code") == "PERMISSION_DENIED") { "ear needs taku.control: $answer" }
    permissions.allowed = true
    answer = live(thirdParty, "ear")
    check(answer.getBoolean("ok")) { "granted caller reads ear: $answer" }
    val ear = answer.getJSONObject("result")
    check(ear.getJSONObject("ear").getJSONObject("wake").getLong("hits") == 1L && ear.getJSONObject("wake").has("state")) { "ear counters and wake state: $ear" }
    check(live(2000, "transitions").getJSONObject("result").has("wake")) { "transitions view carries wake state" }
    for (arg in listOf(null, "", "counters")) check(live(2000, arg).getString("code") == "INVALID_ARGUMENT") { "unknown live view $arg" }
    println("PASS AudioOpenAccessProviderTest: live ear exposes wake front-end counters behind taku.control")

    // `preview`: the camera viewfinder. Live camera content, so a taku.control grant is not enough.
    fun surfaceExtras(surface: android.view.Surface?, width: Int, height: Int) = android.os.Bundle().apply {
        surface?.let { putParcelable("surface", it) }; putInt("width", width); putInt("height", height)
    }
    fun preview(uid: Int, arg: String?, extras: android.os.Bundle?): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call("preview", arg, extras).getString("result")!!)
    }
    permissions.allowed = true
    val refused = android.view.Surface()
    val refusedExtras = surfaceExtras(refused, 720, 1280)
    answer = preview(thirdParty, "attach", refusedExtras)
    check(answer.getString("code") == "PERMISSION_DENIED" && LiveViewfinder.attached.isEmpty()) { "granted app refused: $answer" }
    check(refusedExtras.reads == 0 && !refused.released) { "a refused caller's bundle is never unparcelled: ${refusedExtras.reads} reads" }
    check(preview(thirdParty, "detach", null).getString("code") == "PERMISSION_DENIED" && LiveViewfinder.detached == 0) { "detach is gated too" }
    for (uid in listOf(0, 1000, 2000, platform)) {
        val surface = android.view.Surface()
        answer = preview(uid, "attach", surfaceExtras(surface, 720, 1280))
        check(answer.getBoolean("ok") && answer.length() == 1 && LiveViewfinder.attached.last() == Triple(surface, 720, 1280) && !surface.released) { "uid $uid attaches: $answer" }
    }
    check(preview(platform, "detach", null).getBoolean("ok") && LiveViewfinder.detached == 1) { "detach reaches the viewfinder" }
    // No camera running: the engine's own answer is passed on and the surface is not kept.
    LiveViewfinder.code = "CAMERA_UNAVAILABLE"
    val unused = android.view.Surface()
    answer = preview(platform, "attach", surfaceExtras(unused, 720, 1280))
    check(!answer.getBoolean("ok") && answer.getString("code") == "CAMERA_UNAVAILABLE" && unused.released) { "camera off: $answer" }
    LiveViewfinder.code = null
    val attachedBefore = LiveViewfinder.attached.size
    val malformed = android.view.Surface()
    for ((arg, extras) in listOf<Pair<String?, android.os.Bundle?>>("attach" to null, "attach" to surfaceExtras(null, 720, 1280),
        "attach" to surfaceExtras(malformed, 0, 1280), "attach" to surfaceExtras(malformed, 720, 9000), "detach" to surfaceExtras(null, 1, 1),
        "start" to null, null to null))
        check(preview(2000, arg, extras).getString("code") == "INVALID_ARGUMENT") { "malformed preview $arg" }
    check(malformed.released && LiveViewfinder.attached.size == attachedBefore && LiveViewfinder.detached == 1) { "malformed calls never reach the viewfinder" }
    println("PASS AudioOpenAccessProviderTest: preview attach/detach limited to CLI and platform callers; camera-off and malformed calls refused")
}
