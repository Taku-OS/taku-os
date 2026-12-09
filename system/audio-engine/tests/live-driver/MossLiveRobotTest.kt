// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

private fun MossLiveDriver.set(name: String, value: Any?) {
  javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
}
private fun MossLiveDriver.get(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun MossLiveDriver.invoke(name: String, vararg args: Any?) = javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
private fun MossLiveDriver.drain() {
  @Suppress("UNCHECKED_CAST") val queue = get("work") as ArrayBlockingQueue<Any>
  while(true) invoke("handle", queue.poll() ?: break)
}
private fun MossLiveDriver.sent(): List<JSONObject> = (get("socket") as WebSocket).messages.map(::JSONObject)
private fun MossLiveDriver.fast() = get("robot") as RobotFastPath
private fun MossLiveDriver.io() = get("io") as LiveAudioIo
private fun MossLiveDriver.event(event: MossWireProtocol.Event) { invoke("conversation", event) }
private fun MossLiveDriver.call(id: String, name: String, args: String = "{}") = event(MossWireProtocol.Event.ToolCall(id, name, args, "async_effect"))
private fun MossLiveDriver.say(text: String, final: Boolean = true) = event(MossWireProtocol.Event.InputTranscript("turn", text, final))
/** The parsed `function_call_output` this driver sent for [call], or null. */
private fun MossLiveDriver.outputFor(call: String): JSONObject? = sent().filter { it.optString("action") == "conversation.item.create" }
  .map { it.getJSONObject("item") }.lastOrNull { it.getString("call_id") == call }?.let { JSONObject(it.getString("output")) }
private fun MossLiveDriver.outputs(call: String) = sent().count { it.optString("action") == "conversation.item.create" && it.getJSONObject("item").getString("call_id") == call }
private fun MossLiveDriver.responseCreates(call: String) = sent().count { it.optString("action") == "response.create" && it.toString().contains("\"$call\"") }
private fun MossLiveDriver.notes() = sent().filter { it.optString("action") == "session.thinking.append" }.map { it.toString() }
private fun MossLiveDriver.commentaries() = sent().filter { it.optString("action") == "session.commentary.append" }.map { it.getString("content") }
private fun tick(ms: Long) { SystemClock.now += ms }

/** A scriptable gateway: counts what the driver asked of it and answers from its fields. No network. */
private class FakeLink : RobotLink {
  var epoch = 3L; var mode = "STAND"; var moving = false
  var stops = 0; var heartbeats = 0; var states = 0; var closed = false
  val started = ArrayList<Pair<String, JSONObject>>()
  /** The code the next calls fail with ("" answers normally). */
  var fail = ""
  /** Only the stop fails with this code, like a lost stop request while the heartbeat's warm connection still works. */
  var stopFail = ""
  /** Only following a started task fails with this code. */
  var pollFail = ""
  /** The gateway reports a task of its own still running (a looping routine, a walk that outlasted its call). */
  var activeTask = false
  /** Starting a recovery advances the gateway's stop epoch, as the real one does. */
  var recoverBumps = false
  var outcome = "arrived"
  val gestures = ArrayList<JSONObject>()
  private var tasks = 0
  private fun robotState(): JSONObject = JSONObject().put("mozi_mode", mode).put("is_moving", moving).put("fallen", mode == "FALLEN").put("stop_epoch", epoch)
    .put("cmd_seq", 1).put("vision_only", true).put("nav_status", "idle")
    .put("active_task", if(activeTask) JSONObject().put("task_id", "t-loop").put("kind", "play_motion").put("status", "running") else JSONObject.NULL)
  private fun answer(body: JSONObject = JSONObject()) = if(fail.isEmpty()) RobotReply("", body.put("ok", true)) else RobotReply(fail, error = "scripted")
  override fun health() = answer(JSONObject().put("api", "taku-robot/1"))
  override fun state(): RobotReply { states++; return answer(JSONObject().put("state", robotState())) }
  override fun heartbeat(): RobotReply { heartbeats++; return answer(JSONObject().put("state", robotState())) }
  override fun stop(): RobotReply {
    stops++
    if(stopFail.isNotEmpty()) return RobotReply(stopFail, error = "scripted")
    if(fail.isEmpty()) { epoch++; moving = false; activeTask = false }
    return answer(JSONObject().put("action", "stop").put("state", robotState()))
  }
  private fun start(kind: String, args: JSONObject, expected: Long): RobotReply {
    if(fail.isNotEmpty()) return answer()
    if(expected != epoch) return RobotReply(RobotCodes.STOPPED, JSONObject().put("ok", false).put("error", "superseded_by_stop").put("stop_epoch", epoch), "superseded_by_stop")
    if(kind != "recover" && mode != "STAND") return RobotReply(RobotCodes.NOT_READY, error = "robot_not_ready:${mode.lowercase()}")
    started.add(kind to JSONObject(args.toString()).put("expected_stop_epoch", expected))
    if(kind == "recover") { mode = "STAND"; if(recoverBumps) epoch++ }
    return answer(JSONObject().put("task_id", "t-${++tasks}").put("stop_epoch", epoch))
  }
  override fun executeMotion(args: JSONObject, expectedStopEpoch: Long) = start("execute_motion", args, expectedStopEpoch)
  override fun recover(expectedStopEpoch: Long) = start("recover", JSONObject(), expectedStopEpoch)
  override fun playMotion(args: JSONObject, expectedStopEpoch: Long) = start("play_motion", args, expectedStopEpoch)
  override fun gesture(args: JSONObject): RobotReply {
    gestures.add(JSONObject(args.toString()))
    return answer(JSONObject().put("gesture", args.optString("gesture")).put("state", robotState()))
  }
  override fun awaitTask(taskId: String, budgetMs: Long, cancelled: () -> Boolean): RobotReply {
    if(pollFail.isNotEmpty()) return RobotReply(pollFail, error = "scripted")
    val kind = started.last().first
    val result = if(outcome != "arrived") outcome else if(kind == "recover") "recovered" else if(kind == "play_motion") "finished" else "arrived"
    if(result == "fallen") mode = "FALLEN"
    return answer(JSONObject().put("task", JSONObject().put("task_id", taskId).put("kind", kind).put("status", "done").put("outcome", result)
      .put("ok", result in setOf("arrived", "recovered", "finished")).put("steps_completed", 1).put("steps_total", 1).put("plan_summary", "plan").put("state", robotState())))
  }
  override fun close() { closed = true }
}

/** Runs stops at once and keeps tasks until the test runs them, like a motion still under way. No timers, no sleeps. */
private class ManualRunner : RobotFastPath.Runner {
  val tasks = ArrayDeque<() -> Unit>()
  var beat: (() -> Boolean)? = null
  override fun stop(block: () -> Unit) = block()
  override fun task(block: () -> Unit) { tasks.addLast(block) }
  override fun heartbeat(intervalMs: Long, beat: () -> Boolean) { this.beat = beat }
  override fun pause(ms: Long) {}
  fun run() { while(true) (tasks.removeFirstOrNull() ?: break)() }
}

private val live = mutableListOf<LiveAudioEvent>()
private fun robots() = live.filterIsInstance<LiveAudioEvent.Robot>()
private class Rig(val driver: MossLiveDriver, val link: FakeLink, val runner: ManualRunner)
private fun driver(robot: Boolean = true, video: String? = null, handshake: Boolean = false): Rig {
  val link = FakeLink(); val runner = ManualRunner()
  val driver = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = video), null,
    robotMode = if(robot) RobotMode(link, 4, runner) else null)
  driver.set("sink", object : AudioDriver.Sink {
    override fun ready() {}; override fun text(text: String, final: Boolean) {}
    override fun completed() {}; override fun failed(code: String) { error(code) }; override fun released(restored: Boolean) {}
    override fun live(event: LiveAudioEvent) { live.add(event) }
  })
  driver.set("socket", WebSocket())
  if(handshake) {
    driver.invoke("handleEvent", MossWireProtocol.Event.SessionAttached("provider-1"))
    driver.invoke("handleEvent", MossWireProtocol.Event.MediaConfigured(48000, "h264", null))
    driver.invoke("handleEvent", MossWireProtocol.Event.SessionUpdated(null))
  } else { driver.set("videoCodec", "h264"); driver.invoke("ready") }
  driver.drain()
  return Rig(driver, link, runner)
}
/** A robot call, run to its result, confirmed by the provider. */
private fun Rig.complete(id: String, name: String, args: String = "{}") {
  driver.call(id, name, args); runner.run(); driver.drain()
  driver.event(MossWireProtocol.Event.ItemCreated(id)); driver.drain()
}
/** The model answers aloud with [text] and its reply ends, with no tool call. */
private fun Rig.reply(run: String, text: String) {
  driver.event(MossWireProtocol.Event.AudioStarted(run, "t"))
  driver.event(MossWireProtocol.Event.OutputTranscript(run, "t", text, true))
  driver.event(MossWireProtocol.Event.ResponseEnded(run, "t", "completed"))
  driver.io().outputs.clear()
}
private fun Rig.turn() { driver.invoke("robotTurn", driver.fast(), SystemClock.now) }

