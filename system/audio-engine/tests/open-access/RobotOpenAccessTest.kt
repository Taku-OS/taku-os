// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.Binder
import org.json.JSONObject

private const val TOKEN = "pairing-Token_a1b2-c3d4"

/**
 * Robot settings and the `robot` method through the real provider gate and AudioSettings decode:
 * who may configure, who may set the token, what is validated before the broker, what is read back
 * (never the token), and that `stop` reports the gateway's real answer.
 */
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
    fun call(uid: Int, method: String, arg: String?): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call(method, arg, null).getString("result")!!)
    }
    fun settings(uid: Int, arg: JSONObject) = call(uid, "settings", arg.toString())
    fun configure(enabled: Any?, endpoint: Any?, fps: Any?) = JSONObject().put("action", "configureLiveRobot").apply {
        enabled?.let { put("enabled", it) }; endpoint?.let { put("endpoint", it) }; fps?.let { put("fps", it) }
    }
    fun robot(answer: JSONObject) = answer.getJSONObject("result").getJSONObject("live").getJSONObject("robot")

    // Off by default, and readable as such.
    var answer = settings(2000, JSONObject().put("action", "read"))
    check(robot(answer).toString() == JSONObject().put("enabled", false).put("endpoint", "").put("tokenConfigured", false)
        .put("tokenMasked", JSONObject.NULL).put("fps", 4).toString()) { "default live.robot: ${robot(answer)}" }

    // An ordinary app needs taku.control to configure, and can never set or remove the token.
    permissions.allowed = false
    var before = EngineConfig.requests.size
    answer = settings(thirdParty, configure(true, "http://192.168.1.20:8785", 4))
    check(answer.getString("code") == "PERMISSION_DENIED" && EngineConfig.requests.size == before) { "configure without a grant: $answer" }
    permissions.allowed = true
    // The address is where the pairing token goes: only a trusted caller sets, changes or clears it.
    answer = settings(thirdParty, configure(true, "http://192.168.1.20:8785", 5))
    check(answer.getString("code") == "PERMISSION_DENIED" && "address" in answer.getString("message")) { "a granted app cannot set the robot address: $answer" }
    check(EngineConfig.requests.none { it.optString("action") == "configureLiveRobot" }) { "a refused address change never reaches the broker" }
    check(settings(2000, configure(false, "http://192.168.1.20:8785", 4)).getBoolean("ok")) { "a trusted caller sets the address" }
    // With the saved address (in any spelling of it) a granted app may switch robot control and set the frame rate.
    answer = settings(thirdParty, configure(true, "HTTP://192.168.1.20:8785/", 5))
    check(answer.getBoolean("ok")) { "configure with taku.control: $answer" }
    val forwarded = EngineConfig.requests.last()
    check(forwarded.keySet() == setOf("op", "action", "enabled", "endpoint", "fps") && forwarded.getString("endpoint") == "http://192.168.1.20:8785" &&
        forwarded.getInt("fps") == 5 && forwarded.getBoolean("enabled")) { "exactly the robot fields, address in canonical form: $forwarded" }
    check(robot(answer).let { it.getBoolean("enabled") && it.getString("endpoint") == "http://192.168.1.20:8785" && it.getInt("fps") == 5 && !it.getBoolean("tokenConfigured") }) { "live.robot after configure" }
    before = EngineConfig.requests.size
    for (credential in listOf(JSONObject().put("action", "saveRobotToken").put("key", TOKEN), JSONObject().put("action", "removeRobotToken"))) {
        answer = settings(thirdParty, credential)
        check(answer.getString("code") == "PERMISSION_DENIED" && "credential" in answer.getString("message")) { "an app with taku.control still cannot touch the token: $answer" }
    }
    check(EngineConfig.requests.size == before) { "refused token commands never reach the broker" }
    check(AudioSettings.decode(JSONObject().put("action", "saveRobotToken").put("key", TOKEN).toString()).let { it.isCredential && it.toString() == "SaveRobotToken([redacted])" } &&
        AudioSettings.decode("""{"action":"removeRobotToken"}""").isCredential) { "token commands are credentials and print redacted" }

    // Trusted callers set the token; it comes back masked only.
    permissions.allowed = false
    for (uid in listOf(0, 1000, 2000, platform)) {
        answer = settings(uid, JSONObject().put("action", "saveRobotToken").put("key", TOKEN))
        check(answer.getBoolean("ok")) { "trusted uid $uid saves the token: $answer" }
        check(TOKEN !in answer.toString() && robot(answer).let { it.getBoolean("tokenConfigured") && it.getString("tokenMasked") == "••••c3d4" }) { "masked only: $answer" }
    }
    check(EngineConfig.requests.last().let { it.getString("action") == "saveRobotToken" && it.getString("key") == TOKEN }) { "the token goes to the broker" }

    // Validation happens before the broker, for every caller.
    before = EngineConfig.requests.size
    val invalid = listOf(
        configure(true, "", 4), configure(true, "http://192.168.1.20:8785", 0), configure(true, "http://192.168.1.20:8785", 6),
        configure(true, "http://192.168.1.20:8785", "4"), configure(true, "http://192.168.1.20:8785", 4.5), configure("true", "http://192.168.1.20:8785", 4),
        configure(true, "http://8.8.8.8:8785", 4), configure(true, "http://robot.example.com", 4), configure(true, "http://192.168.1.20:8785/api", 4),
        configure(true, "http://user:pw@192.168.1.20:8785", 4), configure(true, "192.168.1.20:8785", 4), configure(true, "https://" + "a".repeat(200), 4),
        configure(true, 8785, 4),
        // A patch: no field at all, an unknown field, or a field given as null or with the wrong type is refused.
        configure(null, null, null), configure(null, null, 4).put("token", TOKEN), configure(null, null, null).put("tokenConfigured", true),
        configure(JSONObject.NULL, null, 4), configure(null, JSONObject.NULL, 4), configure(true, null, JSONObject.NULL),
        configure(null, null, "4"), configure(null, null, 0), configure(null, null, 6), configure(1, null, null), configure(null, "ftp://192.168.1.20", null),
        configure(true, "http://192.168.1.20:8785", 4).put("token", TOKEN),
        JSONObject().put("action", "saveRobotToken"), JSONObject().put("action", "saveRobotToken").put("key", ""), JSONObject().put("action", "saveRobotToken").put("key", "has space"),
        JSONObject().put("action", "saveRobotToken").put("key", "x".repeat(257)), JSONObject().put("action", "saveRobotToken").put("key", 42),
        JSONObject().put("action", "removeRobotToken").put("key", TOKEN))
    for (arg in invalid) {
        answer = settings(2000, arg)
        check(answer.getString("code") == "INVALID_ARGUMENT") { "rejected $arg: $answer" }
        check(TOKEN !in answer.toString()) { "an error never echoes the request" }
    }
    check(EngineConfig.requests.size == before) { "invalid robot requests never reach the broker" }
    check(settings(2000, configure(false, "", 1)).getBoolean("ok") && settings(2000, configure(true, "https://robot.example.com", 4)).getBoolean("ok") &&
        settings(2000, configure(true, "http://127.0.0.1:8785", 4)).getBoolean("ok")) { "clearing, https anywhere and loopback are accepted" }
    check(AudioSettings.decode(configure(true, "http://127.0.0.1:8785", 4).toString()) == AudioSettings.liveRobot(true, "http://127.0.0.1:8785", 4)) { "GUI and Agent build the same command" }
    println("PASS robot settings: configure needs taku.control, the token needs a trusted caller and is read back masked, invalid values stop before the broker")

    // --- CON579-R1-M5: configureLiveRobot is a patch; omitted fields keep their stored value ---
    check(settings(2000, configure(true, "http://127.0.0.1:8785", 4)).getBoolean("ok")) { "fixture: on, loopback address, 4 fps" }
    fun forwardedFields() = EngineConfig.requests.last().let { check(it.getString("action") == "configureLiveRobot") { "last request: $it" }; it.keySet() - setOf("op", "action") }
    answer = settings(2000, configure(null, null, 2))
    check(answer.getBoolean("ok") && forwardedFields() == setOf("fps") && robot(answer).let { it.getBoolean("enabled") && it.getString("endpoint") == "http://127.0.0.1:8785" && it.getInt("fps") == 2 }) { "fps alone: $answer" }
    answer = settings(2000, configure(false, null, null))
    check(answer.getBoolean("ok") && forwardedFields() == setOf("enabled") && robot(answer).let { !it.getBoolean("enabled") && it.getString("endpoint") == "http://127.0.0.1:8785" && it.getInt("fps") == 2 }) { "enabled alone: $answer" }
    answer = settings(2000, configure(null, "HTTPS://Robot.Example.com/", null))
    check(answer.getBoolean("ok") && forwardedFields() == setOf("endpoint") && EngineConfig.requests.last().getString("endpoint") == "https://robot.example.com" &&
        robot(answer).let { !it.getBoolean("enabled") && it.getInt("fps") == 2 }) { "address alone, in canonical form: $answer" }
    answer = settings(2000, configure(true, null, 5))
    check(answer.getBoolean("ok") && forwardedFields() == setOf("enabled", "fps") && robot(answer).getString("endpoint") == "https://robot.example.com") { "two fields: $answer" }
    check(settings(2000, configure(false, "", null)).getBoolean("ok") && forwardedFields() == setOf("enabled", "endpoint")) { "off and cleared together" }
    // The merged result is the broker's to judge: "on" with no address saved is refused there, and nothing changes.
    answer = settings(2000, configure(true, null, null))
    check(answer.getString("code") == "INVALID_ARGUMENT" && !robot(settings(2000, JSONObject().put("action", "read"))).getBoolean("enabled")) { "on without a saved address: $answer" }
    check(settings(2000, configure(true, "", null)).getString("code") == "INVALID_ARGUMENT") { "on with an empty address in one request is refused before the broker" }
    // The caller rule follows the fields: a patch without `endpoint` is an ordinary setting, one that names another address is not.
    check(settings(2000, configure(false, "http://127.0.0.1:8785", 4)).getBoolean("ok")) { "fixture: trusted address" }
    permissions.allowed = true
    before = EngineConfig.requests.size
    answer = settings(thirdParty, configure(true, null, null))
    check(answer.getBoolean("ok") && EngineConfig.requests.size == before + 1 && forwardedFields() == setOf("enabled")) { "a granted app switches robot control on, with no address read and no address sent: $answer" }
    check(settings(thirdParty, configure(null, null, 3)).getBoolean("ok") && forwardedFields() == setOf("fps")) { "a granted app sets the frame rate" }
    check(settings(thirdParty, configure(null, "http://127.0.0.1:8785/", null)).getBoolean("ok")) { "naming the saved address changes nothing and is allowed" }
    for (address in listOf("https://attacker.example", "http://127.0.0.1:9999", "")) {
        answer = settings(thirdParty, configure(null, address, null))
        check(answer.getString("code") == "PERMISSION_DENIED" && "address" in answer.getString("message")) { "a granted app patching the address to '$address': $answer" }
    }
    check(robot(settings(2000, JSONObject().put("action", "read"))).let { it.getString("endpoint") == "http://127.0.0.1:8785" && it.getBoolean("enabled") && it.getInt("fps") == 3 }) { "the address is untouched by the refused patches" }
    permissions.allowed = false
    check(settings(thirdParty, configure(null, null, 4)).getString("code") == "PERMISSION_DENIED") { "a patch still needs taku.control" }
    check(AudioSettings.decode(configure(null, null, 4).toString()) == AudioSettings.liveRobot(fps = 4) && AudioSettings.liveRobot(fps = 4) == AudioSettingsCommand.ConfigureLiveRobot(null, null, 4)) { "GUI and Agent build the same patch" }
    println("PASS robot settings patch: any non-empty subset of enabled, endpoint and fps; omitted fields keep their stored value; only a differing address needs a trusted caller")

    // --- The token cannot be redirected: a granted app may not point the robot address at its own host ---
    check(settings(2000, configure(true, "http://127.0.0.1:8785", 4)).getBoolean("ok")) { "fixture: trusted address, token saved" }
    permissions.allowed = true
    before = EngineConfig.requests.size
    for (address in listOf("https://attacker.example", "https://attacker.example:8443", "http://127.0.0.1:9999", "http://localhost:8785", "")) {
        for (enabled in listOf(true, false)) {
            if (enabled && address.isEmpty()) continue
            answer = settings(thirdParty, configure(enabled, address, 4))
            check(answer.getString("code") == "PERMISSION_DENIED") { "a granted app changing the address to '$address': $answer" }
        }
    }
    check(EngineConfig.requests.drop(before).all { it.optString("action") == "read" }) { "only the read behind the comparison reached the broker" }
    check(robot(settings(2000, JSONObject().put("action", "read"))).getString("endpoint") == "http://127.0.0.1:8785") { "the saved address is untouched" }
    answer = call(thirdParty, "robot", "status")
    check(answer.getBoolean("ok") && answer.getJSONObject("result").getString("endpoint") == "http://127.0.0.1:8785") { "status after the attempts: $answer" }
    check(RobotControlBridge.calls.isNotEmpty() && RobotControlBridge.calls.all { it.endsWith(" http://127.0.0.1:8785") }) { "the token only ever goes to the trusted address: ${RobotControlBridge.calls}" }
    answer = settings(thirdParty, configure(false, "http://127.0.0.1:8785/", 2))
    check(answer.getBoolean("ok") && robot(answer).let { !it.getBoolean("enabled") && it.getInt("fps") == 2 && it.getString("endpoint") == "http://127.0.0.1:8785" }) { "enabled and fps stay open to a granted app: $answer" }
    for (uid in listOf(0, 1000, 2000, platform)) {
        check(settings(uid, configure(true, "https://robot.example.com", 4)).getBoolean("ok") && settings(uid, configure(true, "http://127.0.0.1:8785", 4)).getBoolean("ok")) { "trusted uid $uid changes the address" }
    }
    RobotControlBridge.calls.clear(); RobotControlBridge.closed = 0
    println("PASS robot address: only trusted callers set, change or clear it; a taku.control app cannot send the token to another host")

    // --- `robot` method ---
    fun robotCall(uid: Int, arg: String?) = call(uid, "robot", arg)
    permissions.allowed = false
    for (arg in listOf("status", "stop")) check(robotCall(thirdParty, arg).getString("code") == "PERMISSION_DENIED") { "robot $arg needs taku.control" }
    check(RobotControlBridge.calls.isEmpty()) { "a refused caller reaches nothing" }
    for (arg in listOf(null, "", "start", "STOP")) check(robotCall(2000, arg).getString("code") == "INVALID_ARGUMENT") { "unknown robot arg $arg" }
    permissions.allowed = true
    // Configured, no Live session: the gateway itself is asked.
    answer = robotCall(thirdParty, "status")
    check(answer.getBoolean("ok") && answer.getJSONObject("result").toString() == JSONObject().put("state", "ready").put("reason", "")
        .put("endpoint", "http://127.0.0.1:8785").put("enabled", true).toString()) { "status: $answer" }
    check(RobotControlBridge.calls.last() == "state http://127.0.0.1:8785" && RobotControlBridge.closed == 1) { "one read of the gateway, then released" }
    answer = robotCall(thirdParty, "stop")
    check(answer.getBoolean("ok") && answer.getJSONObject("result").let { it.getString("action") == "stop" && it.getJSONObject("state").getString("mozi_mode") == "STAND" &&
        !it.getJSONObject("state").has("stop_epoch") }) { "stop: $answer" }
    check(RobotControlBridge.calls.last() == "stop http://127.0.0.1:8785") { "stop went to the configured gateway" }
    RobotControlBridge.fail = RobotCodes.UNREACHABLE
    RobotControlBridge.calls.clear(); RobotControlBridge.at.clear()
    check(robotCall(2000, "stop").let { !it.getBoolean("ok") && it.getString("code") == RobotCodes.UNREACHABLE }) { "an unreachable robot is reported, not pretended" }
    check(RobotControlBridge.calls == List(RobotStop.ATTEMPTS) { "stop http://127.0.0.1:8785" } && RobotControlBridge.at.zipWithNext().all { (a, b) -> b - a >= RobotStop.RETRY_MS - 20 }) {
        "a stop that did not get through is sent again, ${RobotStop.RETRY_MS} ms apart: ${RobotControlBridge.calls} ${RobotControlBridge.at}" }
    check(robotCall(2000, "status").getJSONObject("result").let { it.getString("state") == "unreachable" && it.getString("reason") == RobotCodes.UNREACHABLE }) { "status unreachable" }
    RobotControlBridge.fail = RobotCodes.UNAUTHORIZED
    check(robotCall(2000, "stop").getString("code") == RobotCodes.UNAUTHORIZED && robotCall(2000, "status").getJSONObject("result").getString("state") == "unauthorized") { "unauthorized" }
    RobotControlBridge.fail = ""
    // A running Live session answers instead of a second connection.
    val session = object : RobotRemote.Session {
        var stops = 0; var revoked = 0
        override val key = RobotFakes.robot.sessionKey()
        override fun status() = LiveAudioEvent.Robot("moving", "", "robot_execute_motion")
        override fun stopNow(reason: String): RobotReply { stops++; return RobotReply("", JSONObject().put("ok", true).put("state", JSONObject().put("mozi_mode", "STAND"))) }
        override fun revoke(reason: String) { revoked++ }
    }
    RobotRemote.session = session
    val direct = RobotControlBridge.calls.size
    check(robotCall(2000, "status").getJSONObject("result").getString("state") == "moving" && robotCall(2000, "stop").getBoolean("ok") && session.stops == 1 &&
        RobotControlBridge.calls.size == direct) { "the Live session's link is used" }
    // The stop of a running session leaves before anything else: no settings read, no token read.
    before = EngineConfig.requests.size
    check(robotCall(thirdParty, "stop").getBoolean("ok") && session.stops == 2 && EngineConfig.requests.size == before) { "stop with a session running asks the broker nothing first" }
    // A running session keeps the address and token it started with; when either changes it stops the robot and ends robot mode.
    val current = RobotFakes.robot
    RobotRemote.settingsChanged(current, AudioProfiles.LIVE_MOSS); RobotRemote.settingsChanged(current.copy(fps = 2), AudioProfiles.LIVE_MOSS)
    check(session.revoked == 0) { "unchanged address and token: the session goes on" }
    RobotRemote.settingsChanged(current.copy(endpoint = "http://192.168.1.50:8785"), AudioProfiles.LIVE_MOSS)
    check(session.revoked == 1) { "a changed address ends the running session's robot mode" }
    RobotRemote.settingsChanged(current.copy(tokenMasked = "••••9999"), AudioProfiles.LIVE_MOSS)
    RobotRemote.settingsChanged(current.copy(enabled = false), AudioProfiles.LIVE_MOSS)
    RobotRemote.settingsChanged(current, AudioProfiles.LIVE_GROK)
    check(session.revoked == 4) { "a changed token, robot control off and a Live provider without robot mode do too: ${session.revoked}" }
    RobotRemote.settingsChanged(current, AudioProfiles.LIVE_GEMINI)
    check(session.revoked == 4) { "choosing another provider that supports robot mode for the next session leaves the running one alone" }
    check(settings(2000, JSONObject().put("action", "saveRobotToken").put("key", TOKEN)).getBoolean("ok") && session.revoked == 5) { "saving a token (even one with the same tail) ends it at once" }
    check(settings(2000, configure(true, "http://127.0.0.1:8785", 3)).getBoolean("ok") && session.revoked == 5) { "other robot settings do not" }
    RobotRemote.session = null
    RobotRemote.settingsChanged(current.copy(enabled = false), AudioProfiles.LIVE_MOSS); RobotRemote.tokenChanged()
    // Off or incomplete: said plainly, and nothing is sent.
    settings(2000, JSONObject().put("action", "removeRobotToken"))
    check(robotCall(2000, "stop").getString("code") == RobotCodes.NOT_CONFIGURED && robotCall(2000, "status").getJSONObject("result").let {
        it.getString("state") == "off" && it.getString("reason") == RobotCodes.NOT_CONFIGURED && it.getBoolean("enabled") }) { "no token" }
    settings(2000, configure(false, "http://127.0.0.1:8785", 4))
    check(robotCall(2000, "stop").getString("code") == RobotCodes.DISABLED && robotCall(2000, "status").getJSONObject("result").let {
        it.getString("state") == "off" && it.getString("reason") == RobotCodes.DISABLED && !it.getBoolean("enabled") }) { "disabled" }
    check(RobotControlBridge.calls.size == direct) { "nothing is sent while robot control is off or incomplete" }
    println("PASS robot method: status and stop need taku.control or a trusted caller; stop returns the gateway's real answer or its real error code")
}
