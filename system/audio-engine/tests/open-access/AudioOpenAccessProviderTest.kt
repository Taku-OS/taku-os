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
    val wakeWrites = EngineConfig.requests.size
    check(call(thirdParty, wake("alwaysOnWake" to true, "wakeMode" to "keyword", "keywords" to JSONArray(WakeKeywords.defaults)))
        .getString("code") == "PERMISSION_DENIED")
    check(call(thirdParty, JSONObject().put("action", "wakeControl").put("mode", "resume").toString())
        .getString("code") == "PERMISSION_DENIED")
    check(EngineConfig.requests.size == wakeWrites)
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

    // A failed arm rolls back only what that request read: alone it restores the previous wake settings, and
    // when another caller (GUI vs Agent) saves wake settings meanwhile, the later successful write survives.
    val original = AudioSettingsCommand.ConfigureWake(false, "keyword", WakeKeywords.defaults)
    AudioSettings.execute(context, original)
    AlwaysOnWake.onControl = { enabled -> if (enabled) throw IllegalStateException("service refused") }
    val refused = runCatching { AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(true, "speech", listOf("Hey Taku"))) }
    check((refused.exceptionOrNull() as? AudioSettingsFailure)?.code == "CONFIG_UNAVAILABLE") { "refused arm reported: $refused" }
    check(EngineConfig.standby.let { !it.alwaysOnWake && it.wakeMode == "keyword" && it.keywords == WakeKeywords.defaults }) {
        "refused arm leaves the previous settings: ${EngineConfig.standby}"
    }
    val failingInControl = java.util.concurrent.CountDownLatch(1)
    val laterSaved = java.util.concurrent.CountDownLatch(1)
    AlwaysOnWake.onControl = { enabled ->
        if (enabled) {
            failingInControl.countDown()
            // Without serialization the later write lands now; with it the later write waits for this rollback.
            laterSaved.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            throw IllegalStateException("service refused")
        }
    }
    val failing = Thread { runCatching { AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(true, "keyword", listOf("Hey Taku"))) } }
    failing.start()
    check(failingInControl.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "first request reached the service step" }
    val later = AudioSettingsCommand.ConfigureWake(false, "speech", listOf("Hey Taku"))
    val laterWriter = Thread { AudioSettings.execute(context, later); laterSaved.countDown() }
    laterWriter.start()
    failing.join(5_000); laterWriter.join(5_000)
    check(!failing.isAlive && !laterWriter.isAlive) { "both wake requests finished" }
    AlwaysOnWake.onControl = null
    check(EngineConfig.standby.let { !it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("Hey Taku") }) {
        "failed request must not roll back the later successful write: ${EngineConfig.standby}"
    }
    println("PASS AudioOpenAccessProviderTest: a failed wake arm restores its own read and never a later caller's saved settings")

    // The notification's Stop only turns listening off. It reads mode and keywords inside the wake lock, so a
    // change saved by the GUI or an Agent while Stop waits is kept rather than written back to an older value.
    AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(true, "keyword", WakeKeywords.defaults))
    val saving = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    AlwaysOnWake.onControl = { enabled -> if (enabled) { saving.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS) } }
    val newer = Thread { AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(true, "speech", listOf("Hey Taku"))) }
    newer.start()
    check(saving.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "newer save reached the service step" }
    val stop = Thread { AudioSettings.stopWake(context) }
    stop.start()
    Thread.sleep(100)
    release.countDown()
    newer.join(5_000); stop.join(5_000)
    check(!newer.isAlive && !stop.isAlive) { "save and Stop finished" }
    AlwaysOnWake.onControl = null
    check(EngineConfig.standby.let { !it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("Hey Taku") }) {
        "Stop turns listening off and keeps the newer mode and keywords: ${EngineConfig.standby}"
    }
    check(AlwaysOnWake.controlled.last() == false) { "Stop stops the listener" }
    val writes = EngineConfig.requests.count { it.optString("action") == "configureWake" }
    AudioSettings.stopWake(context)
    check(EngineConfig.requests.count { it.optString("action") == "configureWake" } == writes) { "Stop with listening already off saves nothing" }
    println("PASS AudioOpenAccessProviderTest: notification Stop turns listening off and keeps the latest saved wake mode and keywords")

    // The Taku Audio page edits one field at a time. A page that last read keyword + both keywords turns the
    // switch on after an Agent saved speech + one keyword: the Agent's mode and keywords are kept.
    AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(false, "keyword", WakeKeywords.defaults))
    AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(false, "speech", listOf("嘿 Taku")))
    AudioSettings.execute(context, AudioSettingsCommand.EditWake(enabled = true))
    check(EngineConfig.standby.let { it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("嘿 Taku") }) {
        "page switch keeps the newer saved mode and keywords: ${EngineConfig.standby}"
    }
    AudioSettings.execute(context, AudioSettingsCommand.EditWake(keywords = listOf("Hey Taku")))
    check(EngineConfig.standby.let { it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("Hey Taku") }) {
        "page keyword choice keeps the saved switch and mode: ${EngineConfig.standby}"
    }
    AudioSettings.execute(context, AudioSettingsCommand.EditWake(mode = "keyword"))
    check(EngineConfig.standby.let { it.alwaysOnWake && it.wakeMode == "keyword" && it.keywords == listOf("Hey Taku") }) {
        "page mode choice keeps the saved switch and keywords: ${EngineConfig.standby}"
    }
    // An Agent save still in progress when the page switch is tapped: the page waits for it and keeps its values.
    AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(false, "keyword", WakeKeywords.defaults))
    val agentSaving = java.util.concurrent.CountDownLatch(1)
    val agentRelease = java.util.concurrent.CountDownLatch(1)
    AlwaysOnWake.onControl = { enabled -> if (!enabled && Thread.currentThread().name == "agent") { agentSaving.countDown(); agentRelease.await(5, java.util.concurrent.TimeUnit.SECONDS) } }
    val agent = Thread({ AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(false, "speech", listOf("Hey Taku"))) }, "agent")
    agent.start()
    check(agentSaving.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Agent save reached the service step" }
    val page = Thread { AudioSettings.execute(context, AudioSettingsCommand.EditWake(enabled = true)) }
    page.start()
    Thread.sleep(100)
    agentRelease.countDown()
    agent.join(5_000); page.join(5_000)
    check(!agent.isAlive && !page.isAlive) { "Agent save and page switch finished" }
    AlwaysOnWake.onControl = null
    check(EngineConfig.standby.let { it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("Hey Taku") }) {
        "page switch during an Agent save keeps the Agent's mode and keywords: ${EngineConfig.standby}"
    }
    AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(false, "keyword", WakeKeywords.defaults))
    println("PASS AudioOpenAccessProviderTest: the page's switch, mode and keyword edits keep the other wake settings as saved")

    // `live` / `ear`: the cold-standby listener counters, for trusted callers; unknown views are refused.
    fun live(uid: Int, arg: String?): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call("live", arg, null).getString("result")!!)
    }
    EarDiagnostics.clear()
    EarDiagnostics.hit("always_on", true, 99L)
    permissions.allowed = false
    answer = live(thirdParty, "ear")
    check(!answer.getBoolean("ok") && answer.getString("code") == "PERMISSION_DENIED") { "ear needs a trusted caller: $answer" }
    permissions.allowed = true
    for (view in listOf("ear", "transitions")) {
        check(live(thirdParty, view).getString("code") == "PERMISSION_DENIED")
    }
    answer = live(platform, "ear")
    check(answer.getBoolean("ok")) { "platform caller reads ear: $answer" }
    val ear = answer.getJSONObject("result")
    check(ear.getJSONObject("ear").getJSONObject("wake").getLong("hits") == 1L && ear.getJSONObject("wake").has("state")) { "ear counters and wake state: $ear" }
    check(live(2000, "transitions").getJSONObject("result").has("wake")) { "transitions view carries wake state" }
    for (arg in listOf(null, "", "counters")) check(live(2000, arg).getString("code") == "INVALID_ARGUMENT") { "unknown live view $arg" }
    println("PASS AudioOpenAccessProviderTest: live ear restricts wake counters and transitions to trusted callers")
}
