// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import org.json.JSONObject

private fun tools(update: String) = JSONObject(update).getJSONObject("session").getJSONArray("tools").let { array -> List(array.length()) { array.getJSONObject(it) } }

/**
 * Robot mode's pure rules: the address and token rules, what `session.update` carries with robot mode
 * on and off, the stop words, a reply that only talks about moving, what a result tells the model,
 * and the stall guard's bounded reminders.
 */
fun main() {
  // --- Address and token rules (shared by the GUI, the Agent and the HTTP client) ---
  for((given, expected) in listOf(
    "" to "", "http://192.168.1.20:8785" to "http://192.168.1.20:8785", "http://127.0.0.1:8785" to "http://127.0.0.1:8785",
    "HTTP://LocalHost:8785/" to "http://localhost:8785", "http://10.0.0.5" to "http://10.0.0.5", "http://172.16.4.4:1" to "http://172.16.4.4:1",
    "http://172.31.255.255:65535" to "http://172.31.255.255:65535", "http://169.254.10.10:8785" to "http://169.254.10.10:8785",
    "http://mozi.local:8785" to "http://mozi.local:8785", "http://[::1]:8785" to "http://[::1]:8785", "http://[fe80::1]:8785" to "http://[fe80::1]:8785",
    "https://robot.example.com" to "https://robot.example.com", "https://8.8.8.8:8443" to "https://8.8.8.8:8443"))
    check(RobotEndpoint.normalize(given) == expected) { "accepted $given -> ${RobotEndpoint.normalize(given)}" }
  for(refused in listOf("http://8.8.8.8:8785", "http://robot.example.com:8785", "http://172.32.0.1:8785", "http://172.15.0.1", "http://192.169.1.1",
    "http://[2001:db8::1]:8785", "http://010.0.0.1:8785", "http://10.1:8785", "http://2130706433:8785", "http://localhost.evil.com:8785",
    "http://evil.com#.local", "http://local:8785", "ftp://192.168.1.20", "192.168.1.20:8785", "http://", "http://192.168.1.20:8785/api",
    "http://192.168.1.20:8785?x=1", "http://user:pw@192.168.1.20:8785", "http://192.168.1.20:0", "http://192.168.1.20:70000", "http://192.168.1.20 :8785",
    "https://" + "a".repeat(200) + ".com"))
    check(RobotEndpoint.normalize(refused) == null) { "refused $refused -> ${RobotEndpoint.normalize(refused)}" }
  check(RobotEndpoint.tokenValid("a1b2-C3_d4.e5") && !RobotEndpoint.tokenValid("") && !RobotEndpoint.tokenValid("has space") &&
    !RobotEndpoint.tokenValid("line\nbreak") && !RobotEndpoint.tokenValid("密钥") && !RobotEndpoint.tokenValid("x".repeat(257))) { "token rule" }
  val saved = AudioRobotSettings.from(JSONObject().put("enabled", true).put("endpoint", "http://192.168.1.20:8785").put("tokenConfigured", true)
    .put("tokenMasked", "••••a1b2").put("fps", 5))
  check(saved == AudioRobotSettings(true, "http://192.168.1.20:8785", true, "••••a1b2", 5) && saved.active(AudioProfiles.LIVE_MOSS)) { "snapshot: $saved" }
  check(saved.toJson().toString() == JSONObject().put("enabled", true).put("endpoint", "http://192.168.1.20:8785").put("tokenConfigured", true)
    .put("tokenMasked", "••••a1b2").put("fps", 5).toString()) { "live.robot json" }
  check(!saved.active(AudioProfiles.LIVE_GEMINI) && saved.unavailable(AudioProfiles.LIVE_GEMINI) == RobotCodes.DISABLED) { "robot mode needs MOSS-Live" }
  check(saved.copy(tokenConfigured = false).unavailable(AudioProfiles.LIVE_MOSS) == RobotCodes.NOT_CONFIGURED && !saved.copy(endpoint = "").active(AudioProfiles.LIVE_MOSS)) { "needs token and address" }
  check(AudioRobotSettings.from(null) == AudioRobotSettings() && !AudioRobotSettings().enabled && AudioRobotSettings().fps == 4) { "defaults are off" }
  check(AudioRobotSettings.from(JSONObject().put("enabled", true).put("endpoint", "http://8.8.8.8").put("tokenConfigured", true)) == AudioRobotSettings()) { "an unusable saved address reads as off" }
  println("PASS robot settings: address rule (local cleartext, https anywhere, no path/query/userinfo), token rule, live.robot snapshot")

  // --- session.update: nothing robot-related unless robot mode is on ---
  val history = listOf(LiveHistoryTurn("user", "你好"), LiveHistoryTurn("model", "Hi, how can I help?"))
  for(turns in listOf(emptyList(), history)) {
    val off = MossWireProtocol.sessionUpdate(turns)
    check(off == MossWireProtocol.sessionUpdate(turns, emptyList(), "")) { "robot mode off must not change session.update" }
    check("robot" !in off.lowercase() && "MOZI" !in off) { "no robot wording with robot mode off" }
    check(tools(off).map { it.getString("name") } == listOf("taku_agent", "taku_agent_submit")) { "tools with robot mode off" }
    check(MossWireProtocol.instructions(turns) == MossWireProtocol.instructions(turns, "")) { "instructions unchanged" }
  }
  val on = MossWireProtocol.sessionUpdate(history, MossRobotProtocol.tools(), MossRobotProtocol.INSTRUCTIONS)
  val declared = tools(on)
  check(declared.map { it.getString("name") } == listOf("taku_agent", "taku_agent_submit") + MossRobotProtocol.TOOLS) { "robot tools declared after the Taku tools" }
  check(declared.drop(2).map { it.getString("execution_mode") } == listOf("async_effect", "async_effect", "async_effect", "sync", "sync")) { "execution modes" }
  check(declared.take(2).map { it.toString() } == tools(MossWireProtocol.sessionUpdate(history)).map { it.toString() }) { "the Taku tools stay as they are" }
  val motion = declared[2].getJSONObject("parameters").getJSONObject("properties")
  check(motion.keySet() == setOf("intent", "instruction", "distance_cm", "angle_deg", "direction", "speed")) { "execute_motion fields are the gateway's" }
  check(motion.getJSONObject("intent").getJSONArray("enum").toList() == listOf("custom", "drive", "turn", "side_step")) { "intents" }
  check(declared[4].getJSONObject("parameters").getJSONObject("properties").keySet() == setOf("motion_name", "loop") &&
    declared[5].getJSONObject("parameters").getJSONObject("properties").keySet() == setOf("gesture", "duration_s") &&
    declared[3].getJSONObject("parameters").getJSONObject("properties").length() == 0 &&
    declared[6].getJSONObject("parameters").getJSONObject("properties").length() == 0) { "tool parameters" }
  check(declared[5].getJSONObject("parameters").getJSONObject("properties").getJSONObject("gesture").getJSONArray("enum").length() == 15 &&
    declared[4].getJSONObject("parameters").getJSONObject("properties").getJSONObject("motion_name").getJSONArray("enum").length() == 11) { "gesture and motion enums" }
  val prompt = JSONObject(on).getJSONObject("session").getString("instructions")
  check(prompt.startsWith(MossWireProtocol.instructions(emptyList())) && prompt.endsWith("Assistant: Hi, how can I help?")) { "base first, history last" }
  for(needle in listOf("rear camera", "OWN body frame", "MOZI's own left", "MOZI's own right", "no rangefinder", "intent=custom", "never ask for status again",
    "Never only say that you will continue", "robot_recover right away", "call robot_stop at once"))
    check(needle in prompt) { "robot prompt misses: $needle" }
  check(MossRobotProtocol.INSTRUCTIONS.length < 5_000) { "robot block is ${MossRobotProtocol.INSTRUCTIONS.length} chars" }
  // The provider's 16000-character limit: the oldest history goes, the robot rules and the latest turns stay.
  val long = List(24) { LiveHistoryTurn(if(it % 2 == 0) "user" else "model", "turn-$it " + "x".repeat(490)) }
  val full = MossWireProtocol.instructions(long, MossRobotProtocol.INSTRUCTIONS)
  check(full.length <= MossWireProtocol.INSTRUCTIONS_CHARS && MossRobotProtocol.INSTRUCTIONS in full && "turn-23 " in full && "turn-0 " !in full) {
    "limit keeps the robot rules and the newest turns: ${full.length}" }
  println("PASS MOSS robot protocol: robot mode off leaves session.update untouched; on declares 5 tools and the robot rules within the limit")

  // --- Local voice emergency stop ---
  for(stop in listOf("停", "停！", "停下", "停下来", "快停下", "马上停", "立刻停下来", "别动", "不要动", "站住", "停一下", "暂停", "刹车", "MOZI 停下", "好了停止移动",
    "stop", "Stop!", "STOP NOW", "please stop", "stop walking", "ok stop it", "halt", "freeze", "don't move", "Don’t move!", "do not move", "hold still",
    // Judged clause by clause: an earlier "don't ..." or "别..." about something else does not cancel the stop that follows.
    "Don't go there, stop!", "don't go there stop", "Don’t hit the wall. Stop!", "别撞了停下", "别撞了，停下", "停！停！", "停，停", "停 停", "停停停", "不要走了，停", "不要走了 停",
    "不要走了停", "别往前了，快停", "停下，别撞了", "不要停。不对，停下", "don't stop. No wait, stop!", "停！停！不要走了", "stop, stop, wait", "让它停", "MOZI，停",
    "don't move and stop"))
    check(MossRobotProtocol.isActiveStopCommand(stop)) { "stop command: $stop" }
  for(go in listOf("", "   ", "不要停", "别停", "不要停下", "别停下来", "千万别停", "不用停继续走", "不停地往前走", "继续往前走", "向左转三十度", "往前走到墙边",
    "don't stop", "Don’t stop!", "do not stop walking", "never stop", "can't stop now", "keep going", "walk forward", "turn left", "that's the top",
    "停车场", "去停车场那边", "不要 停", "不要停，继续走", "别停，往前", "停，不对，不要停", "stop. No, don't stop", "Stop? No, do not stop, keep going", "这里不能停", "千万不要停下来",
    "don't ever stop", "别再停了"))
    check(!MossRobotProtocol.isActiveStopCommand(go)) { "not a stop command: $go" }
  check(MossRobotProtocol.isNegatedStop("不要停") && MossRobotProtocol.isNegatedStop("don't stop") && !MossRobotProtocol.isNegatedStop("停下") &&
    !MossRobotProtocol.isNegatedStop("别撞了停下") && !MossRobotProtocol.isNegatedStop("Don't go there, stop!")) { "negation" }
  println("PASS voice stop: Chinese and English stop commands recognised clause by clause, their negations are not")

  // --- A stop is repeated; the tool arguments are checked against the gateway's rules before anything is sent ---
  var tries = 0; val pauses = ArrayList<Long>()
  check(RobotStop.retry(pauses::add) { tries++; RobotReply(RobotCodes.UNREACHABLE) }.code == RobotCodes.UNREACHABLE && tries == RobotStop.ATTEMPTS &&
    pauses == List(RobotStop.ATTEMPTS - 1) { RobotStop.RETRY_MS }) { "a lost stop: $tries tries, pauses $pauses" }
  tries = 0
  check(RobotStop.retry({}) { if(++tries < 2) RobotReply(RobotCodes.UNREACHABLE) else RobotReply("") }.ok && tries == 2) { "stops at the first answer" }
  tries = 0
  check(RobotStop.retry({}) { tries++; RobotReply(RobotCodes.NOT_CONFIGURED) }.code == RobotCodes.NOT_CONFIGURED && tries == 1) { "no token or address: no retry" }
  fun checked(tool: String, args: String) = MossRobotProtocol.checked(tool, JSONObject(args))
  val exec = MossRobotProtocol.EXECUTE_MOTION
  for((args, field) in listOf("""{"intent":"drive"}""" to "distance_cm", """{"intent":"drive","distance_cm":121}""" to "distance_cm", """{"intent":"drive","distance_cm":-120.5}""" to "distance_cm",
    """{"intent":"drive","distance_cm":true}""" to "distance_cm", """{"intent":"turn"}""" to "angle_deg", """{"intent":"turn","angle_deg":181}""" to "angle_deg",
    """{"intent":"side_step","direction":"left"}""" to "distance_cm", """{"intent":"side_step","direction":"left","distance_cm":4}""" to "distance_cm",
    """{"intent":"side_step","direction":"left","distance_cm":41}""" to "distance_cm", """{"intent":"side_step","direction":"up","distance_cm":20}""" to "direction",
    """{"intent":"side_step","distance_cm":20}""" to "direction", """{}""" to "instruction", """{"intent":"custom","instruction":"  "}""" to "instruction",
    """{"intent":"custom","instruction":"${"走".repeat(257)}"}""" to "instruction", """{"intent":"jump"}""" to "intent", """{"intent":"drive","distance_cm":30,"speed":"fast"}""" to "speed"))
    checked(exec, args).let { check(it.error == "invalid_argument:$field" && it.detail.isNotEmpty()) { "$args -> ${it.error} ${it.detail}" } }
  for(args in listOf("""{"intent":"drive","distance_cm":-120}""", """{"intent":"drive","distance_cm":120}""", """{"intent":"turn","angle_deg":-180}""", """{"intent":"turn","angle_deg":180}""",
    """{"intent":"side_step","direction":"right","distance_cm":5}""", """{"intent":"side_step","direction":"left","distance_cm":40}""", """{"instruction":"先向右转35度，然后往前走85厘米"}""",
    """{"intent":"custom","instruction":"${"走".repeat(256)}"}"""))
    check(checked(exec, args).error.isEmpty()) { "accepted: $args -> ${checked(exec, args).error}" }
  check(checked(exec, """{"intent":"drive","distance_cm":30,"speed":20}""").args.get("speed") == 30 && checked(exec, """{"intent":"drive","distance_cm":30,"speed":250}""").args.get("speed") == 100 &&
    checked(exec, """{"intent":"drive","distance_cm":30,"speed":69.6}""").args.get("speed") == 70 && !checked(exec, """{"intent":"drive","distance_cm":30}""").args.has("speed")) { "speed: a whole number in 30..100" }
  check(checked(exec, """{"intent":"drive","distance_cm":30,"token":"x","expected_stop_epoch":1}""").args.keySet() == setOf("intent", "distance_cm")) { "only the gateway's fields" }
  val gesture = MossRobotProtocol.GESTURE
  check(checked(gesture, """{"gesture":"wave","duration_s":0.1}""").args.getDouble("duration_s") == 0.8 && checked(gesture, """{"gesture":"wave","duration_s":99}""").args.getDouble("duration_s") == 10.0 &&
    checked(gesture, """{"gesture":"wave","duration_s":2.6}""").args.getDouble("duration_s") == 2.6 && checked(gesture, """{"duration_s":2}""").error == "invalid_argument:gesture" &&
    checked(gesture, """{"gesture":"wave","duration_s":"long"}""").error == "invalid_argument:duration_s") { "gesture duration 0.8..10" }
  check(checked(MossRobotProtocol.PLAY_MOTION, """{"loop":true}""").error == "invalid_argument:motion_name" && checked(MossRobotProtocol.PLAY_MOTION, """{"motion_name":"tiktok","loop":"yes"}""").error == "invalid_argument:loop" &&
    checked(MossRobotProtocol.PLAY_MOTION, """{"motion_name":"tiktok","loop":true,"x":1}""").let { it.error.isEmpty() && it.args.keySet() == setOf("motion_name", "loop") }) { "play_motion" }
  // The declared schema says what the gateway requires, so a plausible call is a valid one.
  val described = MossRobotProtocol.tools().associate { it.getString("name") to it.getJSONObject("parameters").getJSONObject("properties") }
  fun text(tool: String, field: String) = described.getValue(tool).getJSONObject(field).getString("description")
  check("drive requires distance_cm" in text(exec, "intent") && "turn requires angle_deg" in text(exec, "intent") && "side_step requires direction and distance_cm" in text(exec, "intent") &&
    "-120 to 120" in text(exec, "distance_cm") && "5 to 40" in text(exec, "distance_cm") && "-180 to 180" in text(exec, "angle_deg") && "30 to 100" in text(exec, "speed") &&
    "0.8 to 10" in text(gesture, "duration_s") && "256" in text(exec, "instruction")) { "ranges and requirements in the tool schema" }
  for((error, needle) in listOf("device_locked" to "unlock the phone", "camera_not_active" to "switch Live Talk to the camera", "camera_starting" to "still starting",
    "camera_backlogged" to "too slow", "camera_masked" to "privacy"))
    check(needle in MossRobotProtocol.failure(exec, MossRobotProtocol.CAMERA_UNAVAILABLE, error).output.getString("next")) { "camera refusal $error" }
  check("unlock" !in MossRobotProtocol.failure(exec, MossRobotProtocol.CAMERA_UNAVAILABLE, "camera_starting").output.getString("next")) { "a starting camera is not a locked phone" }
  check(saved.sessionKey() != saved.copy(endpoint = "http://192.168.1.21:8785").sessionKey() && saved.sessionKey() != saved.copy(tokenMasked = "••••ffff").sessionKey() &&
    saved.sessionKey() == saved.copy(fps = 2, enabled = false).sessionKey()) { "session key: address and token only" }
  println("PASS robot rules: stop retried up to ${RobotStop.ATTEMPTS} times; arguments checked against the gateway's ranges; schema states them; camera refusals name their cause")

  // --- A reply that talks instead of calling the tool ---
  for(talk in listOf("好的，我继续往前走。", "我再往右绕一下", "接下来我先左转，然后靠近绿墙", "还没走完，等它走完", "I'll walk forward a bit more.", "Let me turn left and go around it.",
    "It's still moving, I'll wait for it to finish."))
    check(MossRobotProtocol.unexecutedMotion(talk) != null) { "talk-only reply: $talk" }
  for(fine in listOf("", "已经到绿墙前面了。", "到了！", "MOZI 现在站在红桶旁边。", "需要我继续往前走吗？", "要不要我再往左转一点？", "It has arrived at the wall.", "Should I move it closer?",
    "I can see the robot facing the green wall."))
    check(MossRobotProtocol.unexecutedMotion(fine) == null) { "not a stall: $fine" }
  check(MossRobotProtocol.unexecutedRecovery("哎呀，它摔倒了，我把它扶起来") != null && MossRobotProtocol.unexecutedRecovery("It fell over, I'll stand it back up.") != null &&
    MossRobotProtocol.unexecutedRecovery("要我把它扶起来吗？") == null && MossRobotProtocol.unexecutedRecovery("天气不错") == null) { "recovery narration" }
  println("PASS stall detection: narrated movement and narrated recovery are told apart from arrival reports and questions")

  // --- What a result tells the model ---
  fun task(outcome: String, ok: Boolean, state: JSONObject = JSONObject().put("mozi_mode", "STAND").put("is_moving", false).put("fallen", false).put("stop_epoch", 9).put("cmd_seq", 40)) =
    JSONObject().put("task_id", "t-000001").put("kind", "execute_motion").put("status", "done").put("outcome", outcome).put("ok", ok)
      .put("steps_completed", 3).put("steps_total", 3).put("plan_summary", "turn, drive, turn").put("state", state)
  val arrived = MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task("arrived", true))
  check(arrived.follow == MossRobotProtocol.Follow.Move && arrived.output.getBoolean("ok") && arrived.output.getString("outcome") == "arrived" &&
    !arrived.output.has("code") && arrived.output.getString("next") == MossRobotProtocol.NEXT_MOVE && arrived.output.getInt("steps_total") == 3) { "arrived: ${arrived.output}" }
  check(arrived.output.getJSONObject("state").keySet() == setOf("mozi_mode", "is_moving", "fallen")) { "only useful state reaches the model: ${arrived.output}" }
  val fell = MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task("fallen", false, JSONObject().put("mozi_mode", "FALLEN").put("fallen", true)))
  check(fell.follow == MossRobotProtocol.Follow.Recover && !fell.output.getBoolean("ok") && fell.output.getString("code") == RobotCodes.NOT_READY &&
    "robot_recover" in fell.output.getString("next")) { "fallen: ${fell.output}" }
  val fellQuietly = MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task("arrived", true, JSONObject().put("mozi_mode", "FALLEN").put("fallen", true)))
  check(!fellQuietly.output.getBoolean("ok") && fellQuietly.follow == MossRobotProtocol.Follow.Recover) { "a fall in the state outranks the outcome" }
  val recovered = MossRobotProtocol.taskResult(MossRobotProtocol.RECOVER, task("recovered", true))
  check(recovered.follow == MossRobotProtocol.Follow.Move && recovered.output.getBoolean("ok") && "robot_execute_motion" in recovered.output.getString("next")) { "recovered" }
  for(outcome in listOf("stopped", "superseded_by_stop", "watchdog_stopped")) {
    val result = MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task(outcome, false))
    check(result.follow == MossRobotProtocol.Follow.None && result.output.getString("code") == RobotCodes.STOPPED && !result.output.getBoolean("ok")) { "$outcome: ${result.output}" }
  }
  for(outcome in listOf("estop", "disarm")) check(MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task(outcome, false)).output.getString("code") == RobotCodes.NOT_READY) { outcome }
  for(outcome in listOf("timeout", "failed", "noop", "recover_failed")) {
    val result = MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task(outcome, false))
    check(!result.output.getBoolean("ok") && !result.output.has("code") && result.follow == MossRobotProtocol.Follow.None) { "$outcome has no invented code: ${result.output}" }
  }
  check(MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task("blocked", false)).follow == MossRobotProtocol.Follow.Move) { "blocked asks for a detour" }
  // CON579-R1-M3: how the task ended outranks a fallen state. A stopped or failed task is reported, never retried by the model alone.
  val down = JSONObject().put("mozi_mode", "FALLEN").put("is_moving", false).put("fallen", true)
  for(tool in listOf(MossRobotProtocol.RECOVER, MossRobotProtocol.EXECUTE_MOTION)) {
    for(outcome in listOf("stopped", "superseded_by_stop", "watchdog_stopped")) {
      val result = MossRobotProtocol.taskResult(tool, task(outcome, false, down))
      check(result.follow == MossRobotProtocol.Follow.None && result.output.getString("code") == RobotCodes.STOPPED && !result.output.getBoolean("ok") &&
        result.output.getString("next") == MossRobotProtocol.NEXT_STOPPED + MossRobotProtocol.NEXT_LYING && result.output.getJSONObject("state").getBoolean("fallen")) { "$tool $outcome while down: ${result.output}" }
    }
    for(outcome in listOf("recover_failed", "failed", "timeout")) {
      val result = MossRobotProtocol.taskResult(tool, task(outcome, false, down))
      val next = result.output.getString("next")
      check(result.follow == MossRobotProtocol.Follow.None && !result.output.getBoolean("ok") && !result.output.has("code") && result.output.getString("outcome") == outcome &&
        next != MossRobotProtocol.NEXT_RECOVER && "right now" !in next && "user asks" in next) { "$tool $outcome while down: ${result.output}" }
    }
    for(outcome in listOf("estop", "disarm")) {
      val result = MossRobotProtocol.taskResult(tool, task(outcome, false, down))
      check(result.follow == MossRobotProtocol.Follow.None && result.output.getString("code") == RobotCodes.NOT_READY && "re-enabled" in result.output.getString("next")) { "$tool $outcome while down: ${result.output}" }
    }
  }
  check(MossRobotProtocol.taskResult(MossRobotProtocol.RECOVER, task("recover_failed", false, down)).output.getString("next") == MossRobotProtocol.NEXT_RECOVER_FAILED &&
    "unless the user asks" in MossRobotProtocol.NEXT_RECOVER_FAILED) { "a failed stand-up is reported and waits for the user" }
  check(MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task("blocked", false, down)).follow == MossRobotProtocol.Follow.Recover) { "a walk that ended on the floor still asks for recover" }
  check(MossRobotProtocol.taskResult(MossRobotProtocol.PLAY_MOTION, task("finished", true)).follow == MossRobotProtocol.Follow.None) { "a finished routine expects nothing" }
  val unreachable = MossRobotProtocol.failure(MossRobotProtocol.EXECUTE_MOTION, RobotCodes.UNREACHABLE, "SocketTimeoutException")
  check(!unreachable.output.getBoolean("ok") && unreachable.output.getString("code") == RobotCodes.UNREACHABLE && unreachable.follow == MossRobotProtocol.Follow.None) { "unreachable" }
  check(MossRobotProtocol.failure(MossRobotProtocol.EXECUTE_MOTION, RobotCodes.NOT_READY, "robot_not_ready:fallen").follow == MossRobotProtocol.Follow.Recover) { "not ready because fallen -> recover" }
  check(MossRobotProtocol.done(MossRobotProtocol.STOP, null).output.getString("next") == MossRobotProtocol.NEXT_STOPPED) { "stop result" }
  check(RobotStatus.of("", null, false, false).first == "connecting" && RobotStatus.of(RobotCodes.UNREACHABLE, null, false, false) == ("unreachable" to RobotCodes.UNREACHABLE) &&
    RobotStatus.of(RobotCodes.UNAUTHORIZED, JSONObject(), false, false).first == "unauthorized" && RobotStatus.of("", JSONObject().put("mozi_mode", "STAND"), false, false).first == "ready" &&
    RobotStatus.of("", JSONObject().put("mozi_mode", "STAND").put("is_moving", true), false, false).first == "moving" && RobotStatus.of("", JSONObject().put("mozi_mode", "STAND"), true, false).first == "moving" &&
    RobotStatus.of("", JSONObject().put("mozi_mode", "FALLEN"), true, true).first == "fallen" && RobotStatus.of("", JSONObject().put("mozi_mode", "STAND"), false, true) == ("stopped" to RobotCodes.STOPPED) &&
    RobotStatus.of("", JSONObject().put("mozi_mode", "ESTOP"), false, false) == ("stopped" to RobotCodes.NOT_READY)) { "link states" }
  println("PASS robot results: real outcome and state, section-2 codes only, and a next step that arms the guard only when another call is due")

  // --- Stall guard: at most two reminders per episode ---
  val move = MossRobotProtocol.Follow.Move
  var guard = RobotStallGuard()
  guard.arm(move, 1L, 1_000L)
  check(guard.due(7_000L, 1L, speaking = false, moving = false, fallen = false) == null) { "silence is tolerated for a while" }
  check(guard.due(7_600L, 1L, speaking = true, moving = false, fallen = false) == null && guard.due(7_600L, 1L, speaking = false, moving = true, fallen = false) == null) { "waits while someone speaks or the robot moves" }
  check(guard.due(7_600L, 1L, speaking = false, moving = false, fallen = false) == MossRobotProtocol.NUDGE_MOVE && guard.nudges == 1) { "silence -> first reminder" }
  check(guard.due(7_700L, 1L, speaking = false, moving = false, fallen = false) == null) { "no reminder straight after one" }
  guard.replyStarted(); guard.replyEnded("好的，我继续往前走", 9_000L)
  check(guard.due(9_500L, 1L, false, false, false) == null && guard.due(10_000L, 1L, false, false, false) == MossRobotProtocol.NUDGE_MOVE && guard.nudges == 2) { "talk-only reply -> second reminder" }
  guard.replyEnded("我马上往前走", 11_000L)
  check(!guard.armed && guard.due(60_000L, 1L, false, false, false) == null) { "never more than two reminders" }
  guard.arm(move, 1L, 61_000L)
  check(!guard.armed) { "the episode stays spent until the user speaks" }
  guard.userInput(); guard.arm(move, 1L, 62_000L)
  check(guard.armed && guard.nudges == 0) { "a new user input starts a new episode" }
  guard.replyEnded("已经到绿墙前面了。", 63_000L)
  check(!guard.armed) { "an arrival report ends the watch" }
  guard.arm(move, 1L, 64_000L); guard.toolCalled(stop = false)
  check(!guard.armed && guard.due(99_000L, 1L, false, false, false) == null) { "a robot tool call disarms" }
  guard.arm(move, 1L, 100_000L)
  check(guard.due(120_000L, 2L, false, false, false) == null && !guard.armed) { "a stop since arming cancels the reminder" }
  guard = RobotStallGuard()
  guard.arm(MossRobotProtocol.Follow.Recover, 1L, 0L)
  check(guard.due(5_000L, 1L, false, false, fallen = true) == MossRobotProtocol.NUDGE_RECOVER) { "still on the floor -> recover reminder" }
  guard.replyEnded("它看起来不太好。", 6_000L)
  check(guard.due(8_500L, 1L, false, false, fallen = true) == MossRobotProtocol.NUDGE_RECOVER && !guard.armed) { "after a fall any reply without the tool is a stall" }
  guard.userInput(); guard.arm(MossRobotProtocol.Follow.Recover, 1L, 10_000L)
  check(guard.due(20_000L, 1L, false, false, fallen = false) == null && !guard.armed) { "already standing: nothing to remind" }
  guard.arm(MossRobotProtocol.Follow.None, 1L, 0L)
  check(!guard.armed) { "a final result arms nothing" }
  println("PASS stall guard: silence and talk-only replies get at most two reminders; user input, a tool call or a stop end it")

  // --- R6-M1: the result of a motion that ended after its call was answered ---
  fun task(outcome: String, state: JSONObject) = JSONObject().put("task_id", "t-1").put("status", "done").put("outcome", outcome).put("ok", outcome in setOf("arrived", "finished"))
    .put("steps_completed", 1).put("steps_total", 2).put("plan_summary", "plan").put("state", state)
  val standing = JSONObject().put("mozi_mode", "STAND").put("is_moving", false).put("fallen", false).put("stop_epoch", 9).put("nav_status", "idle")
  val lying = JSONObject().put("mozi_mode", "FALLEN").put("is_moving", false).put("fallen", true).put("stop_epoch", 9).put("nav_status", "idle")
  // With the gateway's record it is exactly the tool result: same fields, same hint, same follow.
  for((tool, outcome, state) in listOf(Triple(MossRobotProtocol.EXECUTE_MOTION, "arrived", standing), Triple(MossRobotProtocol.EXECUTE_MOTION, "fallen", lying),
    Triple(MossRobotProtocol.EXECUTE_MOTION, "blocked", standing), Triple(MossRobotProtocol.PLAY_MOTION, "fallen", lying), Triple(MossRobotProtocol.PLAY_MOTION, "watchdog_stopped", lying),
    Triple(MossRobotProtocol.EXECUTE_MOTION, "timeout", lying), Triple(MossRobotProtocol.PLAY_MOTION, "estop", standing))) {
    val late = MossRobotProtocol.late(tool, task(outcome, state), null); val plain = MossRobotProtocol.taskResult(tool, task(outcome, state))
    check(late.result.output.toString() == plain.output.toString() && late.result.follow == plain.follow && late.aloud) { "$tool $outcome: the late result is the tool result, with a turn: ${late.result.output}" }
    check(!late.result.output.getJSONObject("state").has("stop_epoch")) { "no counters in the state" }
  }
  check(MossRobotProtocol.late(MossRobotProtocol.PLAY_MOTION, task("watchdog_stopped", lying), null).result.let { it.follow == MossRobotProtocol.Follow.None && it.output.getString("next") == MossRobotProtocol.NEXT_STOPPED + MossRobotProtocol.NEXT_LYING }) {
    "a stop at the robot is reported and never asks for a recovery, also with MOZI lying" }
  val finished = MossRobotProtocol.late(MossRobotProtocol.PLAY_MOTION, task("finished", standing), null)
  check(!finished.aloud && finished.result.follow == MossRobotProtocol.Follow.None && finished.result.output.getBoolean("ok") && "Tell the user" !in finished.result.output.getString("next")) { "a routine that just finished is silent context: ${finished.result.output}" }
  // CON579-R7-M1. Without the record why the motion ended is not known. What is observed is said (the watchdog's status, motors off,
  // a stop counter that moved on, MOZI's posture) and nothing is followed: MOZI on the floor is not "it fell, stand it up", and
  // MOZI on its feet is not "go on to the next segment".
  val none = MossRobotProtocol.Follow.None
  fun JSONObject.asksToMove() = getString("next").let { "right now" in it || " now" in it || MossRobotProtocol.EXECUTE_MOTION in it || "next segment" in it ||
    MossRobotProtocol.RECOVER in it && "call ${MossRobotProtocol.RECOVER} only when the user asks" !in it }
  for(tool in listOf(MossRobotProtocol.EXECUTE_MOTION, MossRobotProtocol.RECOVER, MossRobotProtocol.PLAY_MOTION)) for(state in listOf(lying, standing)) for(stopped in listOf(true, false)) {
    val late = MossRobotProtocol.late(tool, null, state, stopped); val out = late.result.output; val down = state === lying
    check(late.result.follow == none && !out.getBoolean("ok") && out.getString("outcome_source") == "robot_state" && !out.asksToMove() &&
      out.getJSONObject("state").getString("mozi_mode") == state.getString("mozi_mode") && (MossRobotProtocol.NEXT_LYING in out.getString("next")) == down) {
      "$tool lying=$down stopped=$stopped: observed, never followed: $out" }
    if(stopped) check(late.aloud && out.getString("outcome") == "stopped" && out.getString("code") == RobotCodes.STOPPED && out.getString("next").startsWith(MossRobotProtocol.NEXT_STOPPED)) {
      "$tool lying=$down: the stop counter moved on: stopped at the robot: $out" }
    else check(out.getString("outcome") == "unknown" && !out.has("code") && out.getString("next").startsWith(MossRobotProtocol.NEXT_LATE_UNKNOWN) &&
      late.aloud == (down || tool != MossRobotProtocol.PLAY_MOTION)) { "$tool lying=$down: unknown, told to the user unless a routine just ended with MOZI on its feet: $out" }
  }
  val byState = MossRobotProtocol.late(MossRobotProtocol.EXECUTE_MOTION, null, lying)
  check(byState.result.output.getString("outcome") != "fallen" && byState.result.output.getString("next") != MossRobotProtocol.NEXT_RECOVER) { "on the floor with no record is not a known fall: ${byState.result.output}" }
  val watchdog = MossRobotProtocol.late(MossRobotProtocol.EXECUTE_MOTION, null, JSONObject(lying.toString()).put("nav_status", "watchdog_stopped"))
  check(watchdog.aloud && watchdog.result.follow == none && watchdog.result.output.let { it.getString("code") == RobotCodes.STOPPED && it.getString("outcome") == "watchdog_stopped" && !it.asksToMove() }) {
    "the watchdog's stop shows in the state and comes before the posture: ${watchdog.result.output}" }
  val motorsOff = MossRobotProtocol.late(MossRobotProtocol.PLAY_MOTION, null, JSONObject(standing.toString()).put("mozi_mode", "ESTOP"))
  check(motorsOff.aloud && motorsOff.result.follow == none && motorsOff.result.output.getString("outcome") == "estop") { "motors off: ${motorsOff.result.output}" }
  val unknownWalk = MossRobotProtocol.late(MossRobotProtocol.EXECUTE_MOTION, null, standing)
  check("Do not claim MOZI arrived" in unknownWalk.result.output.getString("next") && "Tell the user" in unknownWalk.result.output.getString("next")) { "no arrival is made up: ${unknownWalk.result.output}" }
  val unknownRoutine = MossRobotProtocol.late(MossRobotProtocol.PLAY_MOTION, null, standing)
  check(!unknownRoutine.aloud && "Tell the user" !in unknownRoutine.result.output.getString("next")) { "a silent note does not ask the model to speak: ${unknownRoutine.result.output}" }
  // With the record, a stop counter that moved on means MOZI was stopped at the robot after the motion ended: a result that
  // would send the model on says ROBOT_STOPPED instead; one that asks for nothing anyway stays the gateway's own.
  for((outcome, state) in listOf("arrived" to standing, "fallen" to lying, "blocked" to standing)) {
    val after = MossRobotProtocol.late(MossRobotProtocol.EXECUTE_MOTION, task(outcome, state), null, stopped = true)
    check(after.aloud && after.result.follow == none && after.result.output.let { it.getString("code") == RobotCodes.STOPPED && it.getString("error") == "stopped_after_finish" && !it.asksToMove() &&
      it.getString("next") == MossRobotProtocol.NEXT_STOPPED + if(state === lying) MossRobotProtocol.NEXT_LYING else "" }) { "$outcome, then stopped at the robot: ${after.result.output}" }
  }
  check(MossRobotProtocol.late(MossRobotProtocol.EXECUTE_MOTION, task("stopped", lying), null, stopped = true).result.output.toString() ==
    MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task("stopped", lying)).output.toString()) { "a recorded stop is told as recorded" }
  check(MossRobotProtocol.failure(MossRobotProtocol.EXECUTE_MOTION, RobotCodes.REJECTED, "unknown_task").let { it.follow == none && "Correct the arguments" !in it.output.getString("next") &&
    "how it ended is unknown" in it.output.getString("next") }) { "a task the gateway no longer knows is not an argument to correct" }
  val nothing = MossRobotProtocol.late(MossRobotProtocol.EXECUTE_MOTION, null, null)
  check(nothing.result.output.getString("outcome") == "unknown" && !nothing.result.output.has("state")) { "no state at all: still no invented outcome" }
  // Both messages fit one append, name the tool and are marked as not the user's words.
  for(late in listOf(byState, unknownWalk, MossRobotProtocol.late(MossRobotProtocol.EXECUTE_MOTION, task("arrived", standing), null))) {
    val note = MossRobotProtocol.lateNote(late.result); val cue = MossRobotProtocol.lateCue(late.result)
    check(note.length <= MossWireProtocol.APPEND_CHARS && cue.length <= MossWireProtocol.APPEND_CHARS) { "one append each: ${note.length} ${cue.length}" }
    check(note.startsWith("Robot control note, not said by the user") && cue.startsWith("Robot control note, not said by the user") && MossRobotProtocol.EXECUTE_MOTION in note &&
      JSONObject(note.substringAfter("): ")).toString() == late.result.output.toString() && cue.endsWith(late.result.output.getString("next"))) { "the note carries the whole result, the cue what to do: $cue" }
  }
  for(needle in listOf("status running or looping true", "robot control note", "treat it exactly like a tool result")) check(needle in MossRobotProtocol.INSTRUCTIONS) { "robot prompt misses: $needle" }
  check(MossRobotProtocol.NEXT_RUNNING.endsWith(MossRobotProtocol.NEXT_LATE) && MossRobotProtocol.NEXT_LOOPING.endsWith(MossRobotProtocol.NEXT_LATE)) { "both early answers announce the note" }
  // The guard gives the turn once, when nobody speaks, and watches from there like after any result.
  guard = RobotStallGuard()
  guard.announce("cue", MossRobotProtocol.Follow.Recover, 4L)
  check(guard.waiting && !guard.armed) { "a late result waits for its turn" }
  guard.replyStarted(); guard.replyEnded("它跳得真不错。", 500L)
  check(guard.waiting && guard.due(600L, 4L, speaking = true, moving = false, fallen = true) == null && guard.due(600L, 4L, speaking = false, moving = true, fallen = true) == null) { "it waits while someone speaks or the robot moves, whatever reply ends meanwhile" }
  check(guard.due(1_000L, 4L, false, false, fallen = true) == "cue" && !guard.waiting && guard.armed && guard.nudges == 0) { "then it is given once, and is not a reminder" }
  check(guard.due(1_100L, 4L, false, false, fallen = true) == null) { "once" }
  check(guard.due(1_000L + RobotStallGuard.RECOVER_SILENCE_MS, 4L, false, false, fallen = true) == MossRobotProtocol.NUDGE_RECOVER && guard.nudges == 1) { "silence after it is a stall like after any result" }
  check(guard.due(1_000L + 2 * RobotStallGuard.RECOVER_SILENCE_MS, 4L, false, false, fallen = true) == MossRobotProtocol.NUDGE_RECOVER && !guard.armed) { "two reminders at most" }
  guard = RobotStallGuard(); guard.announce("cue", move, 4L)
  check(guard.due(1_000L, 5L, false, false, false) == null && !guard.waiting && !guard.armed) { "a stop since voids it" }
  guard.announce("cue", move, 5L); guard.userInput()
  check(!guard.waiting && guard.due(1_000L, 5L, false, false, false) == null) { "the user's new words make the turn unnecessary" }
  guard.announce("cue", move, 5L); guard.toolCalled(stop = false)
  check(!guard.waiting) { "so does a robot tool call of the model's own" }
  guard.announce("cue", MossRobotProtocol.Follow.None, 5L)
  check(guard.due(1_000L, 5L, false, false, false) == "cue" && !guard.armed && guard.due(60_000L, 5L, false, false, false) == null) { "a result that asks for nothing gets its turn and no reminder" }
  println("PASS late result (R6-M1, R7-M1): with the task's record it is the tool result; without it only what is observed is said, no fall or arrival is made up and nothing is followed; " +
    "a stop counter that moved on is a stop at the robot, with or without the record; " +
    "one silent note plus one turn that waits for a quiet moment, then the bounded reminder")

  // --- A stop made at the robot keeps every result from sending the model on: one rule, for a call that waited for its task and for a late result ---
  val EXEC = MossRobotProtocol.EXECUTE_MOTION
  // The counter comparison. -1: the gateway's answer carried none, so nothing is claimed. A counter that fell behind is a restarted gateway, not a stop.
  check(MossRobotProtocol.stoppedAtRobot(3L, 4L) && MossRobotProtocol.stoppedAtRobot(3L, null, 4L) && MossRobotProtocol.stoppedAtRobot(3L, 3L, 5L) && MossRobotProtocol.stoppedAtRobot(0L, 1L)) { "a later counter, in either report, is a stop at the robot" }
  check(!MossRobotProtocol.stoppedAtRobot(3L, 3L) && !MossRobotProtocol.stoppedAtRobot(3L, 3L, null) && !MossRobotProtocol.stoppedAtRobot(3L) && !MossRobotProtocol.stoppedAtRobot(3L, null, null) &&
    !MossRobotProtocol.stoppedAtRobot(4L, 3L) && !MossRobotProtocol.stoppedAtRobot(-1L, 9L)) { "the same counter, none, an older one or an unknown acceptance is not" }
  check(MossRobotProtocol.stopEpoch(standing) == 9L && MossRobotProtocol.stopEpoch(null) == null && MossRobotProtocol.stopEpoch(JSONObject().put("stop_epoch", "9")) == null) { "the counter is read from a state as a number only" }
  fun plan(kind: String, outcome: String, state: JSONObject, done: Int = 3, total: Int = 3) = JSONObject().put("task_id", "t-7").put("kind", kind).put("status", "done").put("outcome", outcome)
    .put("ok", outcome in setOf("arrived", "idle", "recovered", "finished")).put("steps_completed", done).put("steps_total", total).put("plan_summary", "turn, drive, turn").put("state", state)
  val accepted = 9L
  fun JSONObject.at(epoch: Long) = JSONObject(toString()).put("stop_epoch", epoch)
  // Arrived, fallen, blocked: each would send the model on. With the counter moved on since the motion was accepted, none does.
  for((outcome, state, plain) in listOf(Triple("arrived", standing, MossRobotProtocol.NEXT_MOVE), Triple("fallen", lying, MossRobotProtocol.NEXT_RECOVER), Triple("blocked", standing, null))) {
    val task = plan("execute_motion", outcome, state.at(accepted + 1))
    val result = MossRobotProtocol.finished(EXEC, task, MossRobotProtocol.stoppedAtRobot(accepted, MossRobotProtocol.stopEpoch(task.getJSONObject("state"))))
    val out = result.output
    check(result.follow == none && !out.getBoolean("ok") && out.getString("code") == RobotCodes.STOPPED && out.getString("error") == "stopped_after_finish" && out.getBoolean("motion_finished") &&
      !out.asksToMove() && out.getString("next") == MossRobotProtocol.NEXT_STOPPED + if(state === lying) MossRobotProtocol.NEXT_LYING else "") { "$outcome, then stopped at the robot: $out" }
    check(!out.getJSONObject("state").has("stop_epoch") && out.getJSONObject("state").getBoolean("fallen") == (state === lying)) { "$outcome: the state it carries is the robot's, without counters: $out" }
    // The counter unchanged: the closed loop as it was, field by field.
    val same = plan("execute_motion", outcome, state.at(accepted))
    val kept = MossRobotProtocol.finished(EXEC, same, MossRobotProtocol.stoppedAtRobot(accepted, MossRobotProtocol.stopEpoch(same.getJSONObject("state")), accepted))
    val was = MossRobotProtocol.taskResult(EXEC, same)
    check(kept.output.toString() == was.output.toString() && kept.follow == was.follow && kept.follow != none && (plain == null || kept.output.getString("next") == plain)) { "$outcome, counter unchanged: unchanged: ${kept.output}" }
    // The late result of the same record is the same result: one rule, one implementation.
    for(stopped in listOf(true, false)) check(MossRobotProtocol.late(EXEC, task, null, stopped).result.let { it.output.toString() == MossRobotProtocol.finished(EXEC, task, stopped).output.toString() &&
      it.follow == MossRobotProtocol.finished(EXEC, task, stopped).follow }) { "$outcome stopped=$stopped: a late result and a call's result are one" }
  }
  // A plan of several steps: the whole of it done and nobody stopped MOZI: the steps and the next segment. Stopped at the robot, done or not: a stop.
  val wholePlan = MossRobotProtocol.finished(EXEC, plan("execute_motion", "arrived", standing), stopped = false)
  check(wholePlan.follow == MossRobotProtocol.Follow.Move && wholePlan.output.let { it.getInt("steps_completed") == 3 && it.getInt("steps_total") == 3 && it.getString("plan_summary") == "turn, drive, turn" &&
    it.getString("next") == MossRobotProtocol.NEXT_MOVE }) { "a finished plan: ${wholePlan.output}" }
  for((outcome, done) in listOf("arrived" to 3, "blocked" to 1)) check(MossRobotProtocol.finished(EXEC, plan("execute_motion", outcome, standing, done), stopped = true).let {
    it.follow == none && it.output.getString("code") == RobotCodes.STOPPED && it.output.getString("error") == "stopped_after_finish" && !it.output.asksToMove() }) { "a plan that ended $outcome after $done of 3 steps, then stopped at the robot" }
  // robot_recover. Starting a recovery advances the gateway's counter, and its 202 carries the advanced one: that is the acceptance counter,
  // so the recovery's own advance is not a stop and "recovered" keeps its next step.
  val before = 9L; val after = 10L
  val stoodUp = plan("recover", "recovered", standing.at(after), 1, 1)
  val recoveredResult = MossRobotProtocol.finished(MossRobotProtocol.RECOVER, stoodUp, MossRobotProtocol.stoppedAtRobot(after, after, MossRobotProtocol.stopEpoch(stoodUp.getJSONObject("state"))))
  check(recoveredResult.follow == MossRobotProtocol.Follow.Move && recoveredResult.output.let { it.getBoolean("ok") && it.getString("outcome") == "recovered" && it.getString("next") == MossRobotProtocol.NEXT_RECOVERED &&
    !it.has("code") }) { "a recovery that succeeded: ${recoveredResult.output}" }
  check(MossRobotProtocol.stoppedAtRobot(before, after)) { "the counter from before the request would take the recovery's own advance for a stop: the acceptance counter has to be the 202's" }
  // Stopped at the robot after it stood up: one more advance, and that one counts.
  check(MossRobotProtocol.finished(MossRobotProtocol.RECOVER, plan("recover", "recovered", standing.at(after + 1), 1, 1), MossRobotProtocol.stoppedAtRobot(after, after + 1)).let {
    it.follow == none && it.output.getString("error") == "stopped_after_finish" && it.output.getString("next") == MossRobotProtocol.NEXT_STOPPED }) { "recovered, then stopped at the robot" }
  // Results that ask for nothing anyway stay the gateway's own, whatever the counter says.
  for((tool, outcome, state) in listOf(Triple(EXEC, "stopped", lying), Triple(EXEC, "superseded_by_stop", standing), Triple(EXEC, "watchdog_stopped", lying), Triple(EXEC, "timeout", standing),
    Triple(EXEC, "failed", lying), Triple(EXEC, "noop", standing), Triple(EXEC, "estop", standing), Triple(MossRobotProtocol.RECOVER, "recover_failed", lying), Triple(MossRobotProtocol.PLAY_MOTION, "finished", standing))) {
    val task = plan(MossRobotProtocol.taskKind(tool), outcome, state.at(accepted + 1))
    val result = MossRobotProtocol.finished(tool, task, stopped = true); val was = MossRobotProtocol.taskResult(tool, task)
    check(result.follow == none && was.follow == none && result.output.toString() == was.output.toString() && result.output.optString("error") != "stopped_after_finish") { "$tool $outcome: told as the gateway recorded it: ${result.output}" }
  }
  println("PASS stop at the robot, every result: a stop counter later than the one a motion was accepted under turns arrived, fallen, blocked and recovered into ROBOT_STOPPED with no follow, " +
    "for a call's own result and a late one alike; the same counter leaves the result untouched; a recovery's own advance is not a stop; results that ask for nothing stay as recorded")
}
