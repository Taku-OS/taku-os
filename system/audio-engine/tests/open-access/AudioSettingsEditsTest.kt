// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.Binder
import org.json.JSONArray
import org.json.JSONObject

/**
 * The Taku Audio page left open while settings change elsewhere (CON579-R1-M5, R2-M2, R2-m1 and the
 * stale-page report): what each control sends, through the real AudioSettings encode and the same
 * broker fake as the provider tests, which merges patches like the broker. The "command line" is the
 * real open-access provider called as the shell. The Activity itself (views, dialogs, its
 * subscription socket) is not run here; its decisions ([AudioSettingsFollow], [AudioSettingsWatch]) are.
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

    // --- Standby and wake: patches too. The Agent's write lands at the last possible moment, when the page's request
    // has already reached the configuration service; whatever the page read before is not in that request. ---
    fun agentBefore(action: String, write: () -> Unit) {
        EngineConfig.before = { request -> if (request.optString("action") == action) { EngineConfig.before = null; write() } }
    }
    fun standbyCli(vararg fields: Pair<String, Any>) = cli(JSONObject().put("action", "configureLiveStandby").apply { fields.forEach { (k, v) -> put(k, v) } })
    fun wakeCli(vararg fields: Pair<String, Any>) = cli(JSONObject().put("action", "configureWake").apply { fields.forEach { (k, v) -> put(k, v) } })
    standbyCli("enabled" to true, "hotTimeoutSec" to 15, "coldTimeoutSec" to 60, "lockScreenWakeEnabled" to true)
    val shown = page(AudioSettingsCommand.Read).live.standby            // the page opens: 15 s / 60 s
    check(shown.hotTimeoutSec == 15 && shown.coldTimeoutSec == 60 && shown.lockScreenWakeEnabled) { "fixture: what the page shows" }
    agentBefore("configureLiveStandby") { standbyCli("hotTimeoutSec" to 30, "coldTimeoutSec" to 120) }   // the Agent's write succeeds first
    var before = EngineConfig.requests.size
    after = page(AudioSettingsEdits.standbyLockWake(false))            // the user taps the lock-screen switch
    check(EngineConfig.requests.drop(before).map { it.getString("action") } == listOf("configureLiveStandby", "configureLiveStandby")) { "the Agent's write, then the page's: no read in between" }
    check(fields() == setOf("lockScreenWakeEnabled") && !sent().getBoolean("lockScreenWakeEnabled")) { "only the switch travels: ${sent()}" }
    check(after.live.standby.let { it.hotTimeoutSec == 30 && it.coldTimeoutSec == 120 && !it.lockScreenWakeEnabled && it.enabled }) { "the Agent's timeouts survive the switch: ${after.live.standby}" }
    check(cli(JSONObject().put("action", "read")).getJSONObject("result").getJSONObject("live").getJSONObject("standby").let { it.getInt("hotTimeoutSec") == 30 && it.getInt("coldTimeoutSec") == 120 && !it.getBoolean("lockScreenWakeEnabled") }) { "and the Agent reads the same back" }
    agentBefore("configureLiveStandby") { standbyCli("lockScreenWakeEnabled" to true, "hotTimeoutSec" to 60) }
    after = page(AudioSettingsEdits.standbyEnabled(false))
    check(fields() == setOf("enabled") && after.live.standby.let { !it.enabled && it.lockScreenWakeEnabled && it.hotTimeoutSec == 60 && it.coldTimeoutSec == 120 }) { "the standby switch alone: ${after.live.standby}" }
    agentBefore("configureLiveStandby") { standbyCli("enabled" to true, "lockScreenWakeEnabled" to false) }
    after = page(AudioSettingsEdits.standbyTimeouts(10, 30))
    check(fields() == setOf("hotTimeoutSec", "coldTimeoutSec") && after.live.standby.let { it.enabled && !it.lockScreenWakeEnabled && it.hotTimeoutSec == 10 && it.coldTimeoutSec == 30 }) { "the timeout pair alone: ${after.live.standby}" }
    // The same for wake. The page read "off, keyword, both keywords"; the Agent then changes mode and keywords.
    wakeCli("alwaysOnWake" to false, "wakeMode" to "keyword", "keywords" to JSONArray(WakeKeywords.defaults))
    check(page(AudioSettingsCommand.Read).live.standby.let { !it.alwaysOnWake && it.wakeMode == "keyword" && it.keywords == WakeKeywords.defaults }) { "fixture: what the page shows" }
    agentBefore("configureWake") { wakeCli("wakeMode" to "speech", "keywords" to JSONArray(listOf("嘿 Taku"))) }
    after = page(AudioSettingsEdits.wakeEnabled(true))                  // the user turns wake listening on
    check(fields() == setOf("alwaysOnWake") && sent().getBoolean("alwaysOnWake")) { "only the switch travels: ${sent()}" }
    check(after.live.standby.let { it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == listOf("嘿 Taku") } && AlwaysOnWake.controlled.last()) { "the Agent's mode and keywords survive: ${after.live.standby}" }
    agentBefore("configureWake") { wakeCli("keywords" to JSONArray(listOf("Hey Taku"))) }
    after = page(AudioSettingsEdits.wakeMode("keyword"))
    check(fields() == setOf("wakeMode") && after.live.standby.let { it.alwaysOnWake && it.wakeMode == "keyword" && it.keywords == listOf("Hey Taku") }) { "the mode alone keeps the switch and the Agent's keywords: ${after.live.standby}" }
    check(AlwaysOnWake.controlled.last()) { "a listener that is on stays on through a mode change" }
    agentBefore("configureWake") { wakeCli("alwaysOnWake" to false, "wakeMode" to "speech") }
    after = page(AudioSettingsEdits.wakeKeywords(WakeKeywords.defaults))
    check(fields() == setOf("keywords") && after.live.standby.let { !it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == WakeKeywords.defaults }) { "the keyword list is replaced whole, nothing else: ${after.live.standby}" }
    check(!AlwaysOnWake.controlled.last()) { "the Agent turned listening off meanwhile: the keyword change does not turn it back on" }
    // Arming fails after the save (the page left the front): only the field this command changed goes back.
    AlwaysOnWake.refuse = "FOREGROUND_REQUIRED"
    try { page(AudioSettingsEdits.wakeEnabled(true)); error("armed") } catch (e: AudioSettingsFailure) { check(e.code == "FOREGROUND_REQUIRED") }
    AlwaysOnWake.refuse = null
    check(fields() == setOf("alwaysOnWake") && !sent().getBoolean("alwaysOnWake")) { "the undo carries the switch alone: ${sent()}" }
    check(page(AudioSettingsCommand.Read).live.standby.let { !it.alwaysOnWake && it.wakeMode == "speech" && it.keywords == WakeKeywords.defaults }) { "mode and keywords untouched by the undo" }
    // Re-arming after a reboot: decided on a fresh read, and it sends the switch alone.
    AlwaysOnWake.armed = false
    before = EngineConfig.requests.size
    AudioSettingsEdits.rearm(context) { false }
    check(EngineConfig.requests.drop(before).map { it.getString("action") } == listOf("read")) { "wake is no longer wanted: only the read" }
    wakeCli("alwaysOnWake" to true); AlwaysOnWake.armed = false
    before = EngineConfig.requests.size
    AudioSettingsEdits.rearm(context) { true }
    check(EngineConfig.requests.drop(before).map { it.getString("action") } == listOf("read")) { "already listening: only the read" }
    after = AudioSettingsEdits.rearm(context) { false }
    check(fields() == setOf("alwaysOnWake") && sent().getBoolean("alwaysOnWake") && after.live.standby.let { it.alwaysOnWake && it.wakeMode == "speech" } && AlwaysOnWake.armed) { "re-arm sends the switch alone: ${sent()}" }
    println("PASS page standby and wake controls: each sends only its own field in one request; a write by the Agent that lands just before it is kept, for standby and for wake")

    // --- Following pushes from the configuration service (R2-m1): compared with what the page shows ---
    fun frame(system: Long, audio: Long, extra: String = "") = "{\"systemRevision\":$system,\"audioRevision\":$audio$extra}"
    check(AudioSettingsFollow.revisions(frame(7, 2)) == 7L to 2L && AudioSettingsFollow.revisions("{}") == null && AudioSettingsFollow.revisions("not json") == null) { "revisions of a frame" }
    var follow = AudioSettingsFollow()
    // The page read revision 1; the Agent saved revision 2 before the subscription's first push.
    check(follow.pushed(frame(7, 2), shown = 7L to 1L, busy = false)) { "a first push newer than the page: read again now" }
    check(!follow.pushed(frame(7, 2), shown = 7L to 1L, busy = false) && !follow.idle(7L to 1L)) { "the keepalive repeats it: no second read, even while the read is under way or failed" }
    check(!follow.pushed(frame(7, 2), shown = 7L to 2L, busy = false)) { "and none once the page shows it" }
    follow = AudioSettingsFollow()
    check(!follow.pushed(frame(7, 1), shown = 7L to 1L, busy = false) && !follow.idle(7L to 1L)) { "a first push the page is level with: nothing to read" }
    check(!follow.pushed(frame(7, 1), shown = 7L to 1L, busy = false)) { "its keepalive neither" }
    check(follow.pushed(frame(8, 1), shown = 7L to 1L, busy = false)) { "a later change of the system revision alone: read" }
    // The usual order on resume: the page's own read is under way when the first push arrives.
    follow = AudioSettingsFollow()
    check(!follow.pushed(frame(7, 2), shown = null, busy = true)) { "busy: not now" }
    check(follow.idle(7L to 1L) && !follow.idle(7L to 1L)) { "the read came back older than the push: read again, once" }
    follow = AudioSettingsFollow()
    check(!follow.pushed(frame(7, 2), shown = null, busy = true) && !follow.idle(7L to 2L)) { "the read came back level with the push: no second read" }
    // The page's own save: the push for it arrives during the request, and the answer already shows it.
    check(!follow.pushed(frame(7, 3), shown = 7L to 2L, busy = true) && !follow.idle(7L to 3L)) { "the page's own change is not read again" }
    check(!follow.pushed(frame(7, 4), shown = 7L to 3L, busy = true) && !follow.pushed(frame(7, 5), shown = 7L to 3L, busy = true) && follow.idle(7L to 4L)) { "two changes during one request: the newest decides" }
    check(follow.pushed("{}", shown = 7L to 5L, busy = false) && !follow.pushed("{}", shown = 7L to 5L, busy = false)) { "a push without revisions counts as newer, once" }
    check(follow.pushed(frame(7, 6), shown = null, busy = false)) { "a page showing an error reads on the next change" }
    follow.reset()
    check(follow.pushed(frame(7, 6), shown = 7L to 5L, busy = false)) { "a new subscription starts over: its first push is compared again" }
    println("PASS page follows settings: a pushed snapshot, the first one included, makes the page read again when it is newer than what the page shows, at once or after its own request; repeats do not")

    // --- The page's subscription across visits: one stream, taken over on return, closed only after the linger ---
    class Stream(val deliver: (String) -> Unit) : java.io.Closeable { var closed = false; override fun close() { closed = true } }
    val streams = ArrayList<Stream>()
    val timers = ArrayList<Pair<Long, () -> Unit>>()
    val watch = AudioSettingsWatch(open = { deliver -> Stream(deliver).also(streams::add) }, post = { it() }, later = { ms, block -> timers.add(ms to block) })
    fun open() = streams.count { !it.closed }
    val got = ArrayList<String>()
    val first: (String) -> Unit = { got.add("first:$it") }
    watch.attach(first)
    streams.single().deliver("a")
    check(open() == 1 && got == listOf("first:a")) { "the page subscribes once and gets the pushes" }
    // Rotation, a child page and back, the app switcher: ten quick visits.
    repeat(10) { visit ->
        watch.detach(first)
        check(open() == 1) { "leaving does not close at once" }
        streams.single().deliver("b$visit")
        watch.attach(first)
        check(got.last() == "first:b$visit") { "the returning page is handed the newest push it missed" }
    }
    check(streams.size == 1 && open() == 1) { "ten quick visits used one subscription: ${streams.size}" }
    check(timers.size == 10 && timers.all { it.first == AudioSettingsWatch.LINGER_MS }) { "each leave scheduled a close" }
    timers.forEach { it.second() }; timers.clear()
    check(open() == 1) { "a close scheduled before the page came back does nothing" }
    // Two pages in front at once (split screen): both are served; the stream stays until the last one leaves.
    val second: (String) -> Unit = { got.add("second:$it") }
    watch.attach(second); streams.single().deliver("c")
    check(got.takeLast(3) == listOf("second:b9", "first:c", "second:c")) { "both pages: ${got.takeLast(3)}" }
    watch.detach(first)
    check(timers.isEmpty()) { "one page still listens" }
    watch.detach(second); watch.detach(second)
    check(timers.size == 1 && open() == 1)
    val seen = got.size
    streams.single().deliver("d")
    check(got.size == seen) { "nobody listens: the push is kept, not delivered" }
    timers.removeAt(0).second()
    check(open() == 0 && streams.single().closed) { "the linger passed with no page: closed" }
    streams.single().deliver("late")
    watch.attach(first)
    check(streams.size == 2 && open() == 1 && got.size == seen) { "a later visit opens a new subscription and gets nothing from the closed one" }
    streams.last().deliver("e")
    check(got.last() == "first:e")
    check(AudioSettingsWatch.LINGER_MS > 10_000) { "the linger outlasts the configuration service's 10 s keepalive, so at most one closed subscription is still unnoticed there" }
    println("PASS page subscription: quick returns to the page reuse one subscription; it closes ${AudioSettingsWatch.LINGER_MS} ms after the last page left, so the page holds at most two of the service's slots")
}
