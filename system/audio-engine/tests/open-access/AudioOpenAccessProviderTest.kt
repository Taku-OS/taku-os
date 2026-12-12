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
        wake(), wake("alwaysOnWake" to "true", "wakeMode" to "speech", "keywords" to keywords), wake("alwaysOnWake" to false, "wakeMode" to "loud", "keywords" to keywords),
        wake("alwaysOnWake" to JSONObject.NULL), wake("wakeMode" to "loud"), wake("wakeMode" to 1), wake("keywords" to "Hey Taku"), wake("keywords" to JSONArray()),
        wake("keywords" to JSONObject.NULL), wake("wakeMode" to "speech", "mode" to "speech"), wake("hotTimeoutSec" to 30),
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

    // configureLiveStandby and configureWake are patches: every non-empty subset of their fields decodes to a command
    // with exactly those fields, and exactly those reach the broker. Nothing else is read into the request.
    fun subsets(fields: List<Pair<String, Any>>) = (1 until (1 shl fields.size)).map { mask -> fields.filterIndexed { index, _ -> mask and (1 shl index) != 0 } }
    AlwaysOnWake.armed = false
    val standbyFields = listOf<Pair<String, Any>>("enabled" to false, "hotTimeoutSec" to 30, "coldTimeoutSec" to 120, "lockScreenWakeEnabled" to false)
    check(subsets(standbyFields).size == 15)
    for (subset in subsets(standbyFields)) {
        val arg = JSONObject().put("action", "configureLiveStandby").apply { subset.forEach { (k, v) -> put(k, v) } }
        val given = subset.toMap()
        check(AudioSettings.decode(arg.toString()) == AudioSettingsCommand.ConfigureLiveStandby(given["enabled"] as Boolean?, given["hotTimeoutSec"] as Int?,
            given["coldTimeoutSec"] as Int?, given["lockScreenWakeEnabled"] as Boolean?)) { "decode $arg" }
        EngineConfig.standby = AudioLiveStandby(enabled = true, hotTimeoutSec = 15, coldTimeoutSec = 60, lockScreenWakeEnabled = true)
        val sent = EngineConfig.requests.size
        answer = call(2000, arg.toString())
        check(answer.getBoolean("ok") && EngineConfig.requests.size == sent + 1) { "one request for $arg: $answer" }
        check(EngineConfig.requests.last().let { it.keySet() == given.keys + setOf("op", "action") && given.all { (k, v) -> it.get(k) == v } }) { "only the given fields are forwarded: ${EngineConfig.requests.last()}" }
        val saved = answer.getJSONObject("result").getJSONObject("live").getJSONObject("standby")
        for ((field, old) in listOf<Pair<String, Any>>("enabled" to true, "hotTimeoutSec" to 15, "coldTimeoutSec" to 60, "lockScreenWakeEnabled" to true))
            check(saved.get(field) == (given[field] ?: old)) { "$field after $arg: $saved" }
    }
    val wakeFields = listOf<Pair<String, Any>>("alwaysOnWake" to true, "wakeMode" to "speech", "keywords" to JSONArray(listOf("嘿 Taku")))
    check(subsets(wakeFields).size == 7)
    for (subset in subsets(wakeFields)) {
        val arg = JSONObject().put("action", "configureWake").apply { subset.forEach { (k, v) -> put(k, v) } }
        val given = subset.toMap()
        check(AudioSettings.decode(arg.toString()) == AudioSettingsCommand.ConfigureWake(given["alwaysOnWake"] as Boolean?, given["wakeMode"] as String?,
            if ("keywords" in given) listOf("嘿 Taku") else null)) { "decode $arg" }
        EngineConfig.standby = AudioLiveStandby(alwaysOnWake = false, wakeMode = "keyword", keywords = WakeKeywords.defaults)
        val sent = EngineConfig.requests.size
        answer = call(2000, arg.toString())
        check(answer.getBoolean("ok")) { "$arg: $answer" }
        // The engine reads the stored wake settings first (what a failed arming goes back to), then sends the patch.
        check(EngineConfig.requests.drop(sent).map { it.getString("action") } == listOf("read", "configureWake")) { "requests for $arg" }
        check(EngineConfig.requests.last().keySet() == given.keys + setOf("op", "action")) { "only the given fields are forwarded: ${EngineConfig.requests.last()}" }
        val saved = answer.getJSONObject("result").getJSONObject("live").getJSONObject("standby")
        check(saved.getBoolean("alwaysOnWake") == ("alwaysOnWake" in given) && saved.getString("wakeMode") == (if ("wakeMode" in given) "speech" else "keyword") &&
            saved.getJSONArray("keywords").toString() == JSONArray(if ("keywords" in given) listOf("嘿 Taku") else WakeKeywords.defaults).toString()) { "merged after $arg: $saved" }
        check(AlwaysOnWake.controlled.last() == ("alwaysOnWake" in given)) { "the listener follows the merged switch after $arg" }
    }
    // No field, an unknown field, a wrong type or null, and a value out of its own range are refused before the broker.
    val reached = EngineConfig.requests.size
    fun standby(vararg pairs: Pair<String, Any>) = JSONObject().put("action", "configureLiveStandby").apply { pairs.forEach { (k, v) -> put(k, v) } }.toString()
    for (arg in listOf(standby(), standby("alwaysOnWake" to true), standby("enabled" to true, "fps" to 4), standby("enabled" to "true"), standby("enabled" to JSONObject.NULL),
        standby("hotTimeoutSec" to 4), standby("hotTimeoutSec" to 121), standby("coldTimeoutSec" to 14), standby("coldTimeoutSec" to 601), standby("hotTimeoutSec" to 15.5),
        standby("hotTimeoutSec" to "15"), standby("lockScreenWakeEnabled" to 1), standby("enabled" to true, "hotTimeoutSec" to 15, "coldTimeoutSec" to 60, "lockScreenWakeEnabled" to true, "extra" to 1))) {
        answer = call(2000, arg)
        check(answer.getString("code") == "INVALID_ARGUMENT") { "rejected $arg: $answer" }
    }
    for (build in listOf({ AudioSettings.liveStandby() }, { AudioSettings.wake() }, { AudioSettings.liveStandby(hotTimeoutSec = 200) }, { AudioSettings.wake(mode = "loud") },
        { AudioSettings.wake(keywords = emptyList()) }, { AudioSettings.wake(keywords = listOf("Hello")) }))
        try { build(); error("accepted") } catch (e: AudioSettingsFailure) { check(e.code == "INVALID_ARGUMENT") }
    check(EngineConfig.requests.size == reached) { "refused patches never reach the broker" }
    // The caller rule is the one of every ordinary setting: a granted app may send a patch, an app without the grant may not.
    permissions.allowed = true
    check(call(thirdParty, standby("hotTimeoutSec" to 20)).getBoolean("ok") && call(thirdParty, wake("wakeMode" to "keyword")).getBoolean("ok")) { "granted app" }
    permissions.allowed = false
    check(call(thirdParty, standby("hotTimeoutSec" to 20)).getString("code") == "PERMISSION_DENIED" && call(thirdParty, wake("wakeMode" to "keyword")).getString("code") == "PERMISSION_DENIED") { "app without the grant" }
    println("PASS standby and wake patches: all 15 and 7 field subsets decode and are forwarded exactly; an empty, unknown, mistyped or out-of-range patch is INVALID_ARGUMENT")

    // A failed arm rolls back only what that request read: alone it restores the previous wake settings, and
    // when another caller (GUI vs Agent) saves wake settings meanwhile, the later successful write survives.
    val original = AudioSettingsCommand.ConfigureWake(false, "keyword", WakeKeywords.defaults)
    AudioSettings.execute(context, original)
    AlwaysOnWake.onControl = { enabled -> if (enabled) throw IllegalStateException("service refused") }
    val refusedArm = runCatching { AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(true, "speech", listOf("Hey Taku"))) }
    check((refusedArm.exceptionOrNull() as? AudioSettingsFailure)?.code == "CONFIG_UNAVAILABLE") { "refused arm reported: $refusedArm" }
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

    // The same with patches. `failing` is refused at the service step while `later` is sent by another caller;
    // only the first request's arming is refused. Whatever `later` saved stays, and the listener ends where the
    // saved switch is.
    fun race(start: AudioLiveStandby, failing: AudioSettingsCommand.ConfigureWake, later: AudioSettingsCommand.ConfigureWake, expect: AudioLiveStandby, what: String) {
        EngineConfig.standby = start; AlwaysOnWake.armed = start.alwaysOnWake
        val inControl = java.util.concurrent.CountDownLatch(1)
        val saved = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicReference<Thread>()
        AlwaysOnWake.onControl = { enabled ->
            if (enabled && Thread.currentThread() === first.get()) {
                inControl.countDown()
                saved.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                throw IllegalStateException("service refused")
            }
        }
        val outcome = java.util.concurrent.atomic.AtomicReference<Result<AudioSettingsSnapshot>>()
        val laterOutcome = java.util.concurrent.atomic.AtomicReference<Result<AudioSettingsSnapshot>>()
        val a = Thread { outcome.set(runCatching { AudioSettings.execute(context, failing) }) }
        first.set(a); a.start()
        check(inControl.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "$what: the first request reached the service step" }
        val b = Thread { laterOutcome.set(runCatching { AudioSettings.execute(context, later) }); saved.countDown() }
        b.start()
        a.join(5_000); b.join(5_000)
        check(!a.isAlive && !b.isAlive) { "$what: both wake requests finished" }
        AlwaysOnWake.onControl = null
        check((outcome.get().exceptionOrNull() as? AudioSettingsFailure)?.code == "CONFIG_UNAVAILABLE") { "$what: the refused arm is reported: ${outcome.get()}" }
        check(laterOutcome.get().isSuccess) { "$what: the later request succeeds: ${laterOutcome.get()}" }
        check(EngineConfig.standby.let { it.alwaysOnWake == expect.alwaysOnWake && it.wakeMode == expect.wakeMode && it.keywords == expect.keywords }) { "$what: ${EngineConfig.standby}" }
        check(AlwaysOnWake.controlled.last() == expect.alwaysOnWake && AlwaysOnWake.armed == expect.alwaysOnWake) { "$what: the listener matches the saved switch" }
    }
    val off = AudioLiveStandby(alwaysOnWake = false, wakeMode = "keyword", keywords = WakeKeywords.defaults)
    val on = off.copy(alwaysOnWake = true)
    // A refused patch that also set the mode, while another caller saves the mode and the keywords.
    race(off, AudioSettings.wake(enabled = true, mode = "speech"), AudioSettings.wake(mode = "speech", keywords = listOf("Hey Taku")),
        off.copy(wakeMode = "speech", keywords = listOf("Hey Taku")), "a refused switch-and-mode patch against a later mode-and-keywords patch")
    // Two patches of different fields: the keywords stay, and the later patch does not arm from the switch that is going back.
    race(off, AudioSettings.wake(enabled = true), AudioSettings.wake(keywords = listOf("嘿 Taku")),
        off.copy(keywords = listOf("嘿 Taku")), "a refused switch patch against a later keywords patch")
    // A single-field patch refused on a listener that is on, while an old client sends every field.
    race(on, AudioSettings.wake(mode = "speech"), AudioSettingsCommand.ConfigureWake(true, "speech", listOf("Hey Taku")),
        on.copy(wakeMode = "speech", keywords = listOf("Hey Taku")), "a refused mode patch against a later full save")
    // An old client's full save refused, while a single field is patched.
    race(off, AudioSettingsCommand.ConfigureWake(true, "speech", listOf("嘿 Taku")), AudioSettings.wake(keywords = listOf("Hey Taku")),
        off.copy(keywords = listOf("Hey Taku")), "a refused full save against a later keywords patch")
    AlwaysOnWake.armed = false
    println("PASS AudioOpenAccessProviderTest: a refused wake patch or full save never undoes what a later patch or full save stored, and the listener follows the saved switch")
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

    // The Taku Audio page edits one field at a time, with the commands its controls send (AudioSettingsEdits:
    // a configureWake patch of that field). A page that last read keyword + both keywords turns the
    // switch on after an Agent saved speech + one keyword: the Agent's mode and keywords are kept.
    AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(false, "keyword", WakeKeywords.defaults))
    AudioSettings.execute(context, AudioSettingsCommand.ConfigureWake(false, "speech", listOf("嘿 Taku")))
    AudioSettings.execute(context, AudioSettingsEdits.wakeEnabled(true))
    check(EngineConfig.standby.let { it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("嘿 Taku") }) {
        "page switch keeps the newer saved mode and keywords: ${EngineConfig.standby}"
    }
    AudioSettings.execute(context, AudioSettingsEdits.wakeKeywords(listOf("Hey Taku")))
    check(EngineConfig.standby.let { it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("Hey Taku") }) {
        "page keyword choice keeps the saved switch and mode: ${EngineConfig.standby}"
    }
    AudioSettings.execute(context, AudioSettingsEdits.wakeMode("keyword"))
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
    val page = Thread { AudioSettings.execute(context, AudioSettingsEdits.wakeEnabled(true)) }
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

    fun astra(uid: Int, action: String): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call("astra", action, null).getString("result")!!)
    }
    permissions.allowed = false
    check(astra(thirdParty, "read").getString("code") == "PERMISSION_DENIED")
    permissions.allowed = true
    check(astra(thirdParty, "read").getBoolean("ok"))
    for (action in listOf("enable", "remove", "disable"))
        check(astra(thirdParty, action).getString("code") == "PERMISSION_DENIED")
    val path = android.net.Uri.parse("content://org.agentos.audio.open-access/astra/key")
    check(runCatching { provider.openFile(path, "w") }.exceptionOrNull() is SecurityException)
    for (uid in listOf(0, 1000, 2000, platform)) {
        check(astra(uid, "enable").getJSONObject("result").getBoolean("enabled"))
        provider.openFile(path, "w")
    }
    println("PASS Astra controls and key import are trusted-only, state follows taku.control")
    fun trace(uid: Int, cursor: String): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call("robotTrace",cursor,null).getString("result")!!)
    }
    permissions.allowed = false
    RobotTrace.log("user", "token=hidden-value")
    check(trace(thirdParty,"clear").getString("code") == "PERMISSION_DENIED")
    check(trace(2000,"bad").getString("code") == "INVALID_ARGUMENT")
    repeat(20) { RobotTrace.log("MCU","step $it") }
    val first = trace(2000,"read").getJSONObject("result")
    check(first.getJSONArray("rows").length() == 16 && !first.toString().contains("hidden-value"))
    permissions.allowed = true
    check(trace(thirdParty,first.getLong("next").toString()).getJSONObject("result").getJSONArray("rows").length() == 5)
    check(trace(platform,"clear").getJSONObject("result").getJSONArray("rows").length() == 0)
    println("PASS robot trace permissions, pagination, redaction and clear")
}
