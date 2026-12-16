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
    answer = call(thirdParty, JSONObject().put("action", "selectFalModel").put("model", "m").toString())
    check(answer.getBoolean("ok")) { "granted caller accepted: $answer" }
    val forwarded = EngineConfig.requests.last()
    check(forwarded.keySet() == setOf("op", "action", "model") && forwarded.getString("op") == "settings") { "only the setting's fields: $forwarded" }
    check(!answer.getJSONObject("result").getJSONObject("live").has("standby")) { "live settings returned, no standby: $answer" }
    // The Live provider (which cloud hears the user) stays with trusted callers even with the grant.
    val beforeSelect = EngineConfig.requests.size
    answer = call(thirdParty, select(AudioProfiles.LIVE_GEMINI))
    check(answer.getString("code") == "PERMISSION_DENIED" && EngineConfig.requests.size == beforeSelect) { "granted app switched the provider: $answer" }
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
    // configureLiveTalk takes exactly one boolean; nothing else reaches the broker.
    fun liveTalk(value: Any?) = JSONObject().put("action", "configureLiveTalk").apply { if (value != null) put("allowLockedReads", value) }.toString()
    for (arg in listOf(liveTalk(null), liveTalk("false"), liveTalk(0), liveTalk(JSONObject.NULL),
        JSONObject(liveTalk(false)).put("shareScreenByDefault", false).toString())) {
        answer = call(2000, arg)
        check(answer.getString("code") == "INVALID_ARGUMENT") { "rejected $arg: $answer" }
    }
    check(EngineConfig.requests.size == before) { "invalid configureLiveTalk reaches nothing" }
    // The removed screen-share default is not a settings action.
    check(call(2000, JSONObject().put("action", "configureLivePrivacy").toString()).getString("code") == "UNSUPPORTED_OPERATION")
    // The `live` diagnostics method is gone for every caller.
    for (arg in listOf("ear", "transitions")) for (uid in listOf(2000, platform, thirdParty))
        check(call(uid, arg, "live").getString("code") == "UNSUPPORTED_OPERATION") { "live $arg for $uid" }
    println("PASS AudioOpenAccessProviderTest: invalid and removed settings actions, and the removed live method, are refused before the broker")

    // Locked reads: on while unset, then whatever configureLiveTalk stored; the snapshot reports a boolean.
    answer = call(2000, JSONObject().put("action", "read").toString())
    check(answer.getJSONObject("result").getJSONObject("live").get("allowLockedReads") == true) { "unset reads as allowed: $answer" }
    for (allowed in listOf(false, true)) {
        answer = call(2000, liveTalk(allowed))
        check(answer.getBoolean("ok")) { "configureLiveTalk $allowed: $answer" }
        val sent = EngineConfig.requests.last()
        check(sent.keySet() == setOf("op", "action", "allowLockedReads") && sent.get("allowLockedReads") == allowed) { "forwarded: $sent" }
        check(answer.getJSONObject("result").getJSONObject("live").get("allowLockedReads") == allowed) { "snapshot: $answer" }
    }
    // Not a credential: an app with the taku.control grant may change it, one without may not.
    permissions.allowed = false
    val writes2 = EngineConfig.requests.size
    check(call(thirdParty, liveTalk(false)).getString("code") == "PERMISSION_DENIED" && EngineConfig.requests.size == writes2) { "ungranted app refused" }
    permissions.allowed = true
    answer = call(thirdParty, liveTalk(false))
    check(answer.getBoolean("ok") && EngineConfig.allowLockedReads == false) { "granted app may turn locked reads off: $answer" }
    val beforeOn = EngineConfig.requests.size
    answer = call(thirdParty, liveTalk(true))
    check(answer.getString("code") == "PERMISSION_DENIED" && EngineConfig.requests.size == beforeOn && EngineConfig.allowLockedReads == false) {
        "a granted app turned locked reads back on: $answer" }
    // The engine reads the subscribed snapshot: only a published true allows; a missing value, a missing
    // snapshot or a non-boolean does not (the Broker always publishes a boolean).
    check(!AudioSettings.allowLockedReads(JSONObject().put("live", JSONObject())))
    check(AudioSettings.allowLockedReads(JSONObject().put("live", JSONObject().put("allowLockedReads", true))))
    check(!AudioSettings.allowLockedReads(JSONObject().put("live", JSONObject().put("allowLockedReads", false))))
    check(!AudioSettings.allowLockedReads(JSONObject().put("live", JSONObject().put("allowLockedReads", "true"))))
    check(!AudioSettings.allowLockedReads(null) && !AudioSettings.allowLockedReads(JSONObject()))
    println("PASS AudioOpenAccessProviderTest: configureLiveTalk stores allowLockedReads (default on) and is a taku.control setting an app may only turn off")
}
