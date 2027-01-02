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
    // Live Talk is a call: standby settings do not exist (Hey Taku is configureWake and wakeControl).
    for (action in listOf("configureLiveProactive", "configureLiveStandby")) {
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

    // The Live models: every registered one can be selected and is described; a saved one this build does not know is
    // reported by its name and as unsupported, and a session finds no model to open rather than another one.
    fun action(name: String, vararg fields: Pair<String, Any?>) = JSONObject().put("action", name).apply { fields.forEach { (k, v) -> put(k, v) } }.toString()
    for (id in AudioProfiles.live) check(call(2000, select(id)).getJSONObject("result").getJSONObject("live").getString("profileId") == id) { id }
    val live = call(2000, action("saveQwenKey", "key" to "fixture", "workspace" to "ws-1")).getJSONObject("result").getJSONObject("live")
    check(EngineConfig.requests.last().keySet() == setOf("op", "action", "key", "workspace") && !live.toString().contains("fixture"))
    val profiles = live.getJSONArray("profiles").let { list -> List(list.length(), list::getJSONObject) }.associateBy { it.getString("profileId") }
    check(profiles.keys == AudioProfiles.live && live.getBoolean("chatgptLiveSignedIn"))
    check(profiles.filterValues { it.getBoolean("configured") }.keys == setOf("skydive", "qwen-omni")) { "each model by its own login or key: $profiles" }
    fun can(id: String) = profiles.getValue(id).getJSONArray("capabilities").let { list -> List(list.length(), list::getString) }.toSet()
    check(can("skydive") == setOf("screenShare", "act", "annotate", "delegate", "interrupt")) { "Skydive never says what it heard" }
    check(can("moss-live") == setOf("screenShare", "snapshot", "delegate", "interrupt", "inputTranscript"))
    check(can("qwen-omni") == setOf("screenShare", "act", "annotate", "delegate", "interrupt", "inputTranscript"))
    for (id in listOf("gemini-live", "fal-grok", "local")) check(can(id) == setOf("delegate", "interrupt", "inputTranscript")) { id }
    check(profiles.mapValues { it.value.getString("account") } == mapOf("skydive" to "chatgpt", "qwen-omni" to "qwen", "moss-live" to "moss",
        "gemini-live" to "gemini", "fal-grok" to "fal", "local" to "local")) { "what a settings page offers for a model that is not ready" }
    fun localKey(answer: JSONObject) = answer.getJSONObject("result").getJSONObject("live").getJSONObject("local").getJSONObject("key").getBoolean("configured")
    val savedLocalKey = call(2000, action("saveLocalKey", "key" to "fixture", "expectedEndpoint" to "https://10.0.0.1"))
    check(localKey(savedLocalKey) && !savedLocalKey.toString().contains("fixture") && EngineConfig.requests.last().keySet() == setOf("op", "action", "key", "expectedEndpoint"))
    // The server got another address since the key was typed: the Broker's refusal keeps its name.
    EngineConfig.refusal = "SERVER_CHANGED"
    check(call(2000, action("saveLocalKey", "key" to "fixture", "expectedEndpoint" to "https://10.0.0.1")).let { it.getString("code") == "SERVER_CHANGED" && !it.toString().contains("fixture") })
    EngineConfig.refusal = null
    check(!localKey(call(2000, action("removeLocalKey"))))
    check(!AudioSettingsCommand.SaveQwenKey("secret", null).toString().contains("secret") && !AudioSettingsCommand.SaveLocalKey("secret", "https://10.0.0.1").toString().contains("secret"))
    for (arg in listOf(action("saveQwenKey"), action("saveQwenKey", "key" to "k", "extra" to 1), action("saveLocalEndpoint", "endpoint" to "https://10.0.0.1"),
        action("removeQwenKey", "key" to "k"), action("saveLocalKey", "key" to "k"), action("saveLocalKey", "key" to "k", "endpoint" to "https://10.0.0.1"),
        action("saveLocalKey", "key" to "k", "expectedEndpoint" to JSONObject.NULL))) check(call(2000, arg).getString("code") == "INVALID_ARGUMENT") { arg }
    val writesBefore = EngineConfig.requests.size
    for (arg in listOf(action("saveQwenKey", "key" to "k"), action("removeQwenKey"), action("saveLocalEndpoint", "endpoint" to "https://10.0.0.1", "model" to "m"), action("removeLocalEndpoint"),
        action("saveLocalKey", "key" to "k", "expectedEndpoint" to "https://10.0.0.1"), action("removeLocalKey")))
        check(call(thirdParty, arg).getString("code") == "PERMISSION_DENIED") { "a granted app changed where the user is heard: $arg" }
    check(EngineConfig.requests.size == writesBefore)
    check(live.isNull("error") && !live.has("skydiveAuthorization") && AudioSettings.skydiveAuthorization(JSONObject().put("live", JSONObject().put("skydiveAuthorization", "a:1"))) == "a:1" &&
        AudioSettings.skydiveAuthorization(JSONObject().put("live", JSONObject().put("skydiveAuthorization", JSONObject.NULL))) == null) { "which sign-in it is stays between broker and engine" }
    // Which calls end when the settings change, and why: what is gone must be added again, what was changed only takes a new call.
    fun state(authorization: Any, signedIn: Boolean = true) = EngineConfig.control(JSONObject()).apply {
        getJSONObject("live").put("skydiveAuthorization", authorization).put("chatgptLiveSignedIn", signedIn) }
    val unconfigured = listOf("fal-grok", "gemini-live", "moss-live", "local").associateWith { "PROVIDER_REMOVED" }
    check(AudioSettings.endedLive(state("a:1"), state("a:1")) == unconfigured && AudioSettings.endedLive(null, state("a:1")) == unconfigured)
    check(AudioSettings.endedLive(state("a:1"), state("a:2")) == unconfigured + ("skydive" to "PROVIDER_CHANGED")) { "another sign-in ends the call, though it is as good" }
    check(AudioSettings.endedLive(state("a:1"), state(JSONObject.NULL, signedIn = false)) == unconfigured + ("skydive" to "PROVIDER_REMOVED"))
    // The masked key and the address look the same; only the Broker's number tells that they were changed.
    fun server(revision: Long) = state("a:1").apply { getJSONObject("live").put("localRevision", revision).getJSONObject("local").put("configured", true) }
    check("local" !in AudioSettings.endedLive(server(3), server(3)) && "local" !in AudioSettings.endedLive(null, server(3)))
    check(AudioSettings.endedLive(server(3), server(4))["local"] == "PROVIDER_CHANGED") { "another key or address, or no key any more, ends the call, however alike it looks" }
    check(AudioSettings.endedLive(server(3), state("a:1").apply { getJSONObject("live").put("localRevision", 4L) })["local"] == "PROVIDER_REMOVED") { "a deleted server is gone, not changed" }
    EngineConfig.provider = "future-live"
    call(2000, action("read")).getJSONObject("result").getJSONObject("live").let { check(it.getString("profileId") == "future-live" && it.getString("error") == "UNSUPPORTED_PROFILE") { "$it" } }
    check(AudioSettings.failure("UNSUPPORTED_PROFILE").code == "UNSUPPORTED_PROFILE")
    check(AudioSettings.liveProfile(EngineConfig.control(JSONObject())) == null && AudioSettings.liveProfile(null) == null) { "an unknown model is no model" }
    EngineConfig.provider = AudioProfiles.LIVE_MOSS
    println("PASS AudioOpenAccessProviderTest: six Live models with their own capabilities and accounts; an unknown one is refused")

    // Hey Taku: the snapshot carries the setting and the engine's runtime state.
    fun wake(answer: JSONObject) = answer.getJSONObject("result").getJSONObject("wake")
    fun configureWake(vararg fields: Pair<String, Any?>) = JSONObject().put("action", "configureWake").apply { fields.forEach { (k, v) -> put(k, v) } }.toString()
    fun wakeControl(mode: Any?) = JSONObject().put("action", "wakeControl").put("mode", mode).toString()
    answer = call(2000, JSONObject().put("action", "read").toString())
    check(wake(answer).similar(JSONObject().put("enabled", false).put("allowWhenLocked", true).put("state", "off").put("blockedReason", JSONObject.NULL))) {
        "defaults: off, allowed when locked: ${wake(answer)}"
    }
    check(wake(answer).keySet() == setOf("enabled", "allowWhenLocked", "state", "blockedReason")) { "wake fields: ${wake(answer)}" }
    // Strict fields: at least one known boolean, nothing else; wakeControl takes one of three modes.
    val wakeBefore = EngineConfig.requests.size
    for (arg in listOf(configureWake(), configureWake("enabled" to "true"), configureWake("enabled" to 1), configureWake("allowWhenLocked" to JSONObject.NULL),
        configureWake("enabled" to true, "keywords" to "Hey Taku"), configureWake("alwaysOnWake" to true),
        wakeControl("standby"), wakeControl(true), JSONObject().put("action", "wakeControl").toString(),
        JSONObject(wakeControl("pause")).put("enabled", true).toString())) {
        answer = call(2000, arg)
        check(answer.getString("code") == "INVALID_ARGUMENT") { "rejected $arg: $answer" }
    }
    check(EngineConfig.requests.size == wakeBefore && WakeRuntime.controls.isEmpty()) { "invalid wake requests reach nothing" }
    // A trusted caller turns it on; only the given fields are forwarded.
    answer = call(2000, configureWake("enabled" to true))
    check(answer.getBoolean("ok") && EngineConfig.requests.last().keySet() == setOf("op", "action", "enabled")) { "enable forwarded alone: ${EngineConfig.requests.last()}" }
    check(wake(answer).getBoolean("enabled") && wake(answer).getString("state") == "listening") { "on: ${wake(answer)}" }
    // Third parties: with the grant they may turn it off, tighten it, pause or stop; anything else is refused.
    permissions.allowed = true
    for (arg in listOf(configureWake("enabled" to true), configureWake("allowWhenLocked" to true),
        configureWake("enabled" to false, "allowWhenLocked" to true), wakeControl("resume"))) {
        val writes3 = EngineConfig.requests.size
        answer = call(thirdParty, arg)
        check(answer.getString("code") == "PERMISSION_DENIED" && EngineConfig.requests.size == writes3 && "resume" !in WakeRuntime.controls) { "loosening refused for apps: $arg $answer" }
    }
    answer = call(thirdParty, configureWake("allowWhenLocked" to false))
    check(answer.getBoolean("ok") && !wake(answer).getBoolean("allowWhenLocked") && wake(answer).getBoolean("enabled")) { "an app may tighten: $answer" }
    answer = call(thirdParty, wakeControl("pause"))
    check(answer.getBoolean("ok") && wake(answer).getString("state") == "paused" && WakeRuntime.controls.last() == "pause") { "an app may pause: $answer" }
    answer = call(thirdParty, wakeControl("stop"))
    check(answer.getBoolean("ok") && wake(answer).getString("state") == "stopped") { "an app may stop: $answer" }
    // wakeControl is engine runtime state: it never reaches the broker as an action.
    check(EngineConfig.requests.none { it.optString("action") == "wakeControl" }) { "wakeControl stays in the engine" }
    // Only turning it on again ends a Stop; resume does not.
    answer = call(2000, wakeControl("resume"))
    check(answer.getBoolean("ok") && wake(answer).getString("state") == "stopped") { "resume keeps a Stop: $answer" }
    answer = call(platform, configureWake("enabled" to true))
    check(answer.getBoolean("ok") && wake(answer).getString("state") == "listening") { "turning it on again ends the Stop: $answer" }
    answer = call(thirdParty, configureWake("enabled" to false))
    check(answer.getBoolean("ok") && wake(answer).getString("state") == "off" && !wake(answer).getBoolean("enabled")) { "an app may turn it off: $answer" }
    // Without the grant, even switching it off is refused.
    permissions.allowed = false
    check(call(thirdParty, wakeControl("stop")).getString("code") == "PERMISSION_DENIED") { "ungranted app refused" }
    // Video and call translation (TranslationSettings): one shared session, so trusted callers only. A trusted
    // caller (Settings) starts a session; an app, granted or not, can neither read it, change the page it was
    // started from, nor stop or hide it, and nothing about it leaks in a refusal.
    fun translation(action: String, vararg fields: Pair<String, Any>) = JSONObject().put("action", action).apply { for ((k, v) in fields) put(k, v) }.toString()
    val brokerWrites = EngineConfig.requests.size
    answer = call(platform, translation("configureTranslation", "page" to "video", "target" to "com.example.video"))
    check(answer.getBoolean("ok") && answer.getJSONObject("result").getJSONObject("video").getString("target") == "com.example.video") { "trusted caller configures: $answer" }
    answer = call(2000, translation("startTranslation", "page" to "video"))
    check(answer.getBoolean("ok") && answer.getJSONObject("result").getJSONObject("session").getString("page") == "video") { "trusted caller starts it: $answer" }
    val appActions = listOf(translation("readTranslation"), translation("configureTranslation", "page" to "video", "target" to "com.example.app"),
        translation("configureTranslation", "page" to "call", "targetLanguage" to "zh-CN"), translation("startTranslation", "page" to "call"),
        translation("stopTranslation"), translation("setTranslationOverlay", "enabled" to true), translation("setTranslationOverlay", "enabled" to false))
    for (granted in listOf(false, true)) {
        permissions.allowed = granted
        for (arg in appActions) {
            val before = TranslationSettings.requests.size
            answer = call(thirdParty, arg)
            check(answer.getString("code") == "PERMISSION_DENIED" && !answer.has("result") && TranslationSettings.requests.size == before) {
                "an app (granted=$granted) cannot reach translation: $arg $answer"
            }
        }
    }
    check(TranslationSettings.session == "video" && TranslationSettings.target == "com.example.video") { "the trusted session and page are untouched" }
    answer = call(platform, translation("readTranslation"))
    check(answer.getBoolean("ok") && answer.getJSONObject("result").getJSONObject("session").getBoolean("active")) { "trusted caller still reads its session: $answer" }
    check(call(2000, translation("stopTranslation")).getBoolean("ok") && TranslationSettings.session == null) { "trusted caller stops it" }
    check(EngineConfig.requests.size == brokerWrites) { "translation never reaches the broker settings" }
    println("PASS AudioOpenAccessProviderTest: configureWake/wakeControl validation, snapshot state, and the gate (apps may only switch off, tighten, pause or stop); translation trusted-only")
}
