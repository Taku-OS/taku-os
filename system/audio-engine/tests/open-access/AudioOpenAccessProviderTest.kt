// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.Binder
import org.json.JSONObject

/** Runs the real provider gate and AudioSettings decode for `settings`, and checks that removed methods and actions are refused. */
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

    fun call(uid: Int, arg: String?, method: String = "settings"): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call(method, arg, null).getString("result")!!)
    }
    fun select(profileId: Any) = JSONObject().put("action", "selectLiveProvider").put("profileId", profileId).toString()

    // An ordinary app without a taku.control grant is refused before anything reaches the broker.
    permissions.allowed = false
    var answer = call(thirdParty, select(AudioProfiles.LIVE_GEMINI))
    check(!answer.getBoolean("ok") && answer.getString("code") == "PERMISSION_DENIED") { "unauthorized caller refused: $answer" }
    check(EngineConfig.requests.isEmpty()) { "refused call must not reach the broker" }
    check(permissions.checks.single().contains("\"scope\":\"taku.control\"") && permissions.checks.single().contains("\"uid\":$thirdParty")) {
        "permission center consulted for taku.control: ${permissions.checks}"
    }
    answer = call(thirdParty, JSONObject().put("action", "read").toString())
    check(answer.getString("code") == "PERMISSION_DENIED" && EngineConfig.requests.isEmpty()) { "read also gated" }

    // With the grant, a setting is forwarded with exactly its fields and the snapshot comes back.
    permissions.allowed = true
    answer = call(thirdParty, select(AudioProfiles.LIVE_GEMINI))
    check(answer.getBoolean("ok")) { "granted caller accepted: $answer" }
    val forwarded = EngineConfig.requests.last()
    check(forwarded.keySet() == setOf("op", "action", "profileId") && forwarded.getString("op") == "settings") { "only the setting's fields: $forwarded" }
    val live = answer.getJSONObject("result").getJSONObject("live")
    check(live.getString("profileId") == AudioProfiles.LIVE_GEMINI && !live.has("standby")) { "live settings returned, no standby: $live" }
    // Credentials stay with trusted callers even with the grant.
    val writes = EngineConfig.requests.size
    for (arg in listOf(JSONObject().put("action", "saveMossKey").put("key", "k").toString(), JSONObject().put("action", "removeMossKey").toString()))
        check(call(thirdParty, arg).getString("code") == "PERMISSION_DENIED") { "credential change refused: $arg" }
    check(EngineConfig.requests.size == writes) { "refused credential changes reach nothing" }

    // Shell, system and platform-signed callers do not need the Permission Center.
    permissions.allowed = false
    permissions.checks.clear()
    for (uid in listOf(0, 1000, 2000, platform)) {
        answer = call(uid, select(AudioProfiles.LIVE_MOSS))
        check(answer.getBoolean("ok")) { "trusted uid $uid accepted: $answer" }
    }
    check(permissions.checks.isEmpty()) { "trusted callers skip the Permission Center" }
    println("PASS AudioOpenAccessProviderTest: settings are gated by taku.control; credentials stay with trusted callers")

    // Strict rules on the provider boundary; nothing invalid is forwarded.
    val before = EngineConfig.requests.size
    for (arg in listOf(select("moss-live-2"), select(1), JSONObject().put("action", "selectLiveProvider").toString(),
        JSONObject().put("action", "selectLiveProvider").put("profileId", AudioProfiles.LIVE_MOSS).put("extra", true).toString())) {
        answer = call(2000, arg)
        check(answer.getString("code") == "INVALID_ARGUMENT") { "rejected $arg: $answer" }
    }
    // Live Talk is a call: standby and wake word settings do not exist.
    for (action in listOf("configureLiveProactive", "configureLiveStandby", "configureWake", "wakeControl")) {
        answer = call(2000, JSONObject().put("action", action).toString())
        check(answer.getString("code") == "UNSUPPORTED_OPERATION") { "removed action $action: $answer" }
    }
    check(EngineConfig.requests.size == before) { "nothing invalid reaches the broker" }
    // The `live` diagnostics method is gone for every caller.
    for (arg in listOf("ear", "transitions")) for (uid in listOf(2000, platform, thirdParty))
        check(call(uid, arg, "live").getString("code") == "UNSUPPORTED_OPERATION") { "live $arg for $uid" }
    println("PASS AudioOpenAccessProviderTest: invalid and removed settings actions, and the removed live method, are refused before the broker")
}