/**
 * MossLiveDriver's robot fast path against a scripted gateway: routing of `robot_*` calls, the
 * immediate stop, the asynchronous result round trip, every lifecycle stop, standby held off while
 * the robot works, the local voice stop and the bounded stall reminders. Android, the socket and the
 * gateway are fakes; nothing here proves how the real provider reacts.
 */
fun main() {
  // --- Robot mode off: nothing robot-related exists ---
  val off = driver(robot = false, handshake = true)
  val update = off.driver.sent().single { it.optString("action") == "session.update" }
  check(update.toString() == JSONObject(MossWireProtocol.sessionUpdate(emptyList())).toString()) { "session.update with robot mode off is the plain one" }
  check("robot" !in update.toString().lowercase()) { "no robot tools or wording when off" }
  check(off.driver.get("robot") == null && off.driver.get("videoWanted") == "screen") { "no fast path; screen sharing stays the default" }
  off.driver.say("往前走")
  off.driver.call("off-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  off.driver.call("off-2", "robot_stop"); off.driver.drain()
  check(off.driver.outputFor("off-1")!!.getString("code") == "ROBOT_DISABLED" && off.driver.outputFor("off-2")!!.getString("code") == "ROBOT_DISABLED") { "robot calls are refused, the conversation goes on" }
  check(off.link.stops == 0 && off.link.heartbeats == 0 && off.link.states == 0 && off.link.started.isEmpty() && off.runner.beat == null) { "no HTTP call and no heartbeat when off" }
  try { off.driver.live(LiveAudioCommand.RobotStop("gui")); error("robot stop accepted with robot mode off") }
  catch(e: AudioFailure) { check(e.code == "ROBOT_DISABLED") }
  check(robots().isEmpty() && live.none { it is LiveAudioEvent.Tool }) { "no robot event, no Tool event: $live" }
  println("PASS robot off: plain session.update, no heartbeat, no HTTP, no robot event; a stray robot call is answered ROBOT_DISABLED")

  // --- Robot mode on: tools declared, heartbeat while connected, state changes only ---
  live.clear()
  val on = driver(handshake = true)
  val tools = on.driver.sent().single { it.optString("action") == "session.update" }.getJSONObject("session").getJSONArray("tools")
  check(List(tools.length()) { tools.getJSONObject(it).getString("name") } == listOf("taku_agent", "taku_agent_submit") + MossRobotProtocol.TOOLS) { "robot tools declared" }
  check(on.driver.sent().single { it.optString("action") == "session.update" }.getJSONObject("session").getString("instructions").contains("Robot mode is on")) { "robot rules in the instructions" }
  check(on.driver.robotCameraFps == 4) { "camera frame rate hook" }
  check(on.runner.beat != null && robots() == listOf(LiveAudioEvent.Robot("connecting"))) { "heartbeat starts with the connection: ${robots()}" }
  repeat(3) { check(on.runner.beat!!()) }; on.driver.drain()
  check(on.link.heartbeats == 3 && robots() == listOf(LiveAudioEvent.Robot("connecting"), LiveAudioEvent.Robot("ready"))) { "state published on change only: ${robots()}" }
  on.link.fail = RobotCodes.UNREACHABLE; on.runner.beat!!(); on.runner.beat!!(); on.driver.drain()
  check(robots().last() == LiveAudioEvent.Robot("unreachable", RobotCodes.UNREACHABLE) && robots().size == 3) { "unreachable once: ${robots()}" }
  on.link.fail = RobotCodes.UNAUTHORIZED; on.runner.beat!!(); on.driver.drain()
  check(robots().last() == LiveAudioEvent.Robot("unauthorized", RobotCodes.UNAUTHORIZED)) { "unauthorized" }
  on.link.fail = ""; on.link.mode = "FALLEN"; on.runner.beat!!(); on.driver.drain()
  check(robots().last() == LiveAudioEvent.Robot("fallen", RobotCodes.NOT_READY)) { "fallen" }
  println("PASS robot on: 5 tools and the robot rules declared; heartbeat runs with the connection; link state published on change only")

  // --- robot_stop: at once, without an owning input, during user speech, once per call ---
  live.clear()
  val stop = driver()
  stop.driver.call("stop-1", "robot_stop")
  check(stop.link.stops == 1) { "stop sent on receipt, with no confirmed user input" }
  stop.driver.drain()
  val stopped = stop.driver.outputFor("stop-1")!!
  check(stopped.getBoolean("ok") && stopped.getString("action") == "stop" && stopped.getJSONObject("state").getString("mozi_mode") == "STAND") { "real outcome: $stopped" }
  stop.driver.event(MossWireProtocol.Event.ToolCalls(listOf(MossWireProtocol.Event.ToolCall("stop-1", "robot_stop", "{}"))))
  stop.driver.drain()
  check(stop.link.stops == 1 && stop.driver.outputs("stop-1") == 1) { "response.done repeats the call; it is not a second stop" }
  stop.driver.event(MossWireProtocol.Event.ItemCreated("stop-1"))
  check(stop.driver.responseCreates("stop-1") == 1) { "the model is asked to go on after the stop" }
  stop.driver.event(MossWireProtocol.Event.SpeechStarted(true)); stop.driver.say("那个", final = false)
  check(stop.driver.io().speaking) { "fixture: the user is speaking" }
  stop.driver.call("stop-2", "robot_stop")
  check(stop.link.stops == 2) { "stop is not held while the user speaks" }
  stop.driver.drain()
  check(stop.driver.outputFor("stop-2")!!.getBoolean("ok")) { "answered during speech" }
  // The socket thread acts before the worker even sees the frame.
  val frame = """{"action":"response.function_call_arguments.done","data":{"call_id":"stop-3","name":"robot_stop","arguments":"{}","execution_mode":"sync"}}"""
  stop.driver.fast().peek(stop.driver.get("connectionGeneration") as Long, frame)
  check(stop.link.stops == 3) { "peek stops before the frame is queued" }
  stop.driver.fast().peek(stop.driver.get("connectionGeneration") as Long, """{"action":"output.transcript.done","data":{"text":"I will call robot_stop"}}""")
  check(stop.link.stops == 3) { "only a real robot_stop call stops" }
  stop.driver.invoke("handleEvent", MossWireProtocol.parse(frame)); stop.driver.drain()
  check(stop.link.stops == 3 && stop.driver.outputs("stop-3") == 1) { "the worker does not stop a second time and answers once" }
  stop.link.fail = RobotCodes.UNREACHABLE
  stop.driver.call("stop-4", "robot_stop"); stop.driver.drain()
  check(stop.driver.outputFor("stop-4")!!.let { !it.getBoolean("ok") && it.getString("code") == RobotCodes.UNREACHABLE }) { "a stop that did not reach the robot says so" }
  check(live.none { it is LiveAudioEvent.Tool }) { "robot_stop never reaches Taku Agent" }
  println("PASS robot_stop: sent on receipt with no owning input and during user speech, once per call, answered with the real outcome")

  // --- Asynchronous motion: off the worker, real result back through the call, then response.create ---
  live.clear()
  val motion = driver()
  motion.driver.say("往前走三十厘米")
  motion.driver.call("m-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30,"speed":70,"evil":"x"}""")
  motion.driver.drain()
  check(motion.link.started.isEmpty() && motion.driver.outputFor("m-1") == null && motion.runner.tasks.size == 1) { "the worker never waits for the robot" }
  check(robots().last() == LiveAudioEvent.Robot("connecting", "", "robot_execute_motion")) { "the running tool is published: ${robots()}" }
  check(live.none { it is LiveAudioEvent.Tool }) { "a robot call is never a Tool event" }
  // Standby is held off while the robot works, however long that takes.
  tick(600_000); motion.driver.invoke("checkStandby", SystemClock.now)
  check(motion.driver.get("standbyState") == "active") { "no standby while a robot task runs" }
  motion.runner.run(); motion.driver.drain()
  val (kind, body) = motion.link.started.single()
  check(kind == "execute_motion" && body.keySet() == setOf("intent", "distance_cm", "speed", "expected_stop_epoch") && body.getLong("expected_stop_epoch") == 3L) { "gateway body: $body" }
  check(motion.link.states == 1) { "a fresh stop epoch was read before the command" }
  val arrived = motion.driver.outputFor("m-1")!!
  check(arrived.getBoolean("ok") && arrived.getString("outcome") == "arrived" && arrived.getBoolean("motion_finished") &&
    arrived.getJSONObject("state").getString("mozi_mode") == "STAND" && arrived.getString("next") == MossRobotProtocol.NEXT_MOVE) { "result: $arrived" }
  check(motion.driver.responseCreates("m-1") == 0) { "response.create waits for the provider's confirmation" }
  motion.driver.event(MossWireProtocol.Event.ItemCreated("m-1"))
  check(motion.driver.responseCreates("m-1") == 1) { "then the model continues with the newest frames" }
  check(live.none { it is LiveAudioEvent.ToolDelivered || it is LiveAudioEvent.Tool }) { "robot results are not Taku Agent's: $live" }
  // The model may chain the next step: standby waits out the grace period, then behaves as before.
  val hotMs = LiveStandbyPolicy.current.hotTimeoutSec * 1000L
  tick(maxOf(hotMs + 500, 16_000)); motion.driver.invoke("checkStandby", SystemClock.now)
  check(motion.driver.get("standbyState") == "active") { "no standby in the grace period after a result" }
  tick(RobotFastPath.GRACE_MS + hotMs + 1_000); motion.driver.invoke("checkStandby", SystemClock.now)
  check(motion.driver.get("standbyState") != "active") { "standby returns once the robot is idle: ${motion.driver.get("standbyState")}" }
  println("PASS async robot call: runs off the worker, never a Tool event, real result then response.create; standby held off meanwhile")

  // --- Failures carry the real code ---
  val failing = driver()
  failing.driver.say("走")
  failing.link.fail = RobotCodes.UNREACHABLE
  failing.complete("f-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(failing.driver.outputFor("f-1")!!.let { !it.getBoolean("ok") && it.getString("code") == RobotCodes.UNREACHABLE }) { "unreachable: ${failing.driver.outputFor("f-1")}" }
  failing.link.fail = ""; failing.link.mode = "ESTOP"
  failing.complete("f-2", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(failing.driver.outputFor("f-2")!!.let { it.getString("code") == RobotCodes.NOT_READY && it.getString("error") == "robot_not_ready:estop" }) { "not ready" }
  failing.link.mode = "STAND"; failing.link.outcome = "fallen"
  failing.complete("f-3", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(failing.driver.outputFor("f-3")!!.let { it.getString("code") == RobotCodes.NOT_READY && it.getString("next") == MossRobotProtocol.NEXT_RECOVER }) { "fallen -> recover hint" }
  failing.link.outcome = "arrived"
  failing.complete("f-4", "robot_recover")
  check(failing.driver.outputFor("f-4")!!.let { it.getBoolean("ok") && it.getString("outcome") == "recovered" && it.getString("next") == MossRobotProtocol.NEXT_RECOVERED }) { "recover" }
  failing.complete("f-5", "robot_gesture", """{"gesture":"wave","duration_s":2.6}""")
  check(failing.driver.outputFor("f-5")!!.let { it.getBoolean("ok") && it.getString("gesture") == "wave" }) { "gesture" }
  failing.complete("f-6", "robot_play_motion", """{"motion_name":"hiphop_dance","loop":true}""")
  check(failing.driver.outputFor("f-6")!!.let { it.getBoolean("ok") && it.getBoolean("looping") && "robot_stop" in it.getString("next") }) { "a looping routine is answered at once" }
  failing.complete("f-7", "robot_execute_motion", "not json")
  check(failing.driver.outputFor("f-7")!!.let { it.getString("code") == RobotCodes.REJECTED && it.getString("error") == "invalid_json" }) { "bad arguments do not end the session" }
  failing.complete("f-8", "robot_fly")
  check(failing.driver.outputFor("f-8")!!.getString("code") == RobotCodes.REJECTED) { "an unknown robot tool is refused" }
  println("PASS robot results: ROBOT_UNREACHABLE, ROBOT_NOT_READY, fall -> recover hint, recover, gesture and looping routine answered with real data")

  // --- No picture, no walking ---
  val blind = driver(video = "none")
  blind.driver.say("往前走")
  blind.complete("b-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(blind.driver.outputFor("b-1")!!.let { it.getString("code") == "CAMERA_UNAVAILABLE" && it.getString("error") == "camera_not_active" } && blind.link.started.isEmpty()) { "blind walk refused" }
  blind.complete("b-2", "robot_stop"); blind.complete("b-3", "robot_recover")
  check(blind.link.stops == 1 && blind.link.started.single().first == "recover") { "stop and recover need no picture" }
  println("PASS no picture: a walk is refused with CAMERA_UNAVAILABLE while no video leaves the phone; stop and recover still work")

  // --- A stop wins over a command accepted before it ---
  val fence = driver()
  fence.driver.say("往前走")
  fence.driver.call("g-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  fence.driver.live(LiveAudioCommand.RobotStop("gui"))
  check(fence.link.stops == 1) { "the GUI/Agent stop leaves at once, ahead of the queue" }
  fence.runner.run(); fence.driver.drain()
  check(fence.link.started.isEmpty()) { "a command accepted before the stop never starts after it" }
  check(fence.driver.outputFor("g-1")!!.getString("code") == RobotCodes.STOPPED) { "and says so: ${fence.driver.outputFor("g-1")}" }
  fence.driver.say("再往前走一点")
  fence.driver.call("g-2", "robot_execute_motion", """{"intent":"drive","distance_cm":20}"""); fence.runner.run(); fence.driver.drain()
  check(fence.link.started.single().second.getLong("expected_stop_epoch") == 4L && fence.driver.outputFor("g-2")!!.getBoolean("ok")) { "the next command uses the new epoch" }
  // The gateway's own fence: a stale epoch is refused as a stop.
  fence.link.epoch = 9L
  fence.driver.call("g-3", "robot_execute_motion", """{"intent":"drive","distance_cm":20}"""); fence.runner.run(); fence.driver.drain()
  check(fence.driver.outputFor("g-3")!!.getString("code") == RobotCodes.STOPPED) { "409 superseded_by_stop -> ROBOT_STOPPED" }
  println("PASS stop fence: a command accepted before a stop never starts after it; a stale epoch is ROBOT_STOPPED")

  // --- cancel_requested and preemption ---
  val cancel = driver()
  cancel.driver.say("往前走")
  cancel.driver.call("c-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  cancel.driver.event(MossWireProtocol.Event.ToolCancelRequested("c-1", "task", 1, "cancelled"))
  check(cancel.link.stops == 1) { "the provider cancelling a running motion stops the robot" }
  cancel.runner.run(); cancel.driver.drain()
  check(cancel.driver.outputFor("c-1") == null && live.none { it is LiveAudioEvent.ToolCancelled }) { "a cancelled robot call is not answered and is not Taku Agent's" }
  cancel.driver.call("c-2", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  cancel.driver.call("c-3", "robot_execute_motion", """{"intent":"turn","angle_deg":-35}""")
  cancel.link.outcome = "preempted"; cancel.runner.tasks.removeFirst()(); cancel.link.outcome = "arrived"
  cancel.runner.run(); cancel.driver.drain()
  check(cancel.driver.outputFor("c-2")!!.getString("outcome") == "preempted" && cancel.driver.outputFor("c-3")!!.getBoolean("ok")) { "both calls are answered" }
  cancel.driver.event(MossWireProtocol.Event.ItemCreated("c-2")); cancel.driver.event(MossWireProtocol.Event.ItemCreated("c-3"))
  check(cancel.driver.responseCreates("c-2") == 0 && cancel.driver.responseCreates("c-3") == 1) { "only the newer command asks the model to continue" }
  cancel.driver.event(MossWireProtocol.Event.ToolCancelRequested("c-2", "task", 1, "superseded"))
  check(cancel.link.stops == 1) { "cancelling an already replaced call does not stop the new motion" }
  repeat(RobotFastPath.PENDING_MAX) { cancel.driver.call("many-$it", "robot_gesture", """{"gesture":"nod"}""") }
  cancel.driver.call("many-over", "robot_gesture", """{"gesture":"nod"}"""); cancel.driver.drain()
  check(cancel.driver.outputFor("many-over")!!.getString("code") == RobotCodes.REJECTED && cancel.runner.tasks.size == RobotFastPath.PENDING_MAX) { "pending robot calls are bounded" }
  println("PASS cancel and preemption: cancel_requested stops the running motion; a replaced call is answered quietly; pending calls are bounded")

  // --- Lifecycle: every way the session stops supervising stops the robot ---
  live.clear()
  val lost = driver()
  lost.driver.say("往前走")
  lost.driver.call("l-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  val lostSocket = lost.driver.get("socket") as WebSocket
  lost.driver.invoke("dropConnection")
  check(lost.link.stops == 1 && !lost.runner.beat!!()) { "connection lost: stop, and the heartbeat ends (the robot's watchdog takes over)" }
  lost.runner.run(); lost.driver.drain()
  check(lost.link.started.isEmpty() && lostSocket.messages.none { "l-1" in it } && lost.driver.get("socket") == null) { "the lost connection's call neither starts nor is answered" }
  check(robots().last().state == "stopped") { "Live Talk is told the robot is stopped: ${robots()}" }
  val cold = driver()
  cold.driver.invoke("enterHot", "manual"); cold.driver.invoke("enterCold", "manual")
  check(cold.link.stops == 1 && !cold.runner.beat!!()) { "cold standby: stop and no more heartbeats" }
  val hot = driver()
  hot.driver.say("往前走"); hot.driver.call("h-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  hot.driver.invoke("enterHot", "manual")
  check(hot.link.stops >= 1 && hot.runner.beat!!()) { "hot standby pauses video: a moving robot stops, the link stays" }
  val muted = driver()
  muted.driver.live(LiveAudioCommand.Mute(true))
  check(muted.link.stops == 1) { "mute stops the robot before the queue is even read" }
  muted.driver.drain()
  check(!muted.runner.beat!!()) { "muted: no heartbeat" }
  muted.driver.live(LiveAudioCommand.RobotStop("agent"))
  check(muted.link.stops >= 2) { "the emergency stop works while muted" }
  val locked = driver()
  locked.turn()
  check(locked.link.stops == 0) { "unlocked: nothing to do" }
  KeyguardManager.locked = true
  locked.turn(); locked.turn()
  check(locked.link.stops == 1) { "locking the phone stops the robot once" }
  locked.driver.invoke("checkPrivacy")
  locked.driver.say("往前走"); locked.complete("k-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(locked.driver.outputFor("k-1")!!.let { it.getString("code") == "CAMERA_UNAVAILABLE" && it.getString("error") == "device_locked" } && locked.link.started.isEmpty()) { "no walking while locked" }
  KeyguardManager.locked = false
  val closed = driver()
  closed.driver.say("往前走"); closed.driver.call("x-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  closed.driver.close()
  check(closed.link.stops == 1 && closed.link.closed && !closed.runner.beat!!()) { "close: stop, then the link is released" }
  closed.runner.run()
  check(closed.link.started.isEmpty()) { "nothing starts after close" }
  val video = driver()
  video.driver.say("往前走"); video.driver.call("v-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  video.driver.live(LiveAudioCommand.SetVideo("none")); video.driver.drain()
  check(video.link.stops == 1) { "turning the picture off stops a moving robot" }
  println("PASS lifecycle: connection loss, cold and hot standby, mute, lock, close and losing the picture each stop the robot; heartbeats end with the link")

  // --- Local voice stop ---
  val voice = driver()
  voice.driver.say("停下", final = false)
  check(voice.link.stops == 0) { "nothing is moving: no stop" }
  voice.driver.say("往前走"); voice.driver.call("e-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  voice.driver.say("不要停，继续走", final = false)
  check(voice.link.stops == 0) { "\"don't stop\" is not a stop" }
  voice.driver.say("停", final = false)
  check(voice.link.stops == 1) { "a partial transcript \"停\" stops the robot without the model" }
  voice.driver.say("停下", final = false); voice.driver.say("停下！", final = true)
  check(voice.link.stops == 1) { "the same utterance does not stop it again and again" }
  tick(RobotFastPath.VOICE_STOP_REPEAT_MS + 1)
  voice.driver.say("Stop!", final = true)
  check(voice.link.stops == 2) { "English too" }
  tick(RobotFastPath.VOICE_STOP_REPEAT_MS + 1)
  voice.driver.say("don't stop", final = true)
  check(voice.link.stops == 2) { "English negation" }
  voice.runner.run(); voice.driver.drain()
  check(voice.link.started.isEmpty() && voice.driver.outputFor("e-1")!!.getString("code") == RobotCodes.STOPPED) { "the stopped command reports ROBOT_STOPPED" }
  voice.link.moving = true; voice.runner.beat!!()
  tick(RobotFastPath.VOICE_STOP_REPEAT_MS + 1)
  voice.driver.live(LiveAudioCommand.Text("停下")); voice.driver.drain()
  check(voice.link.stops == 3) { "typed \"停下\" stops a robot the gateway reports moving" }
  println("PASS voice stop: a stop word in a partial transcript stops a moving robot at once; negations and an idle robot do not")

  // --- Stall guard: at most two reminders, as commentary ---
  val stall = driver()
  stall.driver.say("走到绿墙那里")
  stall.complete("n-1", "robot_execute_motion", """{"intent":"drive","distance_cm":60}""")
  stall.turn()
  check(stall.driver.commentaries().isEmpty()) { "no reminder right after a result" }
  stall.reply("run-1", "好的，我继续往前走。")
  tick(RobotStallGuard.TALK_DELAY_MS - 100); stall.turn()
  check(stall.driver.commentaries().isEmpty()) { "not yet" }
  tick(200); stall.turn()
  check(stall.driver.commentaries() == listOf(MossRobotProtocol.NUDGE_MOVE)) { "a reply that only talks gets a reminder: ${stall.driver.commentaries()}" }
  stall.reply("run-2", "我马上往前走。"); tick(RobotStallGuard.TALK_DELAY_MS + 100); stall.turn()
  check(stall.driver.commentaries().size == 2) { "second reminder" }
  stall.reply("run-3", "我现在就往前走。"); tick(60_000); stall.turn(); stall.turn()
  check(stall.driver.commentaries().size == 2) { "never a third" }
  stall.driver.say("再往前一点")
  stall.complete("n-2", "robot_execute_motion", """{"intent":"drive","distance_cm":20}""")
  tick(RobotStallGuard.MOVE_SILENCE_MS + 100); stall.turn()
  check(stall.driver.commentaries().size == 3) { "a new user input starts a new episode; silence is a stall too" }
  stall.complete("n-3", "robot_execute_motion", """{"intent":"drive","distance_cm":20}""")
  stall.reply("run-4", "已经到绿墙前面了。"); tick(60_000); stall.turn()
  check(stall.driver.commentaries().size == 3) { "an arrival report needs no reminder" }
  stall.complete("n-4", "robot_execute_motion", """{"intent":"drive","distance_cm":20}""")
  stall.driver.say("好了谢谢"); tick(60_000); stall.turn()
  check(stall.driver.commentaries().size == 3) { "the user speaking disarms the guard" }
  stall.complete("n-5", "robot_execute_motion", """{"intent":"drive","distance_cm":20}""")
  stall.driver.call("n-6", "robot_execute_motion", """{"intent":"drive","distance_cm":20}"""); tick(60_000); stall.turn()
  check(stall.driver.commentaries().size == 3) { "the next tool call disarms the guard" }
  println("PASS stall guard: talk-only replies and silence get at most two commentary reminders per episode; input, arrival or a tool call end it")

  // --- P1-1: a stop that does not get through is repeated, and no heartbeat keeps the robot alive meanwhile ---
  live.clear()
  val lostStop = driver()
  lostStop.runner.beat!!(); lostStop.driver.drain()
  val beatsBefore = lostStop.link.heartbeats
  lostStop.link.stopFail = RobotCodes.UNREACHABLE
  lostStop.driver.live(LiveAudioCommand.RobotStop("gui")); lostStop.driver.drain()
  check(lostStop.link.stops == RobotStop.ATTEMPTS) { "a lost stop is sent again, ${RobotStop.ATTEMPTS} tries: ${lostStop.link.stops}" }
  check(robots().last() == LiveAudioEvent.Robot("unreachable", RobotCodes.UNREACHABLE)) { "an unconfirmed stop is reported unreachable: ${robots()}" }
  repeat(3) { check(lostStop.runner.beat!!()) { "the heartbeat loop stays, to resume later" } }; lostStop.driver.drain()
  check(lostStop.link.heartbeats == beatsBefore) { "no heartbeat feeds the watchdog while a stop is unconfirmed: ${lostStop.link.heartbeats - beatsBefore}" }
  check(lostStop.link.stops == RobotStop.ATTEMPTS + 3) { "each heartbeat tick repeats the stop instead: ${lostStop.link.stops}" }
  check(robots().last().state == "unreachable") { "still unreachable: a working heartbeat route proves nothing about the stop" }
  lostStop.driver.say("往前走"); lostStop.complete("u-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(lostStop.link.started.isEmpty() && lostStop.driver.outputFor("u-1")!!.let { it.getString("code") == RobotCodes.UNREACHABLE && it.getString("error") == "stop_unconfirmed" }) {
    "nothing new starts behind an unconfirmed stop: ${lostStop.driver.outputFor("u-1")}" }
  lostStop.link.stopFail = ""
  check(lostStop.runner.beat!!() && lostStop.link.stops == RobotStop.ATTEMPTS + 4 && lostStop.link.heartbeats == beatsBefore) { "the tick's stop gets through" }
  lostStop.driver.drain()
  check(robots().last() == LiveAudioEvent.Robot("stopped", RobotCodes.STOPPED)) { "confirmed: stopped: ${robots()}" }
  check(lostStop.runner.beat!!() && lostStop.link.heartbeats == beatsBefore + 1 && lostStop.link.stops == RobotStop.ATTEMPTS + 4) { "heartbeats resume once the gateway confirmed the stop" }
  // The model's own robot_stop that fails answers with the truth after its tries.
  val toolStop = driver()
  toolStop.link.stopFail = RobotCodes.UNREACHABLE
  toolStop.driver.call("ts-1", "robot_stop"); toolStop.driver.drain()
  check(toolStop.link.stops == RobotStop.ATTEMPTS && toolStop.driver.outputFor("ts-1")!!.getString("code") == RobotCodes.UNREACHABLE) { "robot_stop retried, then reported" }
  // A heartbeat is not sent for a worker that died or hangs: nobody would hear "stop" or see the picture go.
  val orphan = driver()
  orphan.runner.beat!!()
  val orphanBeats = orphan.link.heartbeats
  orphan.driver.set("worker", Thread {}.apply { start(); join() })
  check(orphan.runner.beat!!() && orphan.link.heartbeats == orphanBeats) { "dead worker: no heartbeat" }
  val parked = Thread { try { Thread.sleep(60_000) } catch(_: InterruptedException) {} }.apply { isDaemon = true; start() }
  orphan.driver.set("worker", parked); orphan.driver.set("workerBeatAt", SystemClock.now)
  check(orphan.runner.beat!!() && orphan.link.heartbeats == orphanBeats + 1) { "a worker going round its loop is fed" }
  tick(2_500)
  check(orphan.runner.beat!!() && orphan.link.heartbeats == orphanBeats + 1) { "a worker that stopped going round its loop is not" }
  parked.interrupt(); orphan.driver.set("worker", null)
  println("PASS stop delivery: a lost stop is retried ${RobotStop.ATTEMPTS} times, heartbeats pause until the gateway confirms a stop, and never run for a dead or hung worker")

  // --- P1-2: after the user's stop nothing moves until the user says something new ---
  val latch = driver()
  latch.driver.say("走到绿墙那里")
  latch.driver.live(LiveAudioCommand.RobotStop("gui")); latch.driver.drain()
  check(latch.link.stops == 1 && latch.driver.notes().count { "the user stopped MOZI" in it } == 1) { "one context note about the user's stop: ${latch.driver.notes()}" }
  latch.complete("q-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  latch.complete("q-2", "robot_play_motion", """{"motion_name":"hiphop_dance"}""")
  latch.link.mode = "FALLEN"
  latch.complete("q-3", "robot_recover")
  latch.complete("q-4", "robot_gesture", """{"gesture":"wave"}""")
  for(id in listOf("q-1", "q-2", "q-3", "q-4")) check(latch.driver.outputFor(id)!!.let { it.getString("code") == RobotCodes.STOPPED && it.getString("error") == "stopped_by_user" &&
    it.getString("next") == MossRobotProtocol.NEXT_USER_STOPPED }) { "$id refused after the user's stop: ${latch.driver.outputFor(id)}" }
  check(latch.link.started.isEmpty() && latch.link.gestures.isEmpty()) { "nothing reached the robot" }
  latch.link.mode = "STAND"
  latch.driver.live(LiveAudioCommand.RobotStop("gui")); latch.driver.drain()
  check(latch.driver.notes().count { "the user stopped MOZI" in it } == 1) { "the note is sent once per stop episode" }
  latch.driver.say("停下")
  latch.complete("q-5", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(latch.driver.outputFor("q-5")!!.getString("error") == "stopped_by_user") { "the user repeating \"stop\" is not a new instruction" }
  latch.driver.say("好了，现在往前走三十厘米")
  latch.complete("q-6", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(latch.driver.outputFor("q-6")!!.getBoolean("ok") && latch.link.started.size == 1) { "a new instruction from the user lets the robot move again: ${latch.driver.outputFor("q-6")}" }
  // The sentence the user was in the middle of when the stop landed began before it: it does not count.
  latch.driver.event(MossWireProtocol.Event.SpeechStarted(true)); latch.driver.say("继续往前", final = false)
  latch.driver.live(LiveAudioCommand.RobotStop("agent")); latch.driver.drain()
  latch.driver.say("继续往前走到墙边", final = true)
  latch.complete("q-7", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(latch.driver.outputFor("q-7")!!.getString("error") == "stopped_by_user") { "an utterance begun before the stop does not open the latch" }
  latch.driver.live(LiveAudioCommand.Text("往前走三十厘米")); latch.driver.drain()
  latch.complete("q-8", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(latch.driver.outputFor("q-8")!!.getBoolean("ok")) { "typed text is a new instruction too" }
  // Locking the phone and the voice stop latch as well; the model's own robot_stop does not.
  KeyguardManager.locked = true; latch.turn(); KeyguardManager.locked = false
  check(latch.driver.fast().stoppedByUser) { "locking the phone latches" }
  latch.driver.say("往前走"); check(!latch.driver.fast().stoppedByUser) { "opened by the next instruction" }
  latch.driver.call("q-9", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  latch.driver.say("停", final = false)
  check(latch.driver.fast().stoppedByUser) { "the voice stop latches" }
  latch.driver.say("停！", final = true); latch.runner.run(); latch.driver.drain()
  check(latch.driver.fast().stoppedByUser && latch.driver.outputFor("q-9")!!.getString("code") == RobotCodes.STOPPED) { "its own final transcript does not open it" }
  latch.driver.say("向左转三十度"); check(!latch.driver.fast().stoppedByUser) { "opened" }
  latch.complete("q-10", "robot_stop")
  check(!latch.driver.fast().stoppedByUser) { "the model's own robot_stop does not latch" }
  latch.complete("q-11", "robot_execute_motion", """{"intent":"turn","angle_deg":-30}""")
  check(latch.driver.outputFor("q-11")!!.getBoolean("ok")) { "stop, then move, in the model's own plan" }
  // A call is stamped with the stop generation when its frame arrives, not when the worker gets to it.
  val stamp = driver()
  stamp.driver.say("往前走")
  val generation = stamp.driver.get("connectionGeneration") as Long
  fun callFrame(id: String, name: String, args: String) = JSONObject().put("action", "response.function_call_arguments.done")
    .put("data", JSONObject().put("call_id", id).put("name", name).put("arguments", args).put("execution_mode", "async_effect")).toString()
  val walk = callFrame("w-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  stamp.driver.fast().peek(generation, walk)
  stamp.driver.fast().peek(generation, callFrame("w-2", "robot_stop", "{}"))
  check(stamp.link.stops == 1) { "fixture: the stop arrived after the walk's frame, before the worker read either" }
  stamp.driver.invoke("handleEvent", MossWireProtocol.parse(walk)); stamp.runner.run(); stamp.driver.drain()
  check(stamp.link.started.isEmpty() && stamp.driver.outputFor("w-1")!!.getString("code") == RobotCodes.STOPPED) { "a call that was on its way when the stop came never runs: ${stamp.driver.outputFor("w-1")}" }
  println("PASS stop latch: after a GUI, Agent, lock or voice stop every robot command is refused until a new user instruction; one context note; calls stamped on arrival")

  // --- P2-4: the gateway's own view of motion counts ---
  val loop = driver()
  loop.driver.say("跳个舞")
  loop.complete("o-1", "robot_play_motion", """{"motion_name":"hiphop_dance","loop":true}""")
  check(!loop.driver.fast().moving()) { "fixture: no call of ours is running any more" }
  loop.link.activeTask = true; loop.runner.beat!!(); loop.driver.drain()
  check(loop.driver.fast().moving()) { "a looping routine the gateway still runs is motion" }
  tick(600_000); loop.runner.beat!!(); loop.driver.invoke("checkStandby", SystemClock.now)
  check(loop.driver.get("standbyState") == "active") { "no standby under a robot the gateway reports moving" }
  loop.driver.invoke("enterHot", "manual")
  check(loop.link.stops == 1) { "hot standby stops a looping routine" }
  val loopVideo = driver()
  loopVideo.link.activeTask = true; loopVideo.runner.beat!!()
  loopVideo.driver.live(LiveAudioCommand.SetVideo("none")); loopVideo.driver.drain()
  check(loopVideo.link.stops == 1) { "losing the picture stops a robot the gateway reports moving" }
  val poll = driver()
  poll.driver.say("往前走")
  poll.link.pollFail = RobotCodes.UNREACHABLE
  poll.complete("o-2", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  check(poll.link.started.size == 1 && poll.link.stops == 1) { "a started task that can no longer be followed is stopped: ${poll.link.stops}" }
  check(poll.driver.outputFor("o-2")!!.getString("code") == RobotCodes.UNREACHABLE) { "and reported as it is" }
  println("PASS gateway motion: a looping routine or an untracked task counts as moving for standby and video stops; a failed task poll stops the robot")

  // --- P2-5: a stop between a task's end and its answer ---
  val late = driver()
  late.driver.say("走到绿墙那里")
  late.driver.call("y-1", "robot_execute_motion", """{"intent":"drive","distance_cm":60}"""); late.runner.run()
  late.driver.live(LiveAudioCommand.RobotStop("gui"))
  late.driver.drain()
  check(late.driver.outputFor("y-1")!!.let { it.getString("code") == RobotCodes.STOPPED && !it.getBoolean("ok") && it.getString("next") == MossRobotProtocol.NEXT_USER_STOPPED }) {
    "the answer says stopped, not \"call robot_execute_motion now\": ${late.driver.outputFor("y-1")}" }
  late.driver.event(MossWireProtocol.Event.ItemCreated("y-1")); late.driver.drain()
  tick(RobotStallGuard.MOVE_SILENCE_MS + 100); late.turn()
  check(late.driver.commentaries().isEmpty()) { "and no reminder to go on follows" }
  val later = driver()
  later.driver.say("走到绿墙那里")
  later.driver.call("y-2", "robot_execute_motion", """{"intent":"drive","distance_cm":60}"""); later.runner.run(); later.driver.drain()
  check(later.driver.outputFor("y-2")!!.getString("next") == MossRobotProtocol.NEXT_MOVE) { "fixture: sent before the stop" }
  later.driver.live(LiveAudioCommand.RobotStop("gui")); later.driver.drain()
  later.driver.event(MossWireProtocol.Event.ItemCreated("y-2")); later.driver.drain()
  tick(RobotStallGuard.MOVE_SILENCE_MS + 100); later.turn()
  check(later.driver.commentaries().isEmpty()) { "a stop after the answer left still cancels the reminder" }
  println("PASS late stop: a stop landing after the task ended turns its answer into ROBOT_STOPPED and arms no reminder")

  // --- P2-6: only the camera's own picture, really leaving the phone, lets MOZI walk ---
  val screen = driver(video = "screen")
  screen.driver.say("往前走")
  check(screen.driver.get("videoWanted") == "screen" && screen.driver.get("videoSending") == true) { "fixture: the screen is being shared" }
  screen.complete("z-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(screen.driver.outputFor("z-1")!!.let { it.getString("code") == "CAMERA_UNAVAILABLE" && it.getString("error") == "camera_not_active" && "switch Live Talk to the camera" in it.getString("next") } &&
    screen.link.started.isEmpty()) { "a shared screen is not a view of the robot: ${screen.driver.outputFor("z-1")}" }
  val starting = driver()
  starting.driver.say("往前走")
  starting.driver.set("videoSending", false); starting.driver.set("videoStarting", true)
  starting.complete("z-2", "robot_play_motion", """{"motion_name":"hiphop_dance"}""")
  check(starting.driver.outputFor("z-2")!!.let { it.getString("error") == "camera_starting" && "still starting" in it.getString("next") } && starting.link.started.isEmpty()) { "camera still starting" }
  starting.driver.set("videoSending", true); starting.driver.set("videoStarting", false)
  val pressure = starting.driver.get("backpressure") as MossBackpressure
  pressure.video(MossBackpressure.VIDEO_PAUSE_BYTES + 1, false, 1_000L)
  check(pressure.video(MossBackpressure.VIDEO_PAUSE_BYTES + 1, false, 1_000L + MossBackpressure.VIDEO_PAUSE_MS + 1) == MossBackpressure.Video.PAUSE) { "fixture: video paused by backpressure" }
  starting.complete("z-3", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(starting.driver.outputFor("z-3")!!.getString("error") == "camera_backlogged" && starting.link.started.isEmpty()) { "frames held back by a congested link" }
  pressure.resetVideo()
  starting.driver.set("videoProtectedMasked", true)
  starting.complete("z-4", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(starting.driver.outputFor("z-4")!!.getString("error") == "camera_masked") { "privacy mask" }
  starting.driver.set("videoProtectedMasked", false)
  starting.complete("z-5", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(starting.driver.outputFor("z-5")!!.getBoolean("ok")) { "the camera's picture is flowing: walk" }
  KeyguardManager.locked = true
  starting.complete("z-6", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(starting.driver.outputFor("z-6")!!.let { it.getString("error") == "device_locked" && "unlock the phone" in it.getString("next") }) { "locked says unlock" }
  KeyguardManager.locked = false
  println("PASS camera rule: a walk needs the camera as the active source, sending, unmasked and not held back; each refusal names its cause")

  // --- P2-7: a command cut off by a reconnect is not dropped silently ---
  fun Rig.reconnect() {
    driver.invoke("dropConnection")
    driver.set("socket", WebSocket()); driver.set("connectionGeneration", (driver.get("generation") as AtomicLong).get())
    driver.invoke("ready"); driver.drain()
  }
  val relink = driver()
  relink.driver.say("往前走")
  relink.driver.call("r-1", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  relink.reconnect()
  check(relink.link.stops >= 1 && relink.driver.notes().count { "the connection dropped" in it } == 1) { "the new connection is told the link dropped and MOZI was stopped: ${relink.driver.notes()}" }
  relink.reconnect()
  check(relink.driver.notes().isEmpty()) { "nothing was cut off this time: no note" }
  println("PASS reconnect: a robot command lost with the connection is reported to the model once the next connection is ready")

  // --- P3: gesture fence, argument rules, recover epoch, camera frame rate ---
  val small = driver()
  small.driver.say("挥挥手")
  small.driver.call("s-1", "robot_gesture", """{"gesture":"wave"}""")
  small.driver.call("s-2", "robot_stop"); small.runner.run(); small.driver.drain()
  check(small.link.gestures.isEmpty() && small.driver.outputFor("s-1")!!.getString("code") == RobotCodes.STOPPED) { "a gesture accepted before a stop does not run after it" }
  small.complete("s-3", "robot_gesture", """{"gesture":"wave","duration_s":30}""")
  check(small.link.gestures.single().getDouble("duration_s") == 10.0 && small.driver.outputFor("s-3")!!.getBoolean("ok")) { "a gesture duration is brought into 0.8..10: ${small.link.gestures}" }
  val states = small.link.states
  for((id, args, field) in listOf(Triple("s-4", """{"intent":"drive"}""", "distance_cm"), Triple("s-5", """{"intent":"drive","distance_cm":150}""", "distance_cm"),
    Triple("s-6", """{"intent":"turn"}""", "angle_deg"), Triple("s-7", """{"intent":"turn","angle_deg":270}""", "angle_deg"),
    Triple("s-8", """{"intent":"side_step","distance_cm":20}""", "direction"), Triple("s-9", """{"intent":"side_step","direction":"left","distance_cm":60}""", "distance_cm"),
    Triple("s-10", """{"intent":"custom"}""", "instruction"), Triple("s-11", """{"intent":"fly","distance_cm":20}""", "intent"))) {
    small.complete(id, "robot_execute_motion", args)
    check(small.driver.outputFor(id)!!.let { it.getString("code") == RobotCodes.REJECTED && it.getString("error") == "invalid_argument:$field" && it.getString("detail").isNotEmpty() &&
      it.getString("detail") in it.getString("next") }) { "$args: ${small.driver.outputFor(id)}" }
  }
  check(small.link.started.isEmpty() && small.link.states == states) { "an incomplete command costs no round trip to the robot" }
  small.complete("s-12", "robot_execute_motion", """{"intent":"drive","distance_cm":"30","speed":150.0}""")
  small.link.started.single().second.let { check(it.get("speed") == 100 && it.getDouble("distance_cm") == 30.0) { "speed as a whole number within 30..100, numeric text accepted: $it" } }
  small.link.mode = "FALLEN"; small.link.recoverBumps = true
  small.complete("s-13", "robot_recover")
  val bumped = small.link.epoch
  val reads = small.link.states
  small.complete("s-14", "robot_execute_motion", """{"intent":"drive","distance_cm":20}""")
  check(small.link.started.last().second.getLong("expected_stop_epoch") == bumped && small.link.states == reads && small.driver.outputFor("s-14")!!.getBoolean("ok")) {
    "the epoch a recovery advanced (returned in its 202) is the one the next command uses" }
  fun fps(rig: Rig) = rig.driver.sent().single { it.optString("action") == "media.configure" }.getJSONObject("video").getJSONObject("stream").getInt("fps")
  check(fps(driver(video = "screen", handshake = true)) == 4 && fps(driver(video = "none", handshake = true)) == 4) { "robot mode asks for the camera's rate whatever source it starts on" }
  check(fps(driver(robot = false, video = "screen", handshake = true)) == MossWireProtocol.SCREEN_FPS && fps(driver(robot = false, video = "camera", handshake = true)) == MossWireProtocol.CAMERA_FPS &&
    fps(driver(robot = false, handshake = true)) == MossWireProtocol.SCREEN_FPS) { "a session without robot mode asks for what it always did" }
  println("PASS small rules: gesture fenced by stops, arguments checked before any request, recover's advanced epoch used, camera rate advertised from the start")
  check(live.none { it is LiveAudioEvent.Tool }) { "no robot call ever became a Tool event" }
  println("PASS MossLiveRobotTest")
}
