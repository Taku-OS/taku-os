// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.Binder
import org.json.JSONArray
import org.json.JSONObject

/**
 * The Taku Audio page left open while settings change elsewhere (CON579-R1-M5 and the stale-page
 * report): what each control sends, through the real AudioSettings encode and the same broker fake
 * as the provider tests. The "command line" is the real open-access provider called as the shell.
 * The Activity itself (views, dialogs, its subscription socket) is not run here.
 */
fun main() {
    val context = android.content.Context()
    val provider = AudioOpenAccessProvider().apply { this.context = context }
    fun cli(arg: JSONObject): JSONObject {
        Binder.caller = 2000
        return JSONObject(provider.call("settings", arg.toString(), null).getString("result")!!).also { check(it.getBoolean("ok")) { "cli $arg: $it" } }
    }
    fun robotCli(vararg fields: Pair<String, Any>) = cli(JSONObject().put("action", "configureLiveRobot").apply { fields.forEach { (k, v) -> put(k, v) } })
    fun page(command: AudioSettingsCommand) = AudioSettings.execute(context, command)
    fun sent() = EngineConfig.requests.last()
    fun fields() = sent().keySet() - setOf("op", "action")
    val addressA = "http://192.168.1.20:8785"; val addressB = "http://192.168.1.30:8785"

    // --- Robot section: each control sends its own field ---
    robotCli("enabled" to true, "endpoint" to addressA, "fps" to 4)
    val opened = page(AudioSettingsCommand.Read)                       // the page (and its FPS dialog) opens
    check(opened.live.robot.let { it.enabled && it.endpoint == addressA && it.fps == 4 }) { "fixture: what the page shows" }
    robotCli("enabled" to false); robotCli("endpoint" to addressB)      // the Agent turns robot control off, then moves the gateway
    var after = page(AudioSettingsEdits.robotFps(5))                    // the user picks 5 fps on the still-open page
    check(fields() == setOf("fps") && sent().getInt("fps") == 5) { "only fps travels: ${sent()}" }
    check(after.live.robot.let { !it.enabled && it.endpoint == addressB && it.fps == 5 }) { "the Agent's newer enabled and address survive: ${after.live.robot}" }
    // What the page did before: the whole robot object from the snapshot it opened with.
    val stale = opened.live.robot.let { AudioSettingsCommand.ConfigureLiveRobot(it.enabled, it.endpoint, 5) }
    check(stale.enabled == true && stale.endpoint == addressA) { "control: the old three-field write would have re-enabled the robot at the old address" }
    // The other way round: the page showed fps 5 and "off"; the Agent sets 2 fps and the page's switch is tapped.
    robotCli("fps" to 2)
    after = page(AudioSettingsEdits.robotEnabled(true))
    check(fields() == setOf("enabled") && after.live.robot.let { it.enabled && it.endpoint == addressB && it.fps == 2 }) { "the switch alone: ${after.live.robot}" }
    robotCli("enabled" to false); robotCli("fps" to 3)
    after = page(AudioSettingsEdits.robotEndpoint(addressA + "/"))
    check(fields() == setOf("endpoint") && sent().getString("endpoint") == addressA && after.live.robot.let { !it.enabled && it.fps == 3 && it.endpoint == addressA }) { "the address alone: ${after.live.robot}" }
    robotCli("enabled" to true)
    after = page(AudioSettingsEdits.robotEndpoint(""))
    check(fields() == setOf("enabled", "endpoint") && after.live.robot.let { !it.enabled && it.endpoint.isEmpty() && it.fps == 3 }) { "clearing the address turns robot control off with it: ${after.live.robot}" }
    for (bad in listOf({ AudioSettingsEdits.robotFps(9) }, { AudioSettingsEdits.robotEndpoint("http://8.8.8.8") }, { AudioSettingsEdits.robotEndpoint("not an address") })) {
        val before = EngineConfig.requests.size
        try { bad(); error("accepted") } catch (e: AudioSettingsFailure) { check(e.code == "INVALID_ARGUMENT" && EngineConfig.requests.size == before) }
    }
    println("PASS page robot controls: fps, the switch and the address each send only their own field; a change made elsewhere meanwhile is kept")

    // --- Commands that carry all their fields: built from a fresh read plus the one changed field ---
    cli(JSONObject().put("action", "configureLiveStandby").put("enabled", true).put("hotTimeoutSec", 15).put("coldTimeoutSec", 60).put("lockScreenWakeEnabled", true))
    val shown = page(AudioSettingsCommand.Read).live.standby            // the page opens: 15 s / 60 s
    cli(JSONObject().put("action", "configureLiveStandby").put("enabled", true).put("hotTimeoutSec", 30).put("coldTimeoutSec", 120).put("lockScreenWakeEnabled", true))
    var before = EngineConfig.requests.size
    after = AudioSettingsEdits.write(context, AudioSettingsEdits.standbyLockWake(false))     // the user taps the lock-screen switch
    check(EngineConfig.requests.drop(before).map { it.getString("action") } == listOf("read", "configureLiveStandby")) { "a read, then the write" }
    check(fields() == setOf("enabled", "hotTimeoutSec", "coldTimeoutSec", "lockScreenWakeEnabled")) { "the wire contract of configureLiveStandby is unchanged: ${sent()}" }
    check(after.live.standby.let { it.hotTimeoutSec == 30 && it.coldTimeoutSec == 120 && !it.lockScreenWakeEnabled && it.enabled }) { "the timeouts set from the command line survive the switch: ${after.live.standby}" }
    check(AudioSettingsCommand.ConfigureLiveStandby(shown.copy(lockScreenWakeEnabled = false)).standby.hotTimeoutSec == 15) { "control: built from what the page showed, the old 15 s would have been written back" }
    cli(JSONObject().put("action", "configureLiveStandby").put("enabled", true).put("hotTimeoutSec", 30).put("coldTimeoutSec", 120).put("lockScreenWakeEnabled", true))
    after = AudioSettingsEdits.write(context, AudioSettingsEdits.standbyEnabled(false))
    check(after.live.standby.let { !it.enabled && it.lockScreenWakeEnabled && it.hotTimeoutSec == 30 }) { "the standby switch keeps the lock-screen setting: ${after.live.standby}" }
    after = AudioSettingsEdits.write(context, AudioSettingsEdits.standbyTimeouts(10, 30))
    check(after.live.standby.let { !it.enabled && it.hotTimeoutSec == 10 && it.coldTimeoutSec == 30 }) { "timeouts keep the switch: ${after.live.standby}" }
    // Wake: the keywords set elsewhere are not replaced by the ones the page read earlier.
    cli(JSONObject().put("action", "configureWake").put("alwaysOnWake", false).put("wakeMode", "keyword").put("keywords", JSONArray(listOf("嘿 Taku"))))
    after = AudioSettingsEdits.write(context, AudioSettingsEdits.wakeMode("speech"))
    check(sent().getJSONArray("keywords").toString() == "[\"嘿 Taku\"]" && after.live.standby.let { it.wakeMode == "speech" && !it.alwaysOnWake }) { "wake mode keeps the keywords: ${sent()}" }
    after = AudioSettingsEdits.write(context, AudioSettingsEdits.wakeKeywords(listOf("Hey Taku")))
    check(after.live.standby.let { it.wakeMode == "speech" && it.keywords == listOf("Hey Taku") }) { "keywords keep the mode" }
    after = AudioSettingsEdits.write(context, AudioSettingsEdits.wakeEnabled(true))
    check(after.live.standby.let { it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("Hey Taku") } && AlwaysOnWake.controlled.last()) { "the wake switch keeps mode and keywords" }
    before = EngineConfig.requests.size
    AudioSettingsEdits.write(context, AudioSettingsEdits.rearm { true })
    check(EngineConfig.requests.drop(before).map { it.getString("action") } == listOf("read")) { "nothing to re-arm: only the read" }
    AudioSettingsEdits.write(context, AudioSettingsEdits.rearm { false })
    check(sent().let { it.getString("action") == "configureWake" && it.getBoolean("alwaysOnWake") }) { "re-arm from the saved wake settings" }
    println("PASS page standby and wake controls: the saved settings are read again before a multi-field write, so a value changed elsewhere is not written back")

    // --- Following pushes from the configuration service ---
    val follow = AudioSettingsFollow()
    check(!follow.pushed("{\"audioRevision\":1}", busy = false)) { "the first push after subscribing is the current state; the page reads it itself" }
    check(!follow.pushed("{\"audioRevision\":1}", busy = false)) { "a repeated push is not a change" }
    check(follow.pushed("{\"audioRevision\":2}", busy = false)) { "a change made elsewhere: read again now" }
    check(!follow.pushed("{\"audioRevision\":3}", busy = true) && follow.idle() && !follow.idle()) { "during a request the read waits for it to finish, once" }
    check(!follow.pushed("{\"audioRevision\":3}", busy = false)) { "already known" }
    follow.reset()
    check(!follow.pushed("{\"audioRevision\":4}", busy = false) && !follow.idle()) { "a new subscription starts over" }
    println("PASS page follows settings: a pushed snapshot that differs from the last one makes the open page read again, at once or after its own request")
}
