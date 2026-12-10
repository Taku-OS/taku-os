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
private val rigs = mutableListOf<Rig>()
private val videoFrame = Class.forName("org.agentos.audio.MossLiveDriver\$Work\$Video").declaredConstructors.single().apply { isAccessible = true }
/** One encoded camera frame handed to the driver's sender, as the capture's callback would queue it. */
private fun Rig.frame(key: Boolean = true) { driver.invoke("sendVideo", videoFrame.newInstance(0L, 0L, "camera", 0L, key, byteArrayOf(1))) }
/** Time passes; a running camera keeps delivering frames meanwhile ([Rig.frames] off models a camera that stopped delivering). */
private fun tick(ms: Long) { SystemClock.now += ms; for(rig in rigs) if(rig.frames) rig.frame() }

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
  /** Every gesture request that arrived, refused ones included, with the epoch it carried. */
  val gestureEpochs = ArrayList<Long>()
  /** What reached the gateway and was acted on, in order: "stop", "gesture:<name>", "<kind>:<intent>". */
  val order = java.util.Collections.synchronizedList(ArrayList<String>())
  /** Run when a request has left the phone and not yet reached the gateway. */
  var beforeGesture: (() -> Unit)? = null
  var beforeState: (() -> Unit)? = null
  var beforeStart: ((String) -> Unit)? = null
  /** Run when the gateway has started a task and its answer has not left for the phone yet. */
  var afterStart: ((String) -> Unit)? = null
  /** The next task command alone fails with this code: nothing is started and no answer of the gateway's comes back. */
  var failStart = ""
  /** A recovery brings MOZI back to STAND; off models one that fails. */
  var recoverStands = true
  /** Answers the long-poll of a task itself (and may block first); null leaves it to the script below. */
  var poll: ((String) -> RobotReply?)? = null
  /** A finished task as the gateway reports it, with the robot state [state] or the current one. */
  fun finished(taskId: String, outcome: String, state: JSONObject? = null, kind: String? = null) = RobotReply("", JSONObject().put("ok", true).put("task", JSONObject()
    .put("task_id", taskId).put("kind", kind ?: started.getOrNull((taskId.removePrefix("t-").toIntOrNull() ?: 0) - 1)?.first ?: "execute_motion")
    .put("status", "done").put("outcome", outcome).put("ok", outcome == "arrived")
    .put("steps_completed", 1).put("steps_total", 1).put("plan_summary", "plan").put("state", state ?: robotState())))
  private var tasks = 0
  /** The gateway's `nav_status`; the watchdog leaves `watchdog_stopped` there. */
  var nav = "idle"
  /** Run when a heartbeat has reached the gateway and its answer is not made yet. */
  var duringHeartbeat: (() -> Unit)? = null
  /** Run when the gateway has stopped for a stop request and its answer has not left for the phone yet. */
  var afterStop: (() -> Unit)? = null
  private fun robotState(): JSONObject = JSONObject().put("mozi_mode", mode).put("is_moving", moving).put("fallen", mode == "FALLEN").put("stop_epoch", epoch)
    .put("cmd_seq", 1).put("vision_only", true).put("nav_status", nav)
    .put("active_task", if(activeTask) JSONObject().put("task_id", "t-loop").put("kind", "play_motion").put("status", "running") else JSONObject.NULL)
  private fun answer(body: JSONObject = JSONObject()) = if(fail.isEmpty()) RobotReply("", body.put("ok", true)) else RobotReply(fail, error = "scripted")
  override fun health() = answer(JSONObject().put("api", "taku-robot/1"))
  override fun state(): RobotReply { beforeState?.invoke(); states++; return answer(JSONObject().put("state", robotState())) }
  override fun heartbeat(): RobotReply { heartbeats++; duringHeartbeat?.invoke(); return answer(JSONObject().put("state", robotState())) }
  override fun stop(): RobotReply {
    stops++
    if(stopFail.isEmpty() && fail.isEmpty()) order.add("stop")
    if(stopFail.isNotEmpty()) return RobotReply(stopFail, error = "scripted")
    if(fail.isEmpty()) { epoch++; moving = false; activeTask = false }
    val stopped = answer(JSONObject().put("action", "stop").put("state", robotState()))
    afterStop?.invoke()
    return stopped
  }
  private fun start(kind: String, args: JSONObject, expected: Long): RobotReply {
    beforeStart?.invoke(kind)
    if(failStart.isNotEmpty()) return RobotReply(failStart.also { failStart = "" }, error = "scripted")
    if(fail.isNotEmpty()) return answer()
    if(expected != epoch) return RobotReply(RobotCodes.STOPPED, JSONObject().put("ok", false).put("error", "superseded_by_stop").put("stop_epoch", epoch), "superseded_by_stop")
    if(kind != "recover" && mode != "STAND") return RobotReply(RobotCodes.NOT_READY, error = "robot_not_ready:${mode.lowercase()}")
    started.add(kind to JSONObject(args.toString()).put("expected_stop_epoch", expected))
    order.add("$kind:${args.optString("intent")}")
    if(kind == "recover") { if(recoverStands) mode = "STAND"; if(recoverBumps) epoch++ }
    val accepted = answer(JSONObject().put("task_id", "t-${++tasks}").put("stop_epoch", epoch))
    afterStart?.invoke(kind)
    return accepted
  }
  override fun executeMotion(args: JSONObject, expectedStopEpoch: Long) = start("execute_motion", args, expectedStopEpoch)
  override fun recover(expectedStopEpoch: Long) = start("recover", JSONObject(), expectedStopEpoch)
  override fun playMotion(args: JSONObject, expectedStopEpoch: Long) = start("play_motion", args, expectedStopEpoch)
  override fun gesture(args: JSONObject, expectedStopEpoch: Long): RobotReply {
    beforeGesture?.invoke()
    gestureEpochs.add(expectedStopEpoch)
    if(fail.isNotEmpty()) return answer()
    // As the gateway: compared with the current epoch in one step with starting the gesture.
    if(expectedStopEpoch != epoch) return RobotReply(RobotCodes.STOPPED, JSONObject().put("ok", false).put("error", "superseded_by_stop").put("stop_epoch", epoch), "superseded_by_stop")
    order.add("gesture:${args.optString("gesture")}")
    gestures.add(JSONObject(args.toString()))
    return answer(JSONObject().put("gesture", args.optString("gesture")).put("state", robotState()))
  }
  override fun awaitTask(taskId: String, budgetMs: Long, cancelled: () -> Boolean): RobotReply {
    poll?.invoke(taskId)?.let { return it }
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
  /** Inline: a test sees what the read made of the record as soon as its heartbeat returns. Production reads it on a thread of its own. */
  override fun record(block: () -> Unit) = block()
  /** Run once, in place of the wait before a result that asks for a next step is handed over. */
  var onPause: (() -> Unit)? = null
  override fun pause(ms: Long) { onPause?.also { onPause = null }?.invoke() }
  fun run() { while(true) (tasks.removeFirstOrNull() ?: break)() }
}

private val live = mutableListOf<LiveAudioEvent>()
private fun robots() = live.filterIsInstance<LiveAudioEvent.Robot>()
private class Rig(val driver: MossLiveDriver, val link: FakeLink, val runner: ManualRunner) {
  /** The camera delivers a frame whenever time passes ([tick]). */
  var frames = true
}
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
  return Rig(driver, link, runner).also { rigs.add(it) }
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

// --- CON579-R1 regressions. Each fails on the code the review looked at. ---

/** M1: the picture stops reaching the provider while MOZI moves -> one stop, and no heartbeat until it is confirmed. */
private fun sightLoss() {
  fun moving(): Rig = driver().also { it.frames = false; it.link.moving = true; it.link.activeTask = true; it.runner.beat!!(); it.driver.drain(); it.turn() }
  fun Rig.congest() { (driver.get("socket") as WebSocket).queuedBytes = 200L * 1024; frame(); SystemClock.now += MossBackpressure.VIDEO_PAUSE_MS + 1; frame() }
  // Upload congestion pauses video (200 KiB is below the audio limit, so the connection stays).
  live.clear()
  val jam = moving()
  check(jam.driver.fast().moving() && jam.link.stops == 0) { "fixture: the gateway reports MOZI walking, the camera is flowing" }
  jam.congest()
  check((jam.driver.get("backpressure") as MossBackpressure).videoPaused && live.any { it is LiveAudioEvent.Video && it.reason == "NETWORK_THROTTLED" }) { "fixture: the real PAUSE branch ran" }
  check(jam.link.stops == 1 && !jam.link.moving) { "video paused by congestion stops a moving robot: stops=${jam.link.stops}" }
  val beats = jam.link.heartbeats
  repeat(4) { SystemClock.now += 800; jam.frame(); jam.turn(); jam.runner.beat!!() }
  check(jam.link.stops == 1) { "one stop per loss, not one per frame or tick: ${jam.link.stops}" }
  check(jam.link.heartbeats == beats + 4) { "the confirmed stop lets the link's heartbeat go on (the robot stands)" }
  jam.driver.say("往前走"); jam.complete("j-1", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(jam.driver.outputFor("j-1")!!.getString("error") == "camera_backlogged" && jam.link.started.isEmpty()) { "no new walk while the picture is held back" }
  // The picture returns: the user's next request is accepted again.
  (jam.driver.get("socket") as WebSocket).queuedBytes = 0L
  jam.frame(); SystemClock.now += MossBackpressure.VIDEO_RESUME_MS + 1; jam.frame()
  check(!(jam.driver.get("backpressure") as MossBackpressure).videoPaused) { "fixture: video resumed" }
  jam.driver.say("再往前走"); jam.complete("j-2", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(jam.driver.outputFor("j-2")!!.getBoolean("ok") && jam.link.started.size == 1 && jam.link.stops == 1) { "after the picture is back a new request runs: ${jam.driver.outputFor("j-2")}" }
  // The stop's answer is lost: nothing feeds the robot's watchdog, so the robot stops itself.
  val deaf = moving()
  deaf.link.stopFail = RobotCodes.UNREACHABLE
  val deafBeats = deaf.link.heartbeats
  deaf.congest()
  check(deaf.link.stops == RobotStop.ATTEMPTS) { "the stop is tried ${RobotStop.ATTEMPTS} times: ${deaf.link.stops}" }
  repeat(4) { SystemClock.now += 800; deaf.frame(); deaf.turn(); deaf.runner.beat!!() }
  check(deaf.link.heartbeats == deafBeats) { "no heartbeat while the stop is unconfirmed: ${deaf.link.heartbeats - deafBeats}" }
  check(deaf.link.stops == RobotStop.ATTEMPTS + 4) { "each heartbeat tick repeats the stop instead: ${deaf.link.stops}" }
  // A call of ours under way (accepted, not finished) is stopped the same way.
  val walk = driver().also { it.frames = false }
  walk.driver.say("往前走"); walk.driver.call("j-3", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  walk.congest()
  check(walk.link.stops == 1) { "a walk accepted a moment before the picture went is stopped" }
  walk.runner.run(); walk.driver.drain()
  check(walk.link.started.isEmpty() && walk.driver.outputFor("j-3")!!.getString("code") == RobotCodes.STOPPED) { "and never starts: ${walk.driver.outputFor("j-3")}" }
  // Privacy masking: the capture runs on with its frames withheld.
  val mask = moving()
  val io = LiveVideoIo.last!!
  io.listener.masked(io.captures.last(), "camera", true, "PROTECTED_CONTENT"); mask.driver.drain()
  check(mask.driver.get("videoProtectedMasked") == true && mask.link.stops == 1) { "a masked picture stops a moving robot: ${mask.link.stops}" }
  mask.turn(); mask.turn()
  check(mask.link.stops == 1) { "once" }
  // No frame leaves for VIDEO_STALL_MS although the camera is on: a stalled encoder, frames dropped before the socket.
  val stall = moving()
  SystemClock.now += MossLiveDriver.VIDEO_STALL_MS - 100; stall.turn()
  check(stall.link.stops == 0) { "a short gap between frames is not a loss" }
  SystemClock.now += 200; stall.turn(); stall.turn()
  check(stall.link.stops == 1) { "no frame for ${MossLiveDriver.VIDEO_STALL_MS} ms stops a moving robot once: ${stall.link.stops}" }
  stall.driver.say("往前走"); stall.complete("j-4", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(stall.driver.outputFor("j-4")!!.let { it.getString("code") == "CAMERA_UNAVAILABLE" && it.getString("error") == "camera_stalled" } && stall.link.started.isEmpty()) { "no walk on a frozen picture: ${stall.driver.outputFor("j-4")}" }
  stall.frame()
  stall.driver.say("往前走"); stall.complete("j-5", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(stall.driver.outputFor("j-5")!!.getBoolean("ok")) { "frames again: walk" }
  // An idle robot is left alone, and a session without robot mode degrades its video exactly as before.
  val idle = driver().also { it.frames = false }
  idle.turn(); idle.congest(); SystemClock.now += MossLiveDriver.VIDEO_STALL_MS + 1; idle.turn()
  check(idle.link.stops == 0) { "nothing moves: no stop" }
  live.clear()
  val plain = driver(robot = false, video = "screen")
  (plain.driver.get("socket") as WebSocket).queuedBytes = 200L * 1024
  val shot = { plain.driver.invoke("sendVideo", videoFrame.newInstance(0L, 0L, "screen", 0L, true, byteArrayOf(1))) }
  shot(); SystemClock.now += MossBackpressure.VIDEO_PAUSE_MS + 1; shot()
  check(live.filterIsInstance<LiveAudioEvent.Video>().last().let { it.reason == "NETWORK_THROTTLED" && it.phase == "paused" } && plain.link.stops == 0 && robots().isEmpty()) { "robot mode off: video pauses, nothing else happens" }
  println("PASS sight loss (M1): congestion pause, masking and a frame stall each stop a moving robot once; an unconfirmed stop gets no heartbeat; walking resumes with the picture")
}

/** M2: a gesture carries the stop epoch; one overtaken by a stop is refused by the gateway. */
private fun gestureEpoch() {
  val wave = driver()
  wave.driver.say("挥挥手")
  // The request has left the phone; the user's stop is confirmed before it reaches the gateway.
  wave.link.beforeGesture = { wave.link.beforeGesture = null; check(wave.driver.fast().stopNow("user").ok) }
  wave.driver.call("ge-1", "robot_gesture", """{"gesture":"wave"}"""); wave.runner.run(); wave.driver.drain()
  check(wave.link.gestureEpochs == listOf(3L)) { "the gesture carried the epoch it was sent under: ${wave.link.gestureEpochs}" }
  check(wave.link.order == listOf("stop") && wave.link.gestures.isEmpty()) { "a gesture that arrives after the stop does not start: ${wave.link.order}" }
  check(wave.driver.outputFor("ge-1")!!.let { it.getString("code") == RobotCodes.STOPPED && !it.getBoolean("ok") }) { "409 superseded_by_stop -> ROBOT_STOPPED: ${wave.driver.outputFor("ge-1")}" }
  wave.driver.say("再挥一次手"); wave.complete("ge-2", "robot_gesture", """{"gesture":"wave"}""")
  check(wave.link.gestureEpochs.last() == 4L && wave.driver.outputFor("ge-2")!!.getBoolean("ok") && wave.link.gestures.size == 1) { "a new request under the new epoch runs" }
  // The gateway's own stop (watchdog) moves the epoch as well.
  wave.link.epoch = 9L
  wave.complete("ge-3", "robot_gesture", """{"gesture":"nod"}""")
  check(wave.link.gestures.size == 1 && wave.driver.outputFor("ge-3")!!.getString("code") == RobotCodes.STOPPED) { "a gesture planned before a watchdog stop is refused" }
  println("PASS gesture epoch (M2): a gesture overtaken by a user or watchdog stop is refused by the gateway and answered ROBOT_STOPPED")
}

/** M3: a stopped or failed task is reported, not retried, also while MOZI lies on the floor. */
private fun terminalOutcomes() {
  for((outcome, code) in listOf("recover_failed" to "", "watchdog_stopped" to RobotCodes.STOPPED, "timeout" to "")) {
    val down = driver()
    down.link.mode = "FALLEN"; down.link.recoverStands = false; down.link.outcome = outcome
    down.driver.say("站起来")
    down.complete("tf-1", "robot_recover")
    val out = down.driver.outputFor("tf-1")!!
    check(!out.getBoolean("ok") && out.getString("outcome") == outcome && out.optString("code") == code && out.getJSONObject("state").getBoolean("fallen")) { "$outcome is reported as it is: $out" }
    check(out.getString("next") != MossRobotProtocol.NEXT_RECOVER && "right now" !in out.getString("next") && "user asks" in out.getString("next")) { "$outcome: no immediate retry: $out" }
    down.runner.beat!!(); down.driver.drain()
    tick(RobotStallGuard.RECOVER_SILENCE_MS + 100); down.turn()
    down.reply("run-tf", "它还躺在地上，没能站起来。"); tick(RobotStallGuard.RECOVER_REPLY_MS + 100); down.turn()
    check(down.driver.commentaries().isEmpty()) { "$outcome: no reminder to recover follows: ${down.driver.commentaries()}" }
    check(down.link.started.size == 1) { "$outcome: nothing was started again" }
  }
  val fell = driver()
  fell.link.outcome = "fallen"; fell.driver.say("往前走")
  fell.complete("tf-2", "robot_execute_motion", """{"intent":"drive","distance_cm":30}""")
  check(fell.driver.outputFor("tf-2")!!.getString("next") == MossRobotProtocol.NEXT_RECOVER) { "a walk that ends in a fall still asks for recover" }
  println("PASS terminal outcomes (M3): recover_failed, watchdog_stopped and timeout with MOZI down are reported without a retry order or a reminder")
}

/** Starts every task and stop on a thread of its own, like production. */
private class ThreadRunner : RobotFastPath.Runner {
  override fun stop(block: () -> Unit) { Thread(block).apply { isDaemon = true }.start() }
  override fun task(block: () -> Unit) { Thread(block).apply { isDaemon = true }.start() }
  override fun heartbeat(intervalMs: Long, beat: () -> Boolean) {}
  override fun record(block: () -> Unit) = block()
  override fun pause(ms: Long) {}
}

/** M4: commands reach the gateway in the model's order; a replaced command that was not sent yet is never sent. */
private fun submissionOrder() {
  val drive = """{"intent":"drive","distance_cm":30}"""; val turn = """{"intent":"turn","angle_deg":-30}"""
  // The runner starts the newer task first.
  val swap = driver()
  swap.driver.say("往前走，不对，向左转")
  swap.driver.call("o-old", "robot_execute_motion", drive); swap.driver.call("o-new", "robot_execute_motion", turn)
  swap.runner.tasks.removeLast().invoke(); swap.runner.run(); swap.driver.drain()
  check(swap.link.order == listOf("execute_motion:turn")) { "only the newer command reaches the gateway: ${swap.link.order}" }
  check(swap.driver.outputFor("o-old")!!.getString("outcome") == "preempted" && swap.driver.outputFor("o-new")!!.getBoolean("ok")) { "both are answered" }
  swap.driver.event(MossWireProtocol.Event.ItemCreated("o-old")); swap.driver.event(MossWireProtocol.Event.ItemCreated("o-new"))
  check(swap.driver.responseCreates("o-old") == 0 && swap.driver.responseCreates("o-new") == 1) { "only the newer one asks the model to go on" }
  // A gesture and a walk keep their order too.
  val mixed = driver()
  mixed.driver.say("挥手然后往前走")
  mixed.driver.call("o-g", "robot_gesture", """{"gesture":"wave"}"""); mixed.driver.call("o-w", "robot_execute_motion", drive)
  mixed.runner.tasks.removeLast().invoke(); mixed.runner.run(); mixed.driver.drain()
  check(mixed.link.order == listOf("gesture:wave", "execute_motion:drive")) { "acceptance order: ${mixed.link.order}" }

  // Real threads from here on.
  class Threaded(val link: FakeLink = FakeLink()) {
    val outputs = java.util.concurrent.LinkedBlockingQueue<RobotFastPath.Signal.Output>()
    val fast = RobotFastPath(RobotMode(link, 4, ThreadRunner())) { if(it is RobotFastPath.Signal.Output) outputs.add(it) }
    fun output(): RobotFastPath.Signal.Output = outputs.poll(5, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer within 5 s")
  }
  fun gate() = java.util.concurrent.CountDownLatch(1)
  // The older command's state read is slow; the newer one is accepted meanwhile.
  val slowState = Threaded()
  val inState = gate(); val stateGate = gate()
  slowState.link.beforeState = { slowState.link.beforeState = null; inState.countDown(); stateGate.await() }
  slowState.fast.toolCall(1L, "ss-old", MossRobotProtocol.EXECUTE_MOTION, drive)
  check(inState.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the older command is reading the state" }
  slowState.fast.toolCall(1L, "ss-new", MossRobotProtocol.EXECUTE_MOTION, turn)
  Thread.sleep(150)
  check(slowState.link.order.isEmpty()) { "the newer command does not overtake: ${slowState.link.order}" }
  stateGate.countDown()
  val stateAnswers = listOf(slowState.output(), slowState.output()).associateBy { it.callId }
  check(slowState.link.order == listOf("execute_motion:turn")) { "the replaced command is not sent after its slow state read: ${slowState.link.order}" }
  check(stateAnswers["ss-old"]!!.let { it.result.output.getString("outcome") == "preempted" && !it.reply } && stateAnswers["ss-new"]!!.result.output.getBoolean("ok")) { "answers" }
  // The older command's submit is slow: it was already on its way, so it lands first and the newer one replaces it at the gateway.
  val slowSubmit = Threaded()
  val inSubmit = gate(); val submitGate = gate()
  slowSubmit.link.beforeStart = { slowSubmit.link.beforeStart = null; inSubmit.countDown(); submitGate.await() }
  slowSubmit.fast.toolCall(1L, "sb-old", MossRobotProtocol.EXECUTE_MOTION, drive)
  check(inSubmit.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the older command is being submitted" }
  slowSubmit.fast.toolCall(1L, "sb-new", MossRobotProtocol.EXECUTE_MOTION, turn)
  Thread.sleep(150)
  check(slowSubmit.link.order.isEmpty()) { "the newer command waits for the one already on its way: ${slowSubmit.link.order}" }
  submitGate.countDown()
  slowSubmit.output(); slowSubmit.output()
  check(slowSubmit.link.order == listOf("execute_motion:drive", "execute_motion:turn")) { "the newer command is the last the gateway hears: ${slowSubmit.link.order}" }
  // A stop never waits in that line.
  val urgent = Threaded()
  val inSlow = gate(); val slowGate = gate()
  urgent.link.beforeStart = { urgent.link.beforeStart = null; inSlow.countDown(); slowGate.await() }
  urgent.fast.toolCall(1L, "ur-old", MossRobotProtocol.EXECUTE_MOTION, drive)
  check(inSlow.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: a submit is in flight" }
  urgent.fast.toolCall(1L, "ur-new", MossRobotProtocol.EXECUTE_MOTION, turn)
  val began = System.nanoTime()
  val reply = urgent.fast.stopNow("user")
  val stopMs = (System.nanoTime() - began) / 1_000_000
  check(reply.ok && urgent.link.order == listOf("stop") && stopMs < 1_000) { "the stop went out while a submit was still in flight: $stopMs ms ${urgent.link.order}" }
  slowGate.countDown()
  val stopped = listOf(urgent.output(), urgent.output())
  check(urgent.link.order == listOf("stop") && stopped.all { it.result.output.getString("code") == RobotCodes.STOPPED }) { "nothing accepted before the stop starts after it: ${urgent.link.order}" }
  println("PASS submission order (M4): reversed scheduling, a slow state read and a slow submit never let an older command land after a newer one; a stop does not queue")
}

/** Tasks on threads of their own, like production. A stop runs where it is issued, so it is over before the call that caused it is answered. */
private class TaskThreads : RobotFastPath.Runner {
  override fun stop(block: () -> Unit) = block()
  override fun task(block: () -> Unit) { Thread(block).apply { isDaemon = true }.start() }
  override fun heartbeat(intervalMs: Long, beat: () -> Boolean) {}
  override fun record(block: () -> Unit) = block()
  /** Run once on the task's thread, in place of the wait before a result that asks for a next step is handed over. */
  @Volatile var onPause: (() -> Unit)? = null
  override fun pause(ms: Long) { onPause?.also { onPause = null }?.invoke() }
}

/** The real fast path on real threads over a gateway whose long-polls the test holds and answers one by one. */
private class Bench {
  class Poll {
    val entered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    @Volatile var reply: (() -> RobotReply)? = null
  }
  val link = FakeLink()
  val outputs = java.util.concurrent.LinkedBlockingQueue<RobotFastPath.Signal.Output>()
  val states = java.util.Collections.synchronizedList(ArrayList<LiveAudioEvent.Robot>())
  /** Late results: how a motion ended whose call was answered while it ran on. */
  val lates = java.util.concurrent.LinkedBlockingQueue<RobotFastPath.Signal.Late>()
  /** Context notes that are not late results. */
  val notes = java.util.Collections.synchronizedList(ArrayList<String>())
  val runner = TaskThreads()
  val fast = RobotFastPath(RobotMode(link, 4, runner)) {
    if(it is RobotFastPath.Signal.Output) outputs.add(it) else if(it is RobotFastPath.Signal.State) states.add(it.event) else if(it is RobotFastPath.Signal.Late) lates.add(it)
    else if(it is RobotFastPath.Signal.Note) notes.add(it.text)
  }
  private val polls = java.util.concurrent.ConcurrentHashMap<String, Poll>()
  private fun poll(task: String) = polls.getOrPut(task) { Poll() }
  init {
    link.poll = { task -> poll(task).let { it.entered.countDown(); check(it.release.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "poll of $task never answered" }; it.reply!!() } }
  }
  /** Waits until the gateway is being polled for [task]. */
  fun polled(task: String) = check(poll(task).entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: $task is not being followed" }
  /** The poll of [task] ends with [reply] now. */
  fun answer(task: String, reply: () -> RobotReply) { poll(task).let { it.reply = reply; it.release.countDown() } }
  fun lose(task: String) = answer(task) { RobotReply(RobotCodes.UNREACHABLE, error = "SocketTimeoutException") }
  fun output(id: String): RobotFastPath.Signal.Output =
    (outputs.poll(5, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer for $id within 5 s")).also { check(it.callId == id) { "expected the answer of $id, got ${it.callId}: ${it.result.output}" } }
  /** "Forward" is under way and followed; "no, turn left" replaced it at the gateway and is followed too. */
  fun replaced() {
    fast.toolCall(1L, "old", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":30}"""); polled("t-1")
    fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"turn","angle_deg":-30}"""); polled("t-2")
    check(link.order == listOf("execute_motion:drive", "execute_motion:turn")) { "fixture: both reached the gateway in order: ${link.order}" }
  }
}

/** CON579-R2-M1: what comes back late for a task a newer one replaced ends that call only. */
private fun replacedTaskPoll() {
  // The old task's poll connection times out while the new task runs.
  val late = Bench(); late.replaced()
  val shown = late.fast.status()
  check(shown == LiveAudioEvent.Robot("moving", "", MossRobotProtocol.EXECUTE_MOTION)) { "fixture: the page shows the robot moving: $shown" }
  late.lose("t-1")
  val old = late.output("old")
  check(late.link.stops == 0 && late.link.order == listOf("execute_motion:drive", "execute_motion:turn")) { "the replaced task's lost poll does not stop the new task: ${late.link.order}" }
  check(old.result.output.getString("outcome") == "preempted" && !old.reply) { "the old call ends quietly as replaced: ${old.result.output}" }
  check(late.fast.moving() && late.fast.status() == shown && late.states.none { it.state == "unreachable" }) { "the link state is still the new task's: ${late.states}" }
  late.answer("t-2") { late.link.finished("t-2", "arrived") }
  val done = late.output("new")
  check(done.result.output.getBoolean("ok") && done.result.output.getString("outcome") == "arrived" && done.reply && late.link.stops == 0) { "the new task ends normally and is reported: ${done.result.output}" }

  // The task that owns the robot loses its poll: that still stops the robot.
  val own = Bench(); own.replaced()
  own.lose("t-2")
  val lost = own.output("new")
  check(own.link.stops == 1 && own.link.order.last() == "stop") { "the running task's lost poll stops the robot: ${own.link.order}" }
  check(lost.result.output.getString("code") == RobotCodes.UNREACHABLE && lost.reply) { "and is reported as it is: ${lost.result.output}" }
  own.answer("t-1") { own.link.finished("t-1", "preempted") }
  check(!own.output("old").reply && own.link.stops == 1) { "the replaced call's answer adds nothing" }

  // The old poll answers after the new task is over: neither its state nor its result is the robot's any more.
  val after = Bench(); after.replaced()
  after.answer("t-2") { after.link.finished("t-2", "arrived") }
  val arrived = after.output("new")
  after.fast.delivered(arrived, SystemClock.now)
  val idle = after.fast.status()
  check(idle.state == "ready" && !after.fast.moving()) { "fixture: the new task arrived: $idle" }
  val stale = JSONObject().put("mozi_mode", "FALLEN").put("fallen", true).put("is_moving", true).put("stop_epoch", after.link.epoch)
  after.answer("t-1") { after.link.finished("t-1", "preempted", stale) }
  val quiet = after.output("old")
  after.fast.delivered(quiet, SystemClock.now)
  check(after.fast.status() == idle && !after.fast.moving() && after.states.none { it.state == "fallen" }) { "a replaced task's last state is not published: ${after.states}" }
  check(after.fast.nudge(SystemClock.now + RobotStallGuard.MOVE_SILENCE_MS + 1, speaking = false) == MossRobotProtocol.NUDGE_MOVE) { "the new task's result is still the one being watched" }
  val gone = Bench(); gone.replaced()
  gone.answer("t-2") { gone.link.finished("t-2", "arrived") }; gone.output("new")
  gone.lose("t-1"); gone.output("old")
  check(gone.link.stops == 0 && gone.states.none { it.state == "unreachable" }) { "a poll lost after the new task ended stops nothing: ${gone.states}" }

  // The old poll fails while the new command is on its way to the gateway: the new command decides.
  fun onTheWay(): Pair<Bench, java.util.concurrent.CountDownLatch> {
    val bench = Bench()
    bench.fast.toolCall(1L, "old", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":30}"""); bench.polled("t-1")
    val sending = java.util.concurrent.CountDownLatch(1); val arrive = java.util.concurrent.CountDownLatch(1)
    bench.link.beforeStart = { bench.link.beforeStart = null; sending.countDown(); check(arrive.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
    bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"turn","angle_deg":-30}""")
    check(sending.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the new command left the phone" }
    bench.lose("t-1"); bench.parked("old")
    // CON579-R4-M2: whether the old call's answer asks the model to go on is the new command's outcome too, so it waits for it.
    check(bench.outputs.isEmpty() && bench.link.stops == 0) { "no stop and no answer while the new command is on its way: ${bench.link.order}" }
    return bench to arrive
  }
  val (taken, takenArrives) = onTheWay()
  takenArrives.countDown(); taken.polled("t-2")
  check(!taken.output("old").reply) { "accepted by the gateway: the old call ends quietly" }
  taken.answer("t-2") { taken.link.finished("t-2", "arrived") }
  check(taken.output("new").result.output.getBoolean("ok") && taken.link.stops == 0) { "accepted by the gateway: it replaced the old task, nothing is stopped: ${taken.link.order}" }
  val (refused, refusedArrives) = onTheWay()
  refused.link.mode = "ESTOP"; refusedArrives.countDown()
  check(refused.output("new").result.output.getString("code") == RobotCodes.NOT_READY) { "fixture: the gateway refused the new command" }
  check(refused.link.stops == 1 && refused.link.order == listOf("execute_motion:drive", "stop")) { "refused: the old task is still running unfollowed, so it is stopped: ${refused.link.order}" }
  check(refused.output("old").let { it.reply && it.result.output.getString("code") == RobotCodes.UNREACHABLE }) { "refused: the old task was the robot's to the end, and its lost poll is reported" }
  println("PASS replaced task (R2-M1): its lost poll, late state and late result end that call only; the running task's lost poll still stops the robot; a new command on its way decides for the old one")
}

private val fastOwn = RobotFastPath::class.java.getDeclaredField("own").apply { isAccessible = true }
private val fastLock = RobotFastPath::class.java.getDeclaredField("lock").apply { isAccessible = true }
/** Waits until the call [id] is over: nothing follows it any more and the fast path has forgotten it. */
private fun Bench.ended(id: String) {
  val own = fastOwn.get(fast) as RobotOwnership<*>; val lock = fastLock.get(fast)
  val until = System.nanoTime() + 5_000_000_000L
  while(synchronized(lock) { own.known(id) }) { check(System.nanoTime() < until) { "$id never ended" }; Thread.sleep(2) }
}
/** Waits until the answer of [id] is held back for a newer command that is still on its way. */
private fun Bench.parked(id: String) {
  val own = fastOwn.get(fast); val lock = fastLock.get(fast)
  val until = System.nanoTime() + 5_000_000_000L
  while(synchronized(lock) { "parked=[$id]" !in own.toString() }) { check(System.nanoTime() < until) { "$id never ended" }; Thread.sleep(2) }
}
/** "Forward" is under way at the gateway and followed. */
private fun Bench.walking() { fast.toolCall(1L, "old", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":30}"""); polled("t-1") }
/** The model asks for a routine the gateway does not know: refused there, and "forward" goes on. */
private fun Bench.refusedReplacement() {
  link.beforeStart = { link.beforeStart = null; link.fail = RobotCodes.REJECTED }
  fast.toolCall(1L, "new", MossRobotProtocol.PLAY_MOTION, """{"motion_name":"unavailable-motion"}""")
  val refused = output("new"); link.fail = ""
  check(refused.result.output.getString("code") == RobotCodes.REJECTED && link.order == listOf("execute_motion:drive") && link.stops == 0) { "fixture: the gateway refused the new command and the old task runs on: ${link.order}" }
}
/** "No, turn left" has left the phone and not reached the gateway; the returned latch lets it arrive. */
private fun Bench.replacementOnTheWay(): java.util.concurrent.CountDownLatch {
  val sending = java.util.concurrent.CountDownLatch(1); val arrive = java.util.concurrent.CountDownLatch(1)
  link.beforeStart = { link.beforeStart = null; sending.countDown(); check(arrive.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
  fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"turn","angle_deg":-30}""")
  check(sending.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the new command left the phone" }
  return arrive
}

/**
 * CON579-R3-M1: the task the gateway accepted last has the robot, whatever became of the calls made
 * since. Cancelling it stops the robot, also after the gateway refused a newer command; cancelling a
 * task a newer one replaced there stops nothing. [only] runs one case by name.
 */
private fun cancelledTask(only: String? = null) {
  val cases = linkedMapOf<String, () -> Unit>(
    // The reported sequence: A runs, B is refused by the gateway, the provider cancels A.
    "refused" to {
      val bench = Bench(); bench.walking(); bench.refusedReplacement()
      check(bench.fast.cancel("old")) { "a robot call" }
      check(bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "cancelling the task that still runs after a refused replacement stops the robot: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "stopped") }; bench.ended("old")
      check(bench.outputs.isEmpty() && bench.link.stops == 1) { "the cancelled call is not answered, and one stop was enough" }
    },
    // B replaced A at the gateway: cancelling A ends A's call and leaves B alone.
    "replaced" to {
      val bench = Bench(); bench.replaced()
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "cancelling a replaced task does not stop the new one: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "preempted") }; bench.ended("old")
      check(bench.outputs.isEmpty() && bench.fast.moving()) { "the old call just ends; the new task still runs" }
      bench.answer("t-2") { bench.link.finished("t-2", "arrived") }
      check(bench.output("new").let { it.result.output.getBoolean("ok") && it.reply } && bench.link.stops == 0) { "the new task ends normally: ${bench.link.order}" }
    },
    // A is cancelled while B is on its way to the gateway: B decides. Accepted: nothing is stopped.
    "onTheWayAccepted" to {
      val bench = Bench(); bench.walking(); val arrive = bench.replacementOnTheWay()
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "no stop while the new command is on its way: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "preempted") }; bench.ended("old")
      arrive.countDown(); bench.polled("t-2")
      bench.answer("t-2") { bench.link.finished("t-2", "arrived") }
      check(bench.output("new").result.output.getBoolean("ok") && bench.link.stops == 0 && bench.link.order == listOf("execute_motion:drive", "execute_motion:turn")) {
        "accepted by the gateway: it replaced the cancelled task, nothing is stopped: ${bench.link.order}" }
    },
    // Refused: the cancelled task still runs, with nobody following it, so it is stopped.
    "onTheWayRefused" to {
      val bench = Bench(); bench.walking(); val arrive = bench.replacementOnTheWay()
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "no stop while the new command is on its way: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "running") }; bench.ended("old")
      bench.link.mode = "ESTOP"; arrive.countDown()
      check(bench.output("new").result.output.getString("code") == RobotCodes.NOT_READY) { "fixture: the gateway refused the new command" }
      check(bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "refused: the cancelled task is stopped: ${bench.link.order}" }
    },
    // No replacement at all: cancelling the running task stops it, as before.
    "current" to {
      val bench = Bench(); bench.walking()
      check(bench.fast.cancel("old") && bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "cancelling the running task stops the robot: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "stopped") }; bench.ended("old")
      check(bench.outputs.isEmpty() && !bench.fast.cancel("old")) { "not answered, and gone" }
    },
    // Cancelled while its own command is on its way: the stop is out before the command arrives, so it never starts.
    "unsent" to {
      val bench = Bench()
      val sending = java.util.concurrent.CountDownLatch(1); val arrive = java.util.concurrent.CountDownLatch(1)
      bench.link.beforeStart = { bench.link.beforeStart = null; sending.countDown(); check(arrive.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
      bench.fast.toolCall(1L, "old", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":30}""")
      check(sending.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the command left the phone" }
      check(bench.fast.cancel("old") && bench.link.order == listOf("stop")) { "a command cancelled on its way is fenced by a stop: ${bench.link.order}" }
      arrive.countDown(); bench.ended("old")
      check(bench.link.started.isEmpty() && bench.outputs.isEmpty()) { "and does not start behind it: ${bench.link.order}" }
    },
    // The running task's own lost poll still stops the robot, with and without a refused replacement.
    "pollLost" to {
      val bench = Bench(); bench.walking()
      bench.lose("t-1")
      check(bench.output("old").result.output.getString("code") == RobotCodes.UNREACHABLE && bench.link.stops == 1) { "the running task's lost poll stops the robot: ${bench.link.order}" }
      val after = Bench(); after.walking(); after.refusedReplacement()
      after.lose("t-1")
      check(after.output("old").result.output.getString("code") == RobotCodes.UNREACHABLE && after.link.stops == 1 && after.link.order.last() == "stop") {
        "after a refused replacement the old task still owns the robot: its lost poll stops it: ${after.link.order}" }
    },
    // After a refused replacement the robot still moves under the old task: it counts as moving and is shown so.
    "moving" to {
      val bench = Bench(); bench.walking()
      val shown = bench.fast.status()
      check(shown == LiveAudioEvent.Robot("moving", "", MossRobotProtocol.EXECUTE_MOTION) && bench.fast.moving()) { "fixture: the walk is under way: $shown" }
      bench.refusedReplacement()
      check(bench.fast.moving()) { "the old task is still the robot's motion after the refusal" }
      check(bench.fast.status() == shown && bench.states.none { it.state == "ready" }) { "the published state stays moving with the old task's tool: ${bench.states}" }
      check(bench.fast.busy(SystemClock.now + RobotFastPath.GRACE_MS + 1)) { "and Live Talk does not go to standby under it" }
      bench.answer("t-1") { bench.link.finished("t-1", "arrived") }; bench.output("old")
      check(!bench.fast.moving() && bench.fast.status().state == "ready") { "over once the old task ended: ${bench.fast.status()}" }
    },
    // The local voice stop acts on it too.
    "voice" to {
      val bench = Bench(); bench.walking(); bench.refusedReplacement()
      bench.fast.heard("停", SystemClock.now, final = true)
      check(bench.link.stops == 1 && bench.fast.stoppedByUser) { "a stop word stops the old task after a refused replacement: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "stopped") }; bench.output("old")
    },
    // In the driver: losing the picture, and hot standby, stop the old task after a refused replacement.
    "sight" to {
      fun refused(): Pair<Rig, () -> Unit> {
        val rig = driver(); rig.driver.say("往前走")
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        rig.link.poll = { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); null }
        rig.driver.call("v-old", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":100}""")
        val walk = rig.runner.tasks.removeFirst()
        val thread = Thread(walk).apply { isDaemon = true; start() }
        check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the walk is under way and followed" }
        rig.link.beforeStart = { rig.link.beforeStart = null; rig.link.fail = RobotCodes.REJECTED }
        rig.driver.call("v-new", MossRobotProtocol.PLAY_MOTION, """{"motion_name":"unavailable-motion"}"""); rig.runner.run(); rig.link.fail = ""; rig.driver.drain()
        check(rig.driver.outputFor("v-new")!!.getString("code") == RobotCodes.REJECTED && rig.link.stops == 0 && rig.link.started.size == 1) { "fixture: the replacement was refused: ${rig.driver.outputFor("v-new")}" }
        return rig to { release.countDown(); thread.join(5_000); check(!thread.isAlive) { "the walk's thread ended" }; rig.driver.drain() }
      }
      val (dark, darkEnd) = refused()
      dark.driver.live(LiveAudioCommand.SetVideo("none")); dark.driver.drain()
      check(dark.link.stops == 1) { "losing the picture stops the old task after a refused replacement: ${dark.link.stops}" }
      darkEnd()
      val (hot, hotEnd) = refused()
      tick(600_000); hot.driver.invoke("checkStandby", SystemClock.now)
      check(hot.driver.get("standbyState") == "active" && hot.link.stops == 0) { "no standby under the old task" }
      hot.driver.invoke("enterHot", "manual")
      // Hot standby also ends the capture, which stops a call still under way once more; the stop is idempotent.
      check(hot.link.stops >= 1) { "hot standby stops the old task after a refused replacement: ${hot.link.stops}" }
      hotEnd()
    })
  if(only != null) { (cases[only] ?: error("unknown r3m1 case $only"))(); println("PASS r3m1:$only"); return }
  for(case in cases.values) case()
  println("PASS cancelled task (R3-M1): cancelling the task that has the robot stops it, also after a refused replacement; a replaced task's cancel stops nothing; " +
    "a command on its way decides; the old task counts as moving for status, voice stop, picture loss and standby")
}

/** "Forward" has reached the gateway and runs there; its answer is still on the way to the phone. The returned latch delivers it. */
private fun Bench.acceptedUnanswered(): java.util.concurrent.CountDownLatch {
  val running = java.util.concurrent.CountDownLatch(1); val deliver = java.util.concurrent.CountDownLatch(1)
  link.afterStart = { link.afterStart = null; running.countDown(); check(deliver.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
  fast.toolCall(1L, "old", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":30}""")
  check(running.await(5, java.util.concurrent.TimeUnit.SECONDS) && link.order == listOf("execute_motion:drive")) { "fixture: the gateway runs the walk" }
  return deliver
}
private const val TURN = """{"intent":"turn","angle_deg":-30}"""
private const val ROUTINE = """{"motion_name":"unavailable-motion"}"""
private fun fallenState(epoch: Long) = JSONObject().put("mozi_mode", "FALLEN").put("fallen", true).put("is_moving", false).put("stop_epoch", epoch).put("active_task", JSONObject.NULL)

/**
 * CON579-R4-M1: the gateway has accepted A and its answer is still on the way when the provider
 * cancels A. Whatever is queued behind A decides: nothing, so the stop goes out at once; a command
 * the gateway refuses, never gets or that is dropped, so A is stopped then; a command the gateway
 * accepts, so nothing is stopped. [only] runs one case by name.
 */
private fun cancelledBeforeItsAnswer(only: String? = null) {
  val cases = linkedMapOf<String, () -> Unit>(
    // Nothing behind it: the stop fences the command, and stops it if it already runs.
    "none" to {
      val bench = Bench(); val deliver = bench.acceptedUnanswered()
      check(bench.fast.cancel("old") && bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "cancelled on its way: stopped at once: ${bench.link.order}" }
      deliver.countDown(); bench.answer("t-1") { bench.link.finished("t-1", "stopped") }; bench.ended("old")
      check(bench.outputs.isEmpty() && bench.link.stops == 1 && !bench.fast.moving()) { "not answered, one stop, nothing moves" }
    },
    // The reported sequence: B is queued behind A, A is cancelled, A's acceptance arrives, the gateway refuses B.
    "refused" to {
      val bench = Bench(); val deliver = bench.acceptedUnanswered()
      bench.link.failStart = RobotCodes.REJECTED
      bench.fast.toolCall(1L, "new", MossRobotProtocol.PLAY_MOTION, ROUTINE)
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "no stop while the newer command is still to be sent: ${bench.link.order}" }
      deliver.countDown()
      check(bench.output("new").let { it.result.output.getString("code") == RobotCodes.REJECTED && it.reply }) { "fixture: the gateway refused the newer command" }
      check(bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "refused: the cancelled task ran on with nobody following it, so it is stopped: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "stopped") }; bench.ended("old")
      check(bench.outputs.isEmpty() && !bench.fast.moving() && bench.link.stops == 1) { "the cancelled call is not answered, and nothing moves any more" }
    },
    // The gateway accepts B: it replaced the cancelled task there, so nothing is stopped and B runs on.
    "accepted" to {
      val bench = Bench(); val deliver = bench.acceptedUnanswered()
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "no stop while the newer command is still to be sent" }
      deliver.countDown(); bench.polled("t-2")
      bench.answer("t-1") { bench.link.finished("t-1", "preempted") }; bench.ended("old")
      check(bench.link.stops == 0 && bench.link.order == listOf("execute_motion:drive", "execute_motion:turn") && bench.fast.moving()) { "accepted: the newer task is not stopped: ${bench.link.order}" }
      bench.answer("t-2") { bench.link.finished("t-2", "arrived") }
      check(bench.output("new").let { it.result.output.getBoolean("ok") && it.reply } && bench.link.stops == 0) { "and ends normally" }
    },
    // B never gets an answer from the gateway: nobody knows what runs, so the robot is stopped.
    "lost" to {
      val bench = Bench(); val deliver = bench.acceptedUnanswered()
      bench.link.failStart = RobotCodes.UNREACHABLE
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "no stop while the newer command is still to be sent" }
      deliver.countDown()
      check(bench.output("new").result.output.getString("code") == RobotCodes.UNREACHABLE) { "fixture: the newer command got no answer" }
      check(bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "the newer command was lost: the cancelled task is stopped: ${bench.link.order}" }
    },
    // B is cancelled too before it is sent: nothing is on its way any more, so the stop goes out now.
    "unsent" to {
      val bench = Bench(); val deliver = bench.acceptedUnanswered()
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "no stop while the newer command is still to be sent" }
      check(bench.fast.cancel("new") && bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "the newer command will not be sent: stopped now: ${bench.link.order}" }
      deliver.countDown(); bench.answer("t-1") { bench.link.finished("t-1", "stopped") }; bench.ended("old"); bench.ended("new")
      check(bench.outputs.isEmpty() && bench.link.started.size == 1) { "neither is answered and the newer one never starts: ${bench.link.order}" }
    },
    // B is replaced by C before it is sent: C decides. Refused: stop. Accepted: nothing is stopped.
    "overtaken" to {
      for(accepted in listOf(false, true)) {
        val bench = Bench(); val deliver = bench.acceptedUnanswered()
        bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
        if(!accepted) bench.link.failStart = RobotCodes.REJECTED
        bench.fast.toolCall(1L, "newest", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":10}""")
        check(bench.fast.cancel("old") && bench.link.stops == 0) { "no stop while a newer command is still to be sent" }
        deliver.countDown()
        check(bench.output("new").let { it.result.output.getString("outcome") == "preempted" && !it.reply }) { "the command in the middle is never sent" }
        if(accepted) {
          bench.polled("t-2")
          check(bench.link.stops == 0 && bench.link.order == listOf("execute_motion:drive", "execute_motion:drive")) { "accepted: nothing is stopped: ${bench.link.order}" }
          bench.answer("t-1") { bench.link.finished("t-1", "preempted") }; bench.answer("t-2") { bench.link.finished("t-2", "arrived") }
          check(bench.output("newest").reply && bench.link.stops == 0) { "and the newest task ends normally" }
        } else {
          check(bench.output("newest").result.output.getString("code") == RobotCodes.REJECTED) { "fixture: the gateway refused the newest command" }
          check(bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "refused: the cancelled task is stopped: ${bench.link.order}" }
        }
      }
    },
    // A newer command whose own answer is lost while a healthy task runs: it may have replaced that task, so the robot is stopped.
    "unconfirmed" to {
      val bench = Bench(); bench.walking()
      bench.link.failStart = RobotCodes.UNREACHABLE
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(bench.output("new").let { it.result.output.getString("code") == RobotCodes.UNREACHABLE && it.reply }) { "the newer command got no answer and says so" }
      check(bench.link.stops == 1 && bench.link.order == listOf("execute_motion:drive", "stop")) { "nobody knows which task runs: stopped: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "stopped") }
      check(bench.output("old").let { it.result.output.getString("outcome") == "stopped" && it.result.follow == MossRobotProtocol.Follow.None }) { "the old task reports the stop" }
    },
    // Cancelling a command that waits behind a healthy task just drops it: the task goes on and is reported.
    "queuedBehindHealthy" to {
      val bench = Bench(); bench.walking()
      val sending = java.util.concurrent.CountDownLatch(1); val arrive = java.util.concurrent.CountDownLatch(1)
      bench.link.beforeGesture = { bench.link.beforeGesture = null; sending.countDown(); check(arrive.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
      bench.fast.toolCall(1L, "wave", MossRobotProtocol.GESTURE, """{"gesture":"wave"}""")
      check(sending.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: a gesture holds the line" }
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(bench.fast.cancel("new") && bench.link.stops == 0) { "a command that was never sent is dropped without a stop: ${bench.link.order}" }
      arrive.countDown(); bench.output("wave"); bench.ended("new")
      check(bench.link.stops == 0 && bench.link.started.size == 1 && bench.fast.moving()) { "the walk goes on: ${bench.link.order}" }
      bench.answer("t-1") { bench.link.finished("t-1", "arrived") }
      check(bench.output("old").let { it.result.output.getBoolean("ok") && it.reply && it.result.follow == MossRobotProtocol.Follow.Move }) { "and its arrival asks the model to go on" }
    })
  if(only != null) { (cases[only] ?: error("unknown r4m1 case $only"))(); println("PASS r4m1:$only"); return }
  for(case in cases.values) case()
  println("PASS cancel before the answer (R4-M1): a task cancelled while its acceptance was on the way is stopped at once, or when the command behind it is refused, lost or dropped; " +
    "an accepted one is not stopped; a lost submit stops the robot; a cancelled queued command leaves a healthy task alone")
}

/**
 * CON579-R4-M2: whether a task's end asks the model to go on follows what the gateway did with the
 * newer command, not that the model issued one. Refused: the old task was the robot's to its end, so
 * its result is answered aloud and the stall guard is armed. Accepted: the old result stays quiet and
 * the new task is left alone. After a stop or a cancel nothing asks for another motion.
 */
private fun completionAfterReplacement(only: String? = null) {
  val recoverAt = RobotStallGuard.RECOVER_SILENCE_MS + 1; val moveAt = RobotStallGuard.MOVE_SILENCE_MS + 1
  val cases = linkedMapOf<String, () -> Unit>(
    // The reported sequence: B is refused and explained; later A falls.
    "refusedThenFallen" to {
      val bench = Bench(); bench.walking(); bench.link.failStart = RobotCodes.REJECTED
      bench.fast.toolCall(1L, "new", MossRobotProtocol.PLAY_MOTION, ROUTINE)
      val refusal = bench.output("new")
      check(refusal.reply && refusal.result.output.getString("code") == RobotCodes.REJECTED && bench.link.stops == 0) { "fixture: the newer command was refused" }
      bench.fast.delivered(refusal, SystemClock.now); bench.fast.replyStarted(); bench.fast.replyEnded("That routine is not installed.", SystemClock.now)
      bench.answer("t-1") { bench.link.finished("t-1", "fallen", fallenState(bench.link.epoch)) }
      val fell = bench.output("old")
      check(fell.reply && fell.result.follow == MossRobotProtocol.Follow.Recover && fell.result.output.getString("next") == MossRobotProtocol.NEXT_RECOVER) { "the fall is answered aloud with the recover order: ${fell.result.output}" }
      bench.fast.delivered(fell, SystemClock.now)
      check(bench.fast.nudge(SystemClock.now + recoverAt, speaking = false) == MossRobotProtocol.NUDGE_RECOVER && bench.link.stops == 0) { "and the recovery reminder is armed" }
    },
    // The same for an arrival and a blocked path: the multi-step continuation is kept.
    "refusedThenMove" to {
      for(outcome in listOf("arrived", "blocked")) {
        val bench = Bench(); bench.walking(); bench.refusedReplacement()
        bench.answer("t-1") { bench.link.finished("t-1", outcome) }
        val ended = bench.output("old")
        check(ended.reply && ended.result.follow == MossRobotProtocol.Follow.Move) { "$outcome after a refused replacement asks for the next step: ${ended.result.output}" }
        bench.fast.delivered(ended, SystemClock.now)
        check(bench.fast.nudge(SystemClock.now + moveAt, speaking = false) == MossRobotProtocol.NUDGE_MOVE) { "$outcome: the reminder is armed" }
      }
    },
    // A falls while B is still on its way: B's outcome decides. Refused: both are answered, the fall last, so it is the one watched.
    "onTheWayRefused" to {
      val bench = Bench(); bench.walking(); val arrive = bench.replacementOnTheWay()
      bench.answer("t-1") { bench.link.finished("t-1", "fallen", fallenState(bench.link.epoch)) }; bench.parked("old")
      check(bench.outputs.isEmpty()) { "the old answer waits for the newer command's outcome" }
      bench.link.mode = "FALLEN"; arrive.countDown()
      val refusal = bench.output("new"); val fell = bench.output("old")
      check(refusal.reply && refusal.result.output.getString("code") == RobotCodes.NOT_READY && fell.reply && fell.result.follow == MossRobotProtocol.Follow.Recover) { "both answers are aloud: ${fell.result.output}" }
      bench.fast.delivered(refusal, SystemClock.now); bench.fast.delivered(fell, SystemClock.now)
      check(bench.fast.nudge(SystemClock.now + recoverAt, speaking = false) == MossRobotProtocol.NUDGE_RECOVER && bench.link.stops == 0) { "the fall is the result being watched" }
    },
    // Accepted: the old result is quiet, arms nothing, and the new task is not stopped.
    "onTheWayAccepted" to {
      val bench = Bench(); bench.walking(); val arrive = bench.replacementOnTheWay()
      bench.answer("t-1") { bench.link.finished("t-1", "arrived") }; bench.parked("old")
      check(bench.outputs.isEmpty()) { "the old answer waits for the newer command's outcome" }
      arrive.countDown(); bench.polled("t-2")
      val old = bench.output("old")
      check(!old.reply && bench.link.stops == 0 && bench.fast.moving()) { "accepted: the old result does not wake the model, and the new task runs: ${bench.link.order}" }
      bench.fast.delivered(old, SystemClock.now)
      check(bench.fast.nudge(SystemClock.now + moveAt, speaking = false) == null) { "and arms no reminder" }
      bench.answer("t-2") { bench.link.finished("t-2", "arrived") }
      check(bench.output("new").let { it.reply && it.result.output.getBoolean("ok") } && bench.link.stops == 0) { "the new task ends normally and is the one reported" }
    },
    // B was accepted first; A's own late result (it had arrived, or reports a fall) stays quiet whatever it says.
    "acceptedThenLate" to {
      val bench = Bench(); bench.replaced()
      bench.answer("t-1") { bench.link.finished("t-1", "fallen", fallenState(bench.link.epoch)) }
      val old = bench.output("old")
      bench.fast.delivered(old, SystemClock.now)
      check(!old.reply && bench.link.stops == 0 && bench.fast.moving() && bench.states.none { it.state == "fallen" }) { "a replaced task's late result is quiet and stops nothing: ${bench.states}" }
      check(bench.fast.nudge(SystemClock.now + recoverAt, speaking = false) == null) { "and arms no reminder" }
    },
    // The user stops the robot after the refused replacement: the old task reports the stop and asks for nothing more.
    "userStop" to {
      val bench = Bench(); bench.walking(); bench.refusedReplacement()
      bench.fast.stop("gui", latch = true)
      check(bench.link.stops == 1 && bench.fast.stoppedByUser) { "fixture: the user stopped the robot" }
      // The task's last word may still be a fall or an arrival: after the stop neither asks for a next motion.
      bench.answer("t-1") { bench.link.finished("t-1", "fallen", fallenState(bench.link.epoch)) }
      val ended = bench.output("old")
      check(ended.result.follow == MossRobotProtocol.Follow.None && ended.result.output.getString("code") == RobotCodes.STOPPED &&
        ended.result.output.getString("error") == MossRobotProtocol.STOPPED_BY_USER) { "after the user's stop the result is ROBOT_STOPPED, not a recover order: ${ended.result.output}" }
      bench.fast.delivered(ended, SystemClock.now)
      check(bench.fast.nudge(SystemClock.now + recoverAt, speaking = false) == null && bench.link.stops == 1) { "and nothing is watched" }
      bench.fast.toolCall(1L, "again", MossRobotProtocol.RECOVER, "{}")
      check(bench.output("again").result.output.getString("error") == MossRobotProtocol.STOPPED_BY_USER && bench.link.started.size == 1) { "a recovery the model still tries is refused until the user speaks" }
    },
    // The provider cancels the old task after the refused replacement: stopped, never answered, nothing watched.
    "cancel" to {
      val bench = Bench(); bench.walking(); bench.refusedReplacement()
      check(bench.fast.cancel("old") && bench.link.stops == 1) { "fixture: cancelled and stopped" }
      bench.answer("t-1") { bench.link.finished("t-1", "fallen", fallenState(bench.link.epoch)) }; bench.ended("old")
      check(bench.outputs.isEmpty() && bench.fast.nudge(SystemClock.now + recoverAt, speaking = false) == null) { "a cancelled task never wakes the model" }
    },
    // In the driver: response.create and the recovery reminder really go out for the fall after a refused replacement.
    "driver" to {
      val rig = driver(); rig.driver.say("往前走")
      val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
      rig.link.poll = { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); null }
      rig.driver.call("w-old", MossRobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":100}""")
      val thread = Thread(rig.runner.tasks.removeFirst()).apply { isDaemon = true; start() }
      check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the walk is under way and followed" }
      rig.link.failStart = RobotCodes.REJECTED
      rig.driver.call("w-new", MossRobotProtocol.PLAY_MOTION, ROUTINE); rig.runner.run(); rig.driver.drain()
      check(rig.driver.outputFor("w-new")!!.getString("code") == RobotCodes.REJECTED) { "fixture: the replacement was refused" }
      rig.driver.event(MossWireProtocol.Event.ItemCreated("w-new"))
      check(rig.driver.responseCreates("w-new") == 1) { "the refusal is explained" }
      rig.reply("run-refusal", "这个动作没有安装。")
      rig.link.outcome = "fallen"; release.countDown(); thread.join(5_000); check(!thread.isAlive) { "the walk's thread ended" }; rig.driver.drain()
      check(rig.driver.outputFor("w-old")!!.let { it.getString("outcome") == "fallen" && it.getString("next") == MossRobotProtocol.NEXT_RECOVER }) { "the fall reaches the provider: ${rig.driver.outputFor("w-old")}" }
      rig.driver.event(MossWireProtocol.Event.ItemCreated("w-old"))
      check(rig.driver.responseCreates("w-old") == 1) { "response.create is sent for the fall" }
      tick(recoverAt); rig.turn()
      check(rig.driver.commentaries() == listOf(MossRobotProtocol.NUDGE_RECOVER) && rig.link.stops == 0) { "and the silent model is reminded to recover: ${rig.driver.commentaries()}" }
    })
  if(only != null) { (cases[only] ?: error("unknown r4m2 case $only"))(); println("PASS r4m2:$only"); return }
  for(case in cases.values) case()
  println("PASS completion after a replacement (R4-M2): after a refused replacement the old task's fall, arrival or blocked path is answered aloud and watched; " +
    "after an accepted one it stays quiet and the new task is left alone; after a user stop or a cancel nothing asks for another motion")
}

private const val DANCE = """{"motion_name":"hiphop_dance","loop":true}"""
/** A looping routine was started and answered; the gateway runs it on ([FakeLink.activeTask]) with nobody polling it. */
private fun Bench.looping() {
  fast.connected()
  fast.toolCall(1L, "old", MossRobotProtocol.PLAY_MOTION, DANCE)
  val started = output("old")
  check(started.reply && started.result.output.getBoolean("looping") && link.order == listOf("play_motion:")) { "fixture: the loop was started and answered: ${started.result.output}" }
  link.activeTask = true; link.moving = true
}
/** "Forward" outlasted the wait for it: answered "still executing", and the gateway runs it on. */
private fun Bench.pastItsWait() {
  fast.connected()
  walking(); link.activeTask = true; link.moving = true
  answer("t-1") { RobotReply("", JSONObject().put("ok", true).put("task", JSONObject().put("task_id", "t-1").put("status", "running"))) }
  val running = output("old")
  check(running.reply && running.result.output.getString("status") == "running" && link.stops == 0) { "fixture: the walk is answered as still executing: ${running.result.output}" }
}
/** A gesture holds the submit line, so the next command stays queued on the phone; the returned latch lets the gesture through. */
private fun Bench.lineHeld(): java.util.concurrent.CountDownLatch {
  val sending = java.util.concurrent.CountDownLatch(1); val arrive = java.util.concurrent.CountDownLatch(1)
  link.beforeGesture = { link.beforeGesture = null; sending.countDown(); check(arrive.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
  fast.toolCall(1L, "wave", MossRobotProtocol.GESTURE, """{"gesture":"wave"}""")
  check(sending.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: a gesture holds the line" }
  return arrive
}
/**
 * The gateway's task ended by itself and the next heartbeat says so. [outcome] is what the record of [task] then reports;
 * null: the gateway no longer has the record (`unknown_task`).
 */
private fun Bench.gatewayIdle(mode: String = "STAND", outcome: String? = null, task: String = "t-1") {
  link.activeTask = false; link.moving = false; link.mode = mode
  answer(task) { if(outcome == null) RobotReply(RobotCodes.REJECTED, error = "unknown_task") else link.finished(task, outcome) }
  check(fast.heartbeat()) { "fixture: the heartbeat runs" }
}

/**
 * CON579-R5-M1: a call that was answered while its motion runs on (a looping routine, a task past
 * its wait) still holds the robot. Cancelling a command that was never sent stops nothing; a stop
 * that was already owed for a cancelled holder is still sent when the queued command behind it goes;
 * an accepted command replaces the motion, a refused one leaves it, every stop ends it, and its own
 * end is learned from the heartbeat and told to the model as a late result (R6-M1, [lateResult]).
 * [only] runs one case by name.
 */
private fun answeredWhileRunning(only: String? = null) {
  val cases = linkedMapOf<String, () -> Unit>(
    // The reported sequences: A runs on answered, B is queued on the phone and cancelled before it is sent.
    "loopQueuedCancel" to {
      for(heartbeat in listOf(false, true)) {
        val bench = Bench(); bench.looping()
        if(heartbeat) check(bench.fast.heartbeat()) { "fixture: the phone also heard from the gateway that the loop runs" }
        check(bench.fast.moving()) { "the answered loop counts as moving (heartbeat=$heartbeat)" }
        val arrive = bench.lineHeld()
        bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
        check(bench.fast.cancel("new")) { "a robot call" }
        check(bench.link.stops == 0 && bench.link.activeTask) { "cancelling a command that was never sent does not stop the loop (heartbeat=$heartbeat): ${bench.link.order}" }
        arrive.countDown(); bench.output("wave"); bench.ended("new")
        check(bench.link.stops == 0 && bench.link.started.size == 1 && bench.outputs.isEmpty()) { "the cancelled command is never sent and never answered: ${bench.link.order}" }
        check(bench.fast.moving() && bench.fast.status() == LiveAudioEvent.Robot("moving", "", MossRobotProtocol.PLAY_MOTION)) { "the loop is still shown moving: ${bench.fast.status()}" }
      }
    },
    "budgetQueuedCancel" to {
      val bench = Bench(); bench.pastItsWait()
      check(bench.fast.moving()) { "the walk past its wait counts as moving" }
      val arrive = bench.lineHeld()
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(bench.fast.cancel("new") && bench.link.stops == 0 && bench.link.activeTask) { "cancelling a command that was never sent does not stop the walk: ${bench.link.order}" }
      arrive.countDown(); bench.output("wave"); bench.ended("new")
      check(bench.link.stops == 0 && bench.link.started.size == 1 && bench.outputs.isEmpty() && bench.fast.moving()) { "the walk goes on, the cancelled command is never sent: ${bench.link.order}" }
    },
    // The other side: a stop really is owed. A is followed and cancelled, B waits behind it, B is cancelled before it is sent.
    "orphanQueuedCancel" to {
      val bench = Bench(); bench.walking()
      val arrive = bench.lineHeld()
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "the cancelled holder waits for the command behind it: ${bench.link.order}" }
      check(bench.fast.cancel("new") && bench.link.stops == 1 && bench.link.order.last() == "stop") { "that command will never be sent: the owed stop goes out now: ${bench.link.order}" }
      arrive.countDown(); bench.output("wave"); bench.answer("t-1") { bench.link.finished("t-1", "stopped") }; bench.ended("old"); bench.ended("new")
      check(bench.link.stops == 1 && bench.link.started.size == 1 && bench.outputs.isEmpty()) { "one stop, the command behind never starts, neither is answered: ${bench.link.order}" }
    },
    // The loop's answer is still held back for B, which is on the wire, when the provider cancels the loop: it was never
    // told, so the loop may not keep the robot. B is refused: the loop is stopped.
    "heldAnswerCancel" to {
      val bench = Bench(); bench.fast.connected()
      val aLeft = java.util.concurrent.CountDownLatch(1); val aArrives = java.util.concurrent.CountDownLatch(1)
      val bLeft = java.util.concurrent.CountDownLatch(1); val bArrives = java.util.concurrent.CountDownLatch(1)
      bench.link.beforeStart = {
        bench.link.beforeStart = { bench.link.beforeStart = null; bLeft.countDown(); check(bArrives.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
        aLeft.countDown(); check(aArrives.await(5, java.util.concurrent.TimeUnit.SECONDS))
      }
      bench.fast.toolCall(1L, "old", MossRobotProtocol.PLAY_MOTION, DANCE)
      check(aLeft.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the loop command left the phone" }
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      aArrives.countDown()
      check(bLeft.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the newer command left the phone" }
      bench.parked("old")
      check(bench.outputs.isEmpty() && bench.link.order == listOf("play_motion:") && bench.fast.moving()) { "fixture: the loop runs and its answer waits for the newer command" }
      check(bench.fast.cancel("old") && bench.link.stops == 0) { "cancelled while its answer was held back: the newer command decides: ${bench.link.order}" }
      bench.link.mode = "ESTOP"; bArrives.countDown()
      check(bench.output("new").result.output.getString("code") == RobotCodes.NOT_READY) { "fixture: the gateway refused the newer command" }
      check(bench.link.stops == 1 && bench.link.order == listOf("play_motion:", "stop") && bench.outputs.isEmpty() && !bench.fast.moving()) { "refused: the cancelled loop is stopped and never answered: ${bench.link.order}" }
    },
    // A newer command the gateway accepts replaces the loop: nothing is stopped.
    "loopReplaced" to {
      val bench = Bench(); bench.looping()
      bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN); bench.polled("t-2")
      check(bench.link.stops == 0 && bench.link.order == listOf("play_motion:", "execute_motion:turn")) { "an accepted command replaces the loop without a stop: ${bench.link.order}" }
      check(bench.fast.status() == LiveAudioEvent.Robot("moving", "", MossRobotProtocol.EXECUTE_MOTION)) { "the new task is the one shown: ${bench.fast.status()}" }
      // A heartbeat that finds the gateway idle a moment later says nothing about the new task, which is followed by its poll.
      bench.gatewayIdle()
      check(bench.fast.moving() && bench.link.stops == 0) { "the followed task is not ended by a heartbeat" }
      bench.answer("t-2") { bench.link.finished("t-2", "arrived") }
      check(bench.output("new").let { it.reply && it.result.output.getBoolean("ok") } && bench.link.stops == 0 && !bench.fast.moving()) { "and ends normally" }
    },
    // A newer command the gateway refuses leaves the loop running; one that gets no answer stops the robot.
    "loopRefusedOrLost" to {
      val refused = Bench(); refused.looping()
      refused.link.failStart = RobotCodes.REJECTED
      refused.fast.toolCall(1L, "new", MossRobotProtocol.PLAY_MOTION, ROUTINE)
      check(refused.output("new").let { it.reply && it.result.output.getString("code") == RobotCodes.REJECTED }) { "fixture: the gateway refused the newer command" }
      check(refused.link.stops == 0 && refused.link.activeTask && refused.fast.moving()) { "refused: the loop holds on, nothing is stopped: ${refused.link.order}" }
      val lost = Bench(); lost.looping()
      lost.link.failStart = RobotCodes.UNREACHABLE
      lost.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(lost.output("new").result.output.getString("code") == RobotCodes.UNREACHABLE) { "fixture: the newer command got no answer" }
      check(lost.link.stops == 1 && !lost.link.activeTask && !lost.fast.moving()) { "nobody knows what runs: the robot is stopped: ${lost.link.order}" }
    },
    // A newer command cancelled on the wire next to the loop: its own outcome decides.
    "loopWireCancel" to {
      for(accepted in listOf(false, true)) {
        val bench = Bench(); bench.looping()
        val sending = java.util.concurrent.CountDownLatch(1); val arrive = java.util.concurrent.CountDownLatch(1)
        bench.link.beforeStart = { bench.link.beforeStart = null; sending.countDown(); check(arrive.await(5, java.util.concurrent.TimeUnit.SECONDS)); if(!accepted) bench.link.failStart = RobotCodes.REJECTED }
        bench.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
        check(sending.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the newer command left the phone" }
        check(bench.fast.cancel("new") && bench.link.stops == 0) { "no stop while the loop is healthy and the command's outcome is open: ${bench.link.order}" }
        arrive.countDown()
        // Accepted, its cancelled call still looks at its task once; the gateway reports the stop.
        if(accepted) { bench.polled("t-2"); bench.answer("t-2") { bench.link.finished("t-2", "stopped") } }
        bench.ended("new")
        if(accepted) check(bench.link.stops == 1 && bench.link.order == listOf("play_motion:", "execute_motion:turn", "stop")) { "accepted: it took the robot with nobody waiting for it, so it is stopped: ${bench.link.order}" }
        else check(bench.link.stops == 0 && bench.link.activeTask && bench.fast.moving()) { "refused: the loop holds on: ${bench.link.order}" }
        check(bench.outputs.isEmpty()) { "a cancelled call is not answered" }
      }
    },
    // The user's stop ends the loop and latches; the model's stop ends it without the latch.
    "loopStops" to {
      val user = Bench(); user.looping()
      user.fast.stop("gui", latch = true)
      check(user.link.stops == 1 && !user.link.activeTask && user.fast.stoppedByUser && !user.fast.moving()) { "the user's stop ends the loop and latches: ${user.link.order}" }
      check(user.fast.status().state == "stopped") { "shown stopped: ${user.fast.status()}" }
      user.fast.toolCall(1L, "again", MossRobotProtocol.PLAY_MOTION, DANCE)
      check(user.output("again").result.output.getString("error") == MossRobotProtocol.STOPPED_BY_USER && user.link.started.size == 1) { "and nothing starts until the user speaks" }
      val model = Bench(); model.looping()
      model.fast.toolCall(1L, "halt", MossRobotProtocol.STOP, "{}")
      check(model.output("halt").result.output.getBoolean("ok") && model.link.stops == 1 && !model.fast.stoppedByUser && !model.fast.moving()) { "the model's stop ends the loop without the latch" }
      val voice = Bench(); voice.looping()
      voice.fast.heard("停", SystemClock.now, final = true)
      check(voice.link.stops == 1 && voice.fast.stoppedByUser) { "a stop word stops the loop before any heartbeat reported it: ${voice.link.order}" }
      val gone = Bench(); gone.looping()
      check(gone.fast.disconnected("connection_lost") && gone.link.stops == 1 && !gone.fast.moving()) { "a lost connection stops the loop and counts as cutting a motion off" }
    },
    // The provider cancels the id of the loop it already has the answer of: not a pending robot call, the loop goes on.
    "answeredIdCancel" to {
      val bench = Bench(); bench.looping()
      check(!bench.fast.cancel("old") && bench.link.stops == 0 && bench.link.activeTask && bench.fast.moving()) { "an answered call has nothing left to cancel: ${bench.link.order}" }
    },
    // The motion ends by itself at the gateway: the heartbeat tells, nothing is stopped, no tool call is answered again, and
    // the model is told how it ended, once, as a late result (R6-M1; the frames the driver sends are checked in [lateResult]).
    "endsByItself" to {
      val bench = Bench(); bench.pastItsWait()
      check(bench.fast.heartbeat() && bench.fast.moving() && bench.fast.busy(SystemClock.now + RobotFastPath.GRACE_MS + 1)) { "while the gateway runs it: moving, and no standby" }
      check(bench.lates.isEmpty()) { "nothing is told while it runs" }
      bench.gatewayIdle(outcome = "arrived")
      check(!bench.fast.moving() && bench.fast.status().state == "ready" && bench.link.stops == 0 && bench.outputs.isEmpty()) { "over once the heartbeat says so: ${bench.fast.status()}" }
      check(!bench.fast.busy(SystemClock.now + RobotFastPath.GRACE_MS + 1)) { "and standby is free again" }
      val arrived = bench.lates.poll() ?: error("the walk's arrival is told to the model")
      check(arrived.aloud && arrived.result.follow == MossRobotProtocol.Follow.Move && arrived.result.output.getString("outcome") == "arrived" &&
        arrived.result.output.getString("next") == MossRobotProtocol.NEXT_MOVE) { "with the real outcome and the same hint as a tool result: ${arrived.result.output}" }
      check(bench.fast.heartbeat() && bench.fast.heartbeat() && bench.lates.isEmpty()) { "once, however many heartbeats follow" }
      val fell = Bench(); fell.looping()
      fell.gatewayIdle("FALLEN", outcome = "fallen")
      check(!fell.fast.moving() && fell.fast.status().state == "fallen" && fell.link.stops == 0 && fell.outputs.isEmpty()) { "a fall of the loop shows in the robot state; no stop, no second answer: ${fell.fast.status()}" }
      val fall = fell.lates.poll() ?: error("the loop's fall is told to the model")
      check(fall.aloud && fall.result.follow == MossRobotProtocol.Follow.Recover && fall.result.output.getString("next") == MossRobotProtocol.NEXT_RECOVER && fell.lates.isEmpty()) { "as a fall to recover from, once: ${fall.result.output}" }
      // After its end a queued command cancelled behind it still stops nothing.
      val arrive = fell.lineHeld()
      fell.link.mode = "STAND"
      fell.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN)
      check(fell.fast.cancel("new") && fell.link.stops == 0) { "nothing runs and nothing was sent: no stop" }
      arrive.countDown(); fell.output("wave"); fell.ended("new")
    },
    // In the driver, before any heartbeat reported the loop: losing the picture stops it, and Live Talk does not go to standby under it.
    "sight" to {
      fun dancing(): Rig {
        val rig = driver(); rig.driver.say("跳个舞")
        rig.complete("s-loop", MossRobotProtocol.PLAY_MOTION, DANCE)
        check(rig.driver.outputFor("s-loop")!!.getBoolean("looping") && rig.link.stops == 0 && !rig.link.moving && !rig.link.activeTask) { "fixture: the loop is answered; no heartbeat has reported it" }
        return rig
      }
      val dark = dancing()
      dark.driver.live(LiveAudioCommand.SetVideo("none")); dark.driver.drain()
      check(dark.link.stops == 1) { "losing the picture stops the answered loop: ${dark.link.stops}" }
      val jam = dancing().also { it.frames = false }
      (jam.driver.get("socket") as WebSocket).queuedBytes = 200L * 1024; jam.frame(); SystemClock.now += MossBackpressure.VIDEO_PAUSE_MS + 1; jam.frame()
      check(jam.link.stops == 1) { "video paused by congestion stops the answered loop: ${jam.link.stops}" }
      val hot = dancing()
      tick(600_000); hot.driver.invoke("checkStandby", SystemClock.now)
      check(hot.driver.get("standbyState") == "active" && hot.link.stops == 0) { "no standby under the answered loop" }
      hot.driver.invoke("enterHot", "manual")
      check(hot.link.stops >= 1) { "hot standby stops it: ${hot.link.stops}" }
    })
  if(only != null) { (cases[only] ?: error("unknown r5m1 case $only"))(); println("PASS r5m1:$only"); return }
  for(case in cases.values) case()
  println("PASS answered while running (R5-M1): a loop or a task past its wait holds the robot; cancelling a command that was never sent stops nothing, and still sends a stop owed for a cancelled holder; " +
    "accepted replaces it, refused leaves it, a lost submit and every stop end it; its own end comes from the heartbeat and is told to the model once")
}

private const val LATE_MARK = "That motion has ended now"
/** The context notes this driver sent about a stop made at the robot. */
private fun MossLiveDriver.robotStopNotes() = sent().filter { it.optString("action") == "session.thinking.append" }.map { it.getString("content") }.filter { it == MossRobotProtocol.NOTE_STOPPED_AT_ROBOT }
/** The fast path's latch, as a robot command would meet it now. */
private fun MossLiveDriver.latched() = fast().stoppedByUser
/** The late results this driver sent to the model as trusted context, parsed. */
private fun MossLiveDriver.lateResults(): List<JSONObject> = sent().filter { it.optString("action") == "session.thinking.append" }.map { it.getString("content") }
  .filter { LATE_MARK in it }.map { JSONObject(it.substringAfter("): ")) }
/** The commentary turns this driver asked for about a late result. */
private fun MossLiveDriver.lateCues() = commentaries().filter { "that was still running has ended" in it }
/** Every frame this driver sent that makes the model take a turn. */
private fun MossLiveDriver.turnsAsked() = sent().count { it.optString("action") == "response.create" || it.optString("action") == "session.commentary.append" }
private val STILL_RUNNING = { task: String -> RobotReply("", JSONObject().put("ok", true).put("task", JSONObject().put("task_id", task).put("status", "running"))) }
private const val WALK = """{"intent":"drive","distance_cm":100}"""
private fun Rig.beat() { check(driver.fast().heartbeat()) { "fixture: the heartbeat runs" }; driver.drain() }
/**
 * A call answered while its motion runs on, its answer confirmed by the provider, the motion seen running by a heartbeat.
 * [loop]: a looping routine (answered when it starts); else [tool] outlasted the wait for it (answered "still executing").
 */
private fun Rig.answeredRunning(id: String, loop: Boolean, tool: String = MossRobotProtocol.EXECUTE_MOTION, args: String = WALK) {
  driver.say("开始吧")
  if(loop) complete(id, MossRobotProtocol.PLAY_MOTION, DANCE) else { link.poll = STILL_RUNNING; complete(id, tool, args); link.poll = null }
  check(driver.outputFor(id)!!.let { if(loop) it.getBoolean("looping") else it.getString("status") == "running" } && driver.outputs(id) == 1 && driver.responseCreates(id) == 1) {
    "fixture: the call is answered while its motion runs on: ${driver.outputFor(id)}" }
  link.activeTask = true; link.moving = true
  beat()
  check(driver.fast().moving() && driver.lateResults().isEmpty() && driver.commentaries().isEmpty() && link.stops == 0) { "fixture: the motion runs and nothing is told meanwhile" }
}
/** The gateway's task ended as [outcome]; the next heartbeat finds nothing running. [record] off: the gateway no longer has the task. */
private fun Rig.over(outcome: String, record: Boolean = true) {
  link.activeTask = false; link.moving = false; link.outcome = outcome
  if(outcome == "fallen") link.mode = "FALLEN"
  if(!record) link.poll = { RobotReply(RobotCodes.REJECTED, error = "unknown_task") }
}
/**
 * The motion is over and its record cannot be had: the gateway no longer has the task ([gone]) or cannot be asked. [advanced]: it was
 * stopped at the robot, so the gateway's stop counter moved on without a stop from the phone. [lying]: MOZI is on the floor.
 */
private fun Rig.noRecord(lying: Boolean, advanced: Boolean, gone: Boolean) {
  link.activeTask = false; link.moving = false
  if(lying) link.mode = "FALLEN"
  if(advanced) link.epoch++
  link.poll = { if(gone) RobotReply(RobotCodes.REJECTED, error = "unknown_task") else RobotReply(RobotCodes.UNREACHABLE, error = "SocketTimeoutException") }
}
private const val EXECUTE = MossRobotProtocol.EXECUTE_MOTION
private const val RECOVER = MossRobotProtocol.RECOVER
private fun Rig.reconnect() {
  driver.invoke("dropConnection")
  driver.set("socket", WebSocket()); driver.set("connectionGeneration", (driver.get("generation") as AtomicLong).get())
  driver.invoke("ready"); driver.drain()
}
/** Nothing about the old motion reached the model, now or [after] a long silence. */
private fun Rig.untold(why: String, after: Long = 60_000L) {
  check(driver.lateResults().isEmpty() && driver.lateCues().isEmpty()) { "$why: no late result is sent: ${driver.lateResults()} ${driver.commentaries()}" }
  val turns = driver.turnsAsked()
  tick(after); turn(); turn()
  check(driver.turnsAsked() == turns && driver.lateResults().isEmpty()) { "$why: and no turn or reminder follows: ${driver.commentaries()}" }
}

/**
 * CON579-R6-M1: a motion that outlived its call (a looping routine, a task past its wait) ends by
 * itself, and the model hears how. Through [MossLiveDriver] and the fake socket, so the frames are
 * what is checked: the whole result as `session.thinking.append`, one `session.commentary.append`
 * turn when it needs acting on, and the stall reminder after it, at most twice. Nothing is sent after
 * a stop, a replacement, a lost connection or with robot mode off, and nothing twice. [only] runs one
 * case by name.
 */
private fun lateResult(only: String? = null) {
  val recoverAt = RobotStallGuard.RECOVER_SILENCE_MS + 1; val moveAt = RobotStallGuard.MOVE_SILENCE_MS + 1
  /** The late result of [id] reached the model once: context, then one turn; no tool answer and no response.create beyond the call's own. */
  fun Rig.told(id: String, outcome: String, next: String): JSONObject {
    val results = driver.lateResults()
    check(results.size == 1 && results[0].getString("outcome") == outcome && results[0].getString("next") == next && results[0].getBoolean("motion_finished")) { "the model gets the real outcome once: $results" }
    check(driver.lateCues().size == 1 && driver.lateCues()[0].let { "($outcome)" in it && it.endsWith(next) && it.startsWith("Robot control note, not said by the user") }) {
      "and one turn that says what to do: ${driver.commentaries()}" }
    check(driver.outputs(id) == 1 && driver.responseCreates(id) == 1) { "the call itself is not answered again" }
    val frames = driver.sent().map { it.optString("action") }
    check(frames.lastIndexOf("session.thinking.append") < frames.indexOf("session.commentary.append")) { "the context goes in before the turn: $frames" }
    return results[0]
  }
  /** The silent model is reminded [text] after [delay], at most twice. */
  fun Rig.reminded(text: String, delay: Long) {
    val before = driver.commentaries().size
    turn(); check(driver.commentaries().size == before) { "no reminder right after the result" }
    tick(delay); turn()
    check(driver.commentaries().size == before + 1 && driver.commentaries().last() == text) { "the silent model is reminded: ${driver.commentaries()}" }
    tick(delay); turn(); tick(delay); turn(); tick(60_000); turn()
    check(driver.commentaries().size == before + 2 && driver.commentaries().last() == text) { "twice at most: ${driver.commentaries()}" }
  }
  val cases = linkedMapOf<String, () -> Unit>(
    // The control: a task that ends inside its call. One tool result, response.create, the reminder; no late result.
    "ordinary" to {
      for(outcome in listOf("arrived", "fallen")) {
        val rig = driver(); rig.driver.say("往前走"); rig.link.outcome = outcome
        rig.complete("o-1", MossRobotProtocol.EXECUTE_MOTION, WALK)
        val fell = outcome == "fallen"
        check(rig.driver.outputFor("o-1")!!.let { it.getString("outcome") == outcome && it.getString("next") == if(fell) MossRobotProtocol.NEXT_RECOVER else MossRobotProtocol.NEXT_MOVE } &&
          rig.driver.responseCreates("o-1") == 1) { "$outcome: the tool result carries it: ${rig.driver.outputFor("o-1")}" }
        rig.beat(); rig.beat(); rig.beat()
        check(rig.driver.lateResults().isEmpty() && rig.driver.commentaries().isEmpty() && rig.driver.outputs("o-1") == 1) { "$outcome: one result, nothing after it" }
        rig.reminded(if(fell) MossRobotProtocol.NUDGE_RECOVER else MossRobotProtocol.NUDGE_MOVE, if(fell) recoverAt else moveAt)
      }
    },
    // A walk past its wait arrives: the model is told, looks, and is reminded to go on.
    "detachedArrived" to {
      val rig = driver(); rig.answeredRunning("d-1", loop = false)
      rig.over("arrived"); rig.beat()
      val result = rig.told("d-1", "arrived", MossRobotProtocol.NEXT_MOVE)
      check(result.getBoolean("ok") && result.getString("tool") == MossRobotProtocol.EXECUTE_MOTION && result.getInt("steps_completed") == 1 && !result.has("outcome_source")) { "the gateway's own record: $result" }
      check(result.getJSONObject("state").let { it.getString("mozi_mode") == "STAND" && !it.has("stop_epoch") && !it.has("cmd_seq") && !it.has("active_task") }) { "with the state fields of a tool result and nothing else: $result" }
      check(!rig.driver.fast().moving() && robots().last().state == "ready" && rig.link.stops == 0) { "and Live Talk shows it ready" }
      rig.reminded(MossRobotProtocol.NUDGE_MOVE, moveAt)
    },
    // A loop or a walk past its wait falls: the model is told to recover, is reminded, and the recovery it then calls runs.
    "detachedFell" to {
      for(loop in listOf(true, false)) {
        val rig = driver(); rig.answeredRunning("f-1", loop)
        rig.over("fallen"); rig.beat()
        val result = rig.told("f-1", "fallen", MossRobotProtocol.NEXT_RECOVER)
        check(!result.getBoolean("ok") && result.getString("code") == RobotCodes.NOT_READY && result.getJSONObject("state").getString("mozi_mode") == "FALLEN") { "loop=$loop: a fall: $result" }
        check(robots().last().state == "fallen") { "loop=$loop: shown fallen" }
        rig.reminded(MossRobotProtocol.NUDGE_RECOVER, recoverAt)
        rig.link.outcome = "arrived"
        rig.complete("f-2", MossRobotProtocol.RECOVER)
        check(rig.driver.outputFor("f-2")!!.getString("outcome") == "recovered" && rig.link.started.last().first == "recover") { "loop=$loop: the recovery runs: ${rig.driver.outputFor("f-2")}" }
      }
    },
    // Ended in a way that asks for no retry: a stop at the robot (the watchdog), a walk that timed out lying down. One turn to tell the user, no reminder.
    "detachedOver" to {
      val watchdog = driver(); watchdog.answeredRunning("w-1", loop = true)
      watchdog.over("watchdog_stopped"); watchdog.beat()
      check(watchdog.told("w-1", "watchdog_stopped", MossRobotProtocol.NEXT_STOPPED).getString("code") == RobotCodes.STOPPED) { "stopped at the robot" }
      val turns = watchdog.driver.turnsAsked(); tick(60_000); watchdog.turn()
      check(watchdog.driver.turnsAsked() == turns) { "a stop is reported, never retried: no reminder" }
      val timeout = driver(); timeout.answeredRunning("w-2", loop = false)
      timeout.over("timeout"); timeout.link.mode = "FALLEN"; timeout.beat()
      val failed = timeout.driver.lateResults().single()
      check(failed.getString("outcome") == "timeout" && failed.getString("next").let { "did not complete" in it && it.endsWith(MossRobotProtocol.NEXT_LYING) } && timeout.driver.lateCues().size == 1) { "a failed walk is told, without a recover order: $failed" }
      val after = timeout.driver.turnsAsked(); tick(60_000); timeout.turn()
      check(timeout.driver.turnsAsked() == after) { "and not retried" }
    },
    // A routine past its wait that just finishes: silent context, no turn, no reminder.
    "detachedFinished" to {
      val rig = driver(); rig.answeredRunning("q-1", loop = false, tool = MossRobotProtocol.PLAY_MOTION, args = """{"motion_name":"hiphop_dance"}""")
      val turns = rig.driver.turnsAsked()
      rig.over("arrived"); rig.beat()
      val result = rig.driver.lateResults().single()
      check(result.getString("outcome") == "finished" && result.getBoolean("ok") && "Tell the user" !in result.getString("next")) { "the routine's normal end is context only: $result" }
      tick(60_000); rig.turn()
      check(rig.driver.turnsAsked() == turns && rig.driver.lateCues().isEmpty()) { "no turn is asked for a routine that just ended" }
    },
    // Any number of heartbeats, and a record that only the third heartbeat can read: one late result.
    "once" to {
      val rig = driver(); rig.answeredRunning("r-1", loop = false)
      rig.over("arrived")
      repeat(5) { rig.beat() }
      rig.told("r-1", "arrived", MossRobotProtocol.NEXT_MOVE)
      val slow = driver(); slow.answeredRunning("r-2", loop = true)
      slow.over("fallen"); slow.link.poll = { RobotReply(RobotCodes.UNREACHABLE, error = "SocketTimeoutException") }
      slow.beat(); slow.beat()
      check(slow.driver.lateResults().isEmpty() && slow.driver.fast().moving()) { "the record could not be read yet: nothing is guessed" }
      slow.link.poll = null; slow.beat(); slow.beat(); slow.beat()
      check(!slow.told("r-2", "fallen", MossRobotProtocol.NEXT_RECOVER).has("outcome_source")) { "then the record is read, and told once" }
    },
    // CON579-R7-M1. The gateway no longer has the record, or it cannot be read three times in a row: why the motion ended is not known.
    // MOZI lies on the floor after a fall and after a stop alike, so its posture decides nothing: the model is told what is seen and
    // waits for the user. No recover or next-segment order, no reminder.
    "stateOnly" to {
      for(lying in listOf(true, false)) for(gone in listOf(true, false)) for(loop in listOf(true, false)) {
        val why = "lying=$lying record ${if(gone) "unknown_task" else "unreadable"} loop=$loop"
        val rig = driver(); rig.answeredRunning("s-1", loop)
        val accepted = rig.link.epoch
        rig.noRecord(lying, advanced = false, gone)
        if(!gone) { repeat(RobotFastPath.RECORD_TRIES - 1) { rig.beat() }; check(rig.driver.lateResults().isEmpty() && rig.driver.fast().moving()) { "$why: nothing is guessed while the record may still be read" } }
        rig.beat()
        val result = rig.driver.lateResults().single(); val next = result.getString("next")
        check(result.getString("outcome_source") == "robot_state" && !result.getBoolean("ok") && result.getBoolean("motion_finished") &&
          result.getJSONObject("state").getString("mozi_mode") == if(lying) "FALLEN" else "STAND") { "$why: what is observed, marked as such: $result" }
        check(result.getString("outcome") == "unknown" && !result.has("code") && next.startsWith(MossRobotProtocol.NEXT_LATE_UNKNOWN) && (MossRobotProtocol.NEXT_LYING in next) == lying) {
          "$why: how it ended is unknown, and said so: $result" }
        check(rig.link.epoch == accepted && rig.driver.robotStopNotes().isEmpty() && !rig.driver.latched()) { "$why: fixture: the stop counter did not move, so nothing says it was stopped at the robot" }
        // A routine that is just no longer running, MOZI on its feet: context only. Everything else the user should hear of.
        val silent = loop && !lying
        val cues = rig.driver.lateCues()
        check(cues.size == if(silent) 0 else 1) { "$why: ${if(silent) "context only" else "one turn to tell the user"}: ${rig.driver.commentaries()}" }
        check(cues.all { it.endsWith(next) && it.startsWith("Robot control note, not said by the user: the ${result.getString("tool")} that was still running has ended (${result.getString("outcome")}). ") }) {
          "$why: the turn says what was observed and repeats the hint: $cues" }
        check("right now" !in next && " now" !in next && "next segment" !in next && EXECUTE !in next && (RECOVER !in next || lying && "call $RECOVER only when the user asks" in next)) {
          "$why: nothing asks the model to move MOZI: $next" }
        check(silent || "Tell the user" in next || "say so" in next) { "$why: the model may tell the user what it sees: $next" }
        // And nothing follows: the stall guard is not armed, so no reminder ever comes.
        val turns = rig.driver.turnsAsked(); val commentaries = rig.driver.commentaries().size
        rig.turn(); tick(RobotStallGuard.RECOVER_SILENCE_MS + 1); rig.turn(); tick(RobotStallGuard.MOVE_SILENCE_MS + 1); rig.turn(); tick(60_000); rig.turn(); rig.beat(); rig.beat()
        check(rig.driver.turnsAsked() == turns && rig.driver.commentaries().size == commentaries && rig.driver.lateResults().size == 1) { "$why: no reminder and no second result: ${rig.driver.commentaries()}" }
        check(rig.link.started.size == 1 && rig.link.stops == 0 && !rig.driver.fast().moving()) { "$why: nothing was started or stopped by the phone" }
      }
    },
    // The motion was stopped at the robot (its stop button, the watchdog, another client): the gateway's stop counter moved on without a
    // stop from the phone. The first answer that shows it ends the call, whatever the record would say and whether or not it can be
    // read: the model is told once that MOZI was stopped there, gets one turn to tell the user, and every robot command waits for the user.
    "stoppedAtRobot" to {
      for(record in listOf("stopped", "watchdog_stopped", "arrived", "fallen", "gone", "unreadable")) for(lying in listOf(true, false)) for(loop in listOf(true, false)) {
        if((record == "fallen") != lying && record in setOf("arrived", "fallen")) continue
        val why = "record=$record lying=$lying loop=$loop"
        val rig = driver(); rig.answeredRunning("k-1", loop)
        val accepted = rig.link.epoch; val tool = if(loop) MossRobotProtocol.PLAY_MOTION else EXECUTE
        if(record == "gone" || record == "unreadable") rig.noRecord(lying, advanced = true, gone = record == "gone")
        else { rig.over(record); if(lying) rig.link.mode = "FALLEN"; rig.link.epoch++ }
        rig.beat()
        val result = rig.driver.lateResults().single(); val next = result.getString("next")
        check(result.getString("code") == RobotCodes.STOPPED && result.getString("error") == MossRobotProtocol.STOPPED_AT_ROBOT && !result.getBoolean("ok") && result.getBoolean("motion_finished") &&
          result.getString("tool") == tool && !result.has("outcome") && !result.has("outcome_source")) { "$why: stopped at the robot, with no outcome made up: $result" }
        check(next == MossRobotProtocol.NEXT_STOPPED_AT_ROBOT + (if(lying) MossRobotProtocol.NEXT_LYING else "") && result.getJSONObject("state").let { it.getBoolean("fallen") == lying && !it.has("stop_epoch") }) {
          "$why: the model tells the user and waits, with MOZI's posture: $result" }
        check(rig.driver.lateCues().single().let { "(${RobotCodes.STOPPED})" in it && it.endsWith(next) }) { "$why: one turn to tell the user: ${rig.driver.commentaries()}" }
        check(rig.driver.robotStopNotes().size == 1 && rig.driver.latched()) { "$why: one context note, and robot commands wait for the user" }
        check(rig.link.epoch == accepted + 1 && rig.link.stops == 0 && !rig.driver.fast().moving() && robots().last().state == if(lying) "fallen" else "stopped") { "$why: the phone sent no stop of its own, and Live Talk shows it stopped" }
        val turns = rig.driver.turnsAsked(); val reads = rig.driver.lateResults().size
        rig.turn(); tick(RobotStallGuard.RECOVER_SILENCE_MS + 1); rig.turn(); tick(RobotStallGuard.MOVE_SILENCE_MS + 1); rig.turn(); rig.beat(); rig.beat(); tick(60_000); rig.turn(); rig.turn()
        check(rig.driver.turnsAsked() == turns && rig.driver.lateResults().size == reads && rig.driver.robotStopNotes().size == 1 && rig.link.stops == 0 && rig.link.started.size == 1) {
          "$why: told once, never followed or reminded, whatever is read later: ${rig.driver.commentaries()}" }
      }
    },
    // A record that is not this motion's is not taken for it: still running, of another kind (a restarted gateway numbers its
    // tasks from one again), or from a gateway whose stop counter fell behind the one the motion was accepted under.
    "foreignRecord" to {
      for(how in listOf("running", "kind", "restarted")) {
        val rig = driver(); rig.answeredRunning("g-1", loop = false)
        rig.over("arrived")
        when(how) {
          "running" -> rig.link.poll = STILL_RUNNING
          "kind" -> rig.link.poll = { task -> rig.link.finished(task, "arrived", kind = "play_motion") }
          else -> rig.link.epoch = 1L
        }
        repeat(RobotFastPath.RECORD_TRIES) { rig.beat() }
        val result = rig.driver.lateResults().single()
        check(result.getString("outcome") == "unknown" && result.getString("outcome_source") == "robot_state" && result.getString("next").startsWith(MossRobotProtocol.NEXT_LATE_UNKNOWN)) {
          "$how: another task's record says nothing about this motion: $result" }
        val turns = rig.driver.turnsAsked(); tick(60_000); rig.turn(); rig.turn()
        check(rig.driver.lateCues().size == 1 && rig.driver.turnsAsked() == turns) { "$how: told once, never followed" }
      }
    },
    // The user's stop: before the end is seen, while its record is being read, and after the late result was queued for the worker.
    "userStop" to {
      val before = driver(); before.answeredRunning("u-1", loop = true)
      before.driver.live(LiveAudioCommand.RobotStop("gui")); before.driver.drain()
      before.over("fallen"); before.beat(); before.beat()
      check(before.link.stops == 1 && before.driver.notes().count { "the user stopped MOZI" in it } == 1) { "fixture: stopped by the user" }
      before.untold("stopped before its end")
      val during = driver(); during.answeredRunning("u-2", loop = false)
      during.over("fallen"); during.link.poll = { task -> during.link.poll = null; during.driver.live(LiveAudioCommand.RobotStop("gui")); during.link.finished(task, "fallen") }
      during.beat(); during.beat()
      check(during.link.stops == 1) { "fixture: the stop landed while the record was read" }
      during.untold("stopped while the record was read")
      val queued = driver(); queued.answeredRunning("u-3", loop = false)
      queued.over("arrived"); check(queued.driver.fast().heartbeat())
      queued.driver.live(LiveAudioCommand.RobotStop("gui")); queued.driver.drain(); queued.beat()
      queued.untold("stopped while the late result waited for the worker")
      queued.driver.call("u-4", MossRobotProtocol.RECOVER); queued.runner.run(); queued.driver.drain()
      check(queued.driver.outputFor("u-4")!!.getString("error") == MossRobotProtocol.STOPPED_BY_USER) { "and robot commands stay refused until the user speaks" }
      // The context went in while the model was speaking; the user stops MOZI before the turn for it was given.
      val waiting = driver(); waiting.answeredRunning("u-5", loop = true)
      waiting.driver.event(MossWireProtocol.Event.AudioStarted("run-talk", "t"))
      waiting.over("fallen"); waiting.beat()
      check(waiting.driver.lateResults().size == 1 && waiting.driver.lateCues().isEmpty()) { "fixture: the turn waits for the model to finish speaking" }
      waiting.driver.live(LiveAudioCommand.RobotStop("gui")); waiting.driver.drain()
      waiting.driver.event(MossWireProtocol.Event.ResponseEnded("run-talk", "t", "completed")); waiting.driver.io().outputs.clear()
      val turns = waiting.driver.turnsAsked(); tick(60_000); waiting.turn(); waiting.turn()
      check(waiting.driver.lateCues().isEmpty() && waiting.driver.turnsAsked() == turns) { "after the user's stop the waiting turn is never given: ${waiting.driver.commentaries()}" }
    },
    // The model's own robot_stop, the same three moments.
    "modelStop" to {
      val before = driver(); before.answeredRunning("m-1", loop = true)
      before.driver.call("m-stop", MossRobotProtocol.STOP); before.driver.drain()
      before.driver.event(MossWireProtocol.Event.ItemCreated("m-stop")); before.driver.drain()
      before.over("fallen"); before.beat(); before.beat()
      check(before.link.stops == 1 && before.driver.outputFor("m-stop")!!.getBoolean("ok")) { "fixture: stopped by the model" }
      before.untold("stopped by robot_stop before its end")
      val during = driver(); during.answeredRunning("m-2", loop = false)
      during.over("fallen"); during.link.poll = { task -> during.link.poll = null; during.driver.call("m-stop", MossRobotProtocol.STOP); during.link.finished(task, "fallen") }
      during.beat(); during.beat()
      during.untold("robot_stop while the record was read")
      val queued = driver(); queued.answeredRunning("m-3", loop = false)
      queued.over("arrived"); check(queued.driver.fast().heartbeat())
      queued.driver.call("m-stop", MossRobotProtocol.STOP); queued.driver.drain(); queued.beat()
      queued.untold("robot_stop while the late result waited for the worker")
    },
    // A newer command the gateway accepted has the robot: the old motion's end is nobody's business, also when its report was on the way.
    "replaced" to {
      for(queued in listOf(false, true)) {
        val rig = driver(); rig.answeredRunning("p-1", loop = false)
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        var thread: Thread? = null
        fun replace() {
          rig.driver.call("p-2", MossRobotProtocol.EXECUTE_MOTION, TURN)
          thread = Thread(rig.runner.tasks.removeFirst()).apply { isDaemon = true; start() }
          check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the newer command was accepted and is followed" }
        }
        rig.over("arrived")
        rig.link.poll = { task -> when {
          task == "t-2" -> { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); null }
          // The newer command is accepted while the old task's record is being read.
          !queued && thread == null -> { replace(); rig.link.finished(task, "arrived") }
          else -> rig.link.finished(task, "arrived")
        } }
        check(rig.driver.fast().heartbeat())
        // Or: after the old motion's late result was queued for the worker.
        if(queued) replace()
        rig.driver.drain()
        check(rig.driver.lateResults().isEmpty() && rig.driver.lateCues().isEmpty() && rig.link.stops == 0 && rig.driver.fast().moving()) {
          "queued=$queued: the replaced motion's end is not told, and the new task runs: ${rig.driver.lateResults()}" }
        release.countDown(); thread!!.join(5_000); check(!thread!!.isAlive) { "the newer task's thread ended" }
        rig.driver.drain(); rig.driver.event(MossWireProtocol.Event.ItemCreated("p-2")); rig.driver.drain()
        check(rig.driver.outputFor("p-2")!!.getString("outcome") == "arrived" && rig.driver.responseCreates("p-2") == 1) { "queued=$queued: the new task's own result is the one the model acts on" }
        rig.link.poll = null; rig.beat(); rig.beat()
        check(rig.driver.lateResults().isEmpty() && rig.driver.lateCues().isEmpty()) { "queued=$queued: and nothing about the old one follows" }
      }
    },
    // A newer command the gateway refused changes nothing: the old motion is still the robot's, and its end is told.
    "refusedReplacement" to {
      val rig = driver(); rig.answeredRunning("x-1", loop = true)
      rig.link.failStart = RobotCodes.REJECTED
      rig.complete("x-2", MossRobotProtocol.PLAY_MOTION, ROUTINE)
      check(rig.driver.outputFor("x-2")!!.getString("code") == RobotCodes.REJECTED && rig.link.stops == 0 && rig.driver.fast().moving()) { "fixture: refused, the loop holds on" }
      rig.beat(); check(rig.driver.lateResults().isEmpty()) { "nothing is told while the loop runs" }
      rig.over("fallen"); rig.beat()
      rig.told("x-1", "fallen", MossRobotProtocol.NEXT_RECOVER)
      rig.reminded(MossRobotProtocol.NUDGE_RECOVER, recoverAt)
    },
    // A newer command cancelled on the wire: refused, the old motion holds on and its end is told; accepted, the robot is stopped and nothing is told.
    "wireCancel" to {
      for(accepted in listOf(false, true)) {
        val rig = driver(); rig.answeredRunning("c-1", loop = true)
        rig.link.beforeStart = { rig.link.beforeStart = null; rig.driver.event(MossWireProtocol.Event.ToolCancelRequested("c-2", "task", 1, "cancelled")); if(!accepted) rig.link.failStart = RobotCodes.REJECTED }
        rig.driver.call("c-2", MossRobotProtocol.EXECUTE_MOTION, TURN); rig.runner.run(); rig.driver.drain()
        check(rig.driver.outputs("c-2") == 0 && rig.link.stops == if(accepted) 1 else 0) { "fixture: accepted=$accepted, cancelled on the wire: ${rig.link.order}" }
        rig.over("fallen"); rig.beat(); rig.beat()
        if(accepted) rig.untold("the cancelled command took the robot and was stopped")
        else { rig.told("c-1", "fallen", MossRobotProtocol.NEXT_RECOVER); rig.reminded(MossRobotProtocol.NUDGE_RECOVER, recoverAt) }
      }
    },
    // The connection is lost: the robot is stopped, and the next connection hears of the drop, never of the old motion's end.
    "connectionLoss" to {
      val before = driver(); before.answeredRunning("l-1", loop = true)
      before.reconnect()
      before.over("fallen"); before.beat(); before.beat()
      check(before.link.stops >= 1 && before.driver.notes().count { "the connection dropped" in it } == 1) { "fixture: stopped, and the new connection is told the link dropped" }
      before.untold("the connection was lost before its end")
      val queued = driver(); queued.answeredRunning("l-2", loop = false)
      queued.over("arrived"); check(queued.driver.fast().heartbeat())
      queued.reconnect(); queued.beat()
      queued.untold("the connection was lost while the late result waited for the worker")
      val muted = driver(); muted.answeredRunning("l-3", loop = true)
      val socket = muted.driver.get("socket") as WebSocket
      muted.driver.live(LiveAudioCommand.Mute(true)); muted.driver.drain()
      val frames = socket.messages.size
      muted.over("fallen"); muted.driver.fast().heartbeat(); muted.driver.drain()
      check(muted.link.stops >= 1 && socket.messages.size == frames) { "mute stops the robot, and nothing about the old motion is sent" }
    },
    // The turn waits while somebody speaks; the user's new words or the model's own robot command make it unnecessary.
    "quietMoment" to {
      val rig = driver(); rig.answeredRunning("t-1", loop = true)
      rig.driver.event(MossWireProtocol.Event.AudioStarted("run-talk", "t"))
      rig.over("fallen"); rig.beat(); rig.turn()
      check(rig.driver.lateResults().size == 1 && rig.driver.lateCues().isEmpty()) { "while the model speaks the context goes in and the turn waits: ${rig.driver.commentaries()}" }
      rig.driver.event(MossWireProtocol.Event.OutputTranscript("run-talk", "t", "它跳得真不错。", true)); rig.driver.event(MossWireProtocol.Event.ResponseEnded("run-talk", "t", "completed")); rig.driver.io().outputs.clear()
      rig.turn()
      rig.told("t-1", "fallen", MossRobotProtocol.NEXT_RECOVER)
      val spoke = driver(); spoke.answeredRunning("t-2", loop = true)
      spoke.driver.event(MossWireProtocol.Event.AudioStarted("run-talk", "t"))
      spoke.over("fallen"); spoke.beat()
      spoke.driver.say("它怎么了"); spoke.driver.event(MossWireProtocol.Event.ResponseEnded("run-talk", "t", "completed")); spoke.driver.io().outputs.clear()
      tick(60_000); spoke.turn()
      check(spoke.driver.lateResults().size == 1 && spoke.driver.lateCues().isEmpty() && spoke.driver.commentaries().isEmpty()) { "the user spoke first: the model answers them with the result in its context, no extra turn" }
      val acted = driver(); acted.answeredRunning("t-3", loop = true)
      acted.over("fallen"); check(acted.driver.fast().heartbeat())
      acted.driver.call("t-4", MossRobotProtocol.RECOVER); acted.driver.drain()
      check(acted.driver.lateResults().size == 1 && acted.driver.lateCues().isEmpty()) { "the model already called a robot tool: context only" }
      acted.link.outcome = "arrived"; acted.runner.run(); acted.driver.drain()
      check(acted.driver.outputFor("t-4")!!.getString("outcome") == "recovered" && acted.driver.lateCues().isEmpty()) { "and its recovery runs" }
    },
    // The same decisions one layer down, on the fast path alone (no driver to drop a late result a second time): a stop or an
    // accepted command that lands while the task's record is being read means no late result is produced at all.
    "fastPath" to {
      for(latch in listOf(true, false)) {
        val stopped = Bench(); stopped.pastItsWait()
        stopped.link.activeTask = false; stopped.link.moving = false; stopped.link.mode = "FALLEN"
        stopped.answer("t-1") { stopped.fast.stop(if(latch) "gui" else "tool", latch); stopped.link.finished("t-1", "fallen") }
        check(stopped.fast.heartbeat() && stopped.link.stops == 1 && stopped.lates.isEmpty() && stopped.outputs.isEmpty()) { "latch=$latch: a stop while the record is read: nothing is produced" }
        stopped.fast.heartbeat(); stopped.fast.heartbeat()
        check(stopped.lates.isEmpty()) { "latch=$latch: nor by a later heartbeat" }
      }
      val replaced = Bench(); replaced.pastItsWait()
      replaced.link.activeTask = false; replaced.link.moving = false
      replaced.answer("t-1") { replaced.fast.toolCall(1L, "new", MossRobotProtocol.EXECUTE_MOTION, TURN); replaced.polled("t-2"); replaced.link.finished("t-1", "arrived") }
      check(replaced.fast.heartbeat() && replaced.lates.isEmpty() && replaced.link.stops == 0 && replaced.fast.moving()) { "a command accepted while the record is read: the old end is nobody's business" }
      replaced.answer("t-2") { replaced.link.finished("t-2", "arrived") }
      check(replaced.output("new").let { it.reply && it.result.output.getBoolean("ok") } && replaced.lates.isEmpty()) { "the new task is the one reported" }
      val gone = Bench(); gone.pastItsWait()
      gone.link.activeTask = false; gone.link.moving = false
      gone.answer("t-1") { gone.fast.disconnected("connection_lost"); gone.link.finished("t-1", "arrived") }
      check(!gone.fast.heartbeat() && gone.lates.isEmpty() && gone.link.stops == 1) { "the connection is lost while the record is read: the heartbeat ends, nothing is produced" }
      // The control: with nothing in between the same end is produced once.
      val plain = Bench(); plain.pastItsWait(); plain.gatewayIdle("FALLEN", outcome = "fallen")
      check(plain.lates.size == 1 && plain.lates.peek().let { it.aloud && it.stopGeneration == 0L && it.generation == 1L }) { "untouched, it is produced once, for its connection and stop generation" }
    },
    // Robot mode off: none of this exists.
    "off" to {
      val rig = driver(robot = false)
      rig.link.activeTask = false; tick(60_000)
      check(rig.driver.get("robot") == null && rig.runner.beat == null && rig.link.heartbeats == 0 && rig.driver.lateResults().isEmpty() && rig.driver.commentaries().isEmpty() && rig.driver.notes().isEmpty()) {
        "robot mode off: no heartbeat, no note, no turn" }
    })
  if(only != null) { (cases[only] ?: error("unknown r6m1 case $only"))(); println("PASS r6m1:$only"); return }
  for(case in cases.values) case()
  println("PASS late result (R6-M1): a loop or a task past its wait that arrives, falls, is stopped at the robot or fails is told to the model once (context, then one turn) and watched by the bounded reminder; " +
    "a routine that just finished is context only; without the task's record (R7-M1) only what is observed is said, lying or standing, and nothing is followed or reminded; " +
    "a stop at the robot seen in the stop counter ends it whatever its record says or whether it can be read: told once as ROBOT_STOPPED, one context note, robot commands wait for the user; another task's record is not adopted; nothing after a user stop, robot_stop, an accepted or stopped replacement, " +
    "a lost connection or mute; a refused replacement changes nothing; the turn waits for a quiet moment")
}

/**
 * A motion that ends inside its call, and the robot is stopped at the robot as or just after it ends (its stop button or
 * dashboard, the watchdog, another client): the gateway's stop counter is later than the one the motion was accepted under,
 * and the phone issued no stop. The answer that shows it ends the call through the stop fence ([RobotOwnership.witness]), so its
 * result does not send the model on. Every other moment such a stop can be seen at is in [stoppedAtRobotSeen] (R9-M1). Through [MossLiveDriver] for the frames and the reminder, and on the fast path's real task
 * threads ([Bench]) with the stop and a heartbeat racing the long-poll's answer. [only] runs one case by name.
 */
private fun stoppedAtRobotInCall(only: String? = null) {
  val recoverAt = RobotStallGuard.RECOVER_SILENCE_MS + 1; val moveAt = RobotStallGuard.MOVE_SILENCE_MS + 1
  fun lyingNote(outcome: String) = if(outcome == "fallen") MossRobotProtocol.NEXT_LYING else ""
  /** The call [id] was answered `ROBOT_STOPPED`: one result, one turn to tell the user, and then nothing: no reminder, nothing started, no stop from the phone. */
  fun Rig.stopped(id: String, why: String, lying: Boolean) {
    val out = driver.outputFor(id)!!
    check(out.getString("code") == RobotCodes.STOPPED && out.getString("error") == MossRobotProtocol.STOPPED_AT_ROBOT && !out.getBoolean("ok") && out.getBoolean("motion_finished") &&
      out.getString("next") == MossRobotProtocol.NEXT_STOPPED_AT_ROBOT + if(lying) MossRobotProtocol.NEXT_LYING else "") { "$why: ROBOT_STOPPED, not a next step: $out" }
    check(driver.robotStopNotes().size == 1 && driver.latched()) { "$why: one context note, and robot commands wait for the user" }
    check(!out.getJSONObject("state").has("stop_epoch") && out.getJSONObject("state").getBoolean("fallen") == lying) { "$why: with the robot's state: $out" }
    check(driver.outputs(id) == 1 && driver.responseCreates(id) == 1) { "$why: one result and one turn to tell the user" }
    val started = link.started.size; val stops = link.stops
    beat(); turn(); tick(recoverAt); turn(); tick(moveAt); turn(); beat(); tick(60_000); turn(); turn()
    check(driver.commentaries().isEmpty() && driver.lateResults().isEmpty() && driver.outputs(id) == 1) { "$why: no reminder and nothing after it: ${driver.commentaries()}" }
    check(link.started.size == started && link.stops == stops && stops == 0) { "$why: the phone started nothing more and issued no stop of its own" }
  }
  /** The silent model is reminded [text] after [delay]: the result armed the stall guard. */
  fun Rig.reminded(text: String, delay: Long, why: String) {
    turn(); check(driver.commentaries().isEmpty()) { "$why: no reminder right after the result" }
    tick(delay); turn()
    check(driver.commentaries() == listOf(text)) { "$why: the silent model is reminded: ${driver.commentaries()}" }
  }
  /** A task record of several plan steps, with the robot's state as it is when the record is fetched. */
  fun FakeLink.planned(task: String, outcome: String, done: Int) = finished(task, outcome).also {
    it.body.getJSONObject("task").put("steps_completed", done).put("steps_total", 3).put("plan_summary", "turn, drive, turn") }
  val cases = linkedMapOf<String, () -> Unit>(
    // The record is fetched after the stop: its state carries the later counter.
    "record" to {
      for(outcome in listOf("arrived", "fallen")) {
        val rig = driver(); rig.driver.say("往前走")
        rig.link.poll = { task -> rig.link.poll = null; if(outcome == "fallen") rig.link.mode = "FALLEN"; rig.link.epoch++; rig.link.finished(task, outcome) }
        rig.complete("n-1", EXECUTE, WALK)
        rig.stopped("n-1", "$outcome, the record fetched after the stop", lying = outcome == "fallen")
      }
    },
    // The record was fetched before the stop (its state still has the old counter); a heartbeat answered since brought the later one.
    "heartbeat" to {
      for(outcome in listOf("arrived", "fallen")) {
        val rig = driver(); rig.driver.say("往前走")
        rig.link.poll = { task ->
          rig.link.poll = null; if(outcome == "fallen") rig.link.mode = "FALLEN"
          val record = rig.link.finished(task, outcome)
          rig.link.epoch++; check(rig.driver.fast().heartbeat()) { "fixture: the heartbeat runs" }
          check(MossRobotProtocol.stopEpoch(record.state) == rig.link.epoch - 1) { "fixture: the record is from before the stop" }
          record
        }
        rig.complete("n-2", EXECUTE, WALK)
        rig.stopped("n-2", "$outcome, a heartbeat saw the stop", lying = outcome == "fallen")
      }
    },
    // The control: the counter did not move. The closed loop is what it was: the next segment, or robot_recover, and the reminder.
    "unchanged" to {
      for(outcome in listOf("arrived", "fallen")) {
        val rig = driver(); rig.driver.say("往前走"); rig.link.outcome = outcome
        rig.beat()
        rig.complete("n-3", EXECUTE, WALK)
        val fell = outcome == "fallen"; val out = rig.driver.outputFor("n-3")!!
        check(out.getString("outcome") == outcome && out.getBoolean("ok") == !fell && !out.has("error") && out.getBoolean("motion_finished") && out.optString("code") == (if(fell) RobotCodes.NOT_READY else "") &&
          out.getString("next") == if(fell) MossRobotProtocol.NEXT_RECOVER else MossRobotProtocol.NEXT_MOVE) { "$outcome with the counter unchanged is the gateway's result: $out" }
        check(rig.driver.outputs("n-3") == 1 && rig.driver.responseCreates("n-3") == 1 && rig.link.stops == 0) { "$outcome: one result, one turn" }
        rig.beat()
        rig.reminded(if(fell) MossRobotProtocol.NUDGE_RECOVER else MossRobotProtocol.NUDGE_MOVE, if(fell) recoverAt else moveAt, "$outcome, counter unchanged")
      }
    },
    // robot_recover advances the gateway's counter by starting, and its 202 carries the advanced one. That is not a stop: recovered keeps its
    // next step and the reminder, and the walk after it is accepted under the new counter and closes the loop as before.
    "recover" to {
      val rig = driver(); rig.driver.say("往前走"); rig.link.recoverBumps = true; rig.link.outcome = "fallen"
      val first = rig.link.epoch
      rig.complete("n-4", EXECUTE, WALK)
      check(rig.driver.outputFor("n-4")!!.getString("next") == MossRobotProtocol.NEXT_RECOVER) { "fixture: the walk fell: ${rig.driver.outputFor("n-4")}" }
      rig.link.outcome = "arrived"; rig.beat()
      rig.complete("n-5", RECOVER)
      val out = rig.driver.outputFor("n-5")!!
      check(rig.link.epoch == first + 1 && rig.link.started.last().let { it.first == "recover" && it.second.getLong("expected_stop_epoch") == first }) { "fixture: the recovery itself advanced the counter" }
      check(out.getBoolean("ok") && out.getString("outcome") == "recovered" && !out.has("code") && !out.has("error") && out.getString("next") == MossRobotProtocol.NEXT_RECOVERED) {
        "a recovery that succeeded is recovered, not a stop at the robot: $out" }
      rig.beat()
      rig.complete("n-6", EXECUTE, WALK)
      check(rig.link.started.last().second.getLong("expected_stop_epoch") == first + 1 && rig.driver.outputFor("n-6")!!.let { it.getBoolean("ok") && it.getString("next") == MossRobotProtocol.NEXT_MOVE }) {
        "the walk after it runs under the advanced counter and arrives: ${rig.driver.outputFor("n-6")}" }
      check(rig.link.stops == 0 && rig.driver.commentaries().isEmpty()) { "nothing was stopped" }
      rig.beat(); rig.reminded(MossRobotProtocol.NUDGE_MOVE, moveAt, "arrived after a recovery")
      // The reminder after the recovery itself, and a recovery that is stopped at the robot once MOZI stands: one more advance, and that one is a stop.
      val alone = driver(); alone.driver.say("站起来"); alone.link.recoverBumps = true; alone.link.mode = "FALLEN"
      alone.complete("n-7", RECOVER)
      check(alone.driver.outputFor("n-7")!!.getString("next") == MossRobotProtocol.NEXT_RECOVERED) { "recovered: ${alone.driver.outputFor("n-7")}" }
      alone.beat(); alone.reminded(MossRobotProtocol.NUDGE_MOVE, moveAt, "recovered")
      val then = driver(); then.driver.say("站起来"); then.link.recoverBumps = true; then.link.mode = "FALLEN"
      then.link.poll = { task -> then.link.poll = null; then.link.epoch++; then.link.finished(task, "recovered", kind = "recover").also { it.body.getJSONObject("task").put("ok", true) } }
      then.complete("n-8", RECOVER)
      then.stopped("n-8", "recovered, then stopped at the robot", lying = false)
    },
    // A plan of several steps. All of it done and nobody stopped MOZI: the steps and the next segment. Stopped at the robot, whether the
    // plan was done or was blocked part of the way: a stop.
    "plan" to {
      val whole = driver(); whole.driver.say("绕过去")
      whole.link.poll = { task -> whole.link.poll = null; whole.link.planned(task, "arrived", 3) }
      whole.complete("n-9", EXECUTE, """{"intent":"custom","instruction":"先右转30度，往前走50厘米，再左转30度"}""")
      val out = whole.driver.outputFor("n-9")!!
      check(out.getBoolean("ok") && out.getInt("steps_completed") == 3 && out.getInt("steps_total") == 3 && out.getString("plan_summary") == "turn, drive, turn" &&
        out.getString("next") == MossRobotProtocol.NEXT_MOVE) { "a finished plan: $out" }
      whole.beat(); whole.reminded(MossRobotProtocol.NUDGE_MOVE, moveAt, "a finished plan")
      for((outcome, done) in listOf("arrived" to 3, "blocked" to 1)) {
        val rig = driver(); rig.driver.say("绕过去")
        rig.link.poll = { task -> rig.link.poll = null; rig.link.epoch++; rig.link.planned(task, outcome, done) }
        rig.complete("n-10", EXECUTE, """{"intent":"custom","instruction":"先右转30度，往前走50厘米，再左转30度"}""")
        rig.stopped("n-10", "a plan that ended $outcome after $done of 3 steps", lying = false)
      }
    },
    // What asks for nothing anyway stays the gateway's own result, whatever the counter says.
    "terminal" to {
      for((tool, args, outcome) in listOf(Triple(EXECUTE, WALK, "superseded_by_stop"), Triple(EXECUTE, WALK, "watchdog_stopped"), Triple(EXECUTE, WALK, "timeout"),
        Triple(MossRobotProtocol.PLAY_MOTION, """{"motion_name":"hiphop_dance"}""", "finished"))) {
        val rig = driver(); rig.driver.say("开始吧")
        rig.link.poll = { task -> rig.link.poll = null; rig.link.epoch++; rig.link.finished(task, outcome).also { it.body.getJSONObject("task").put("ok", outcome == "finished") } }
        rig.complete("n-11", tool, args)
        val out = rig.driver.outputFor("n-11")!!
        check(out.getString("outcome") == outcome && !out.has("error") && out.optString("code") == MossRobotProtocol.outcomeCode(outcome) &&
          out.toString() == MossRobotProtocol.taskResult(tool, rig.link.finished("t-1", outcome).body.getJSONObject("task").put("ok", outcome == "finished")).output.toString()) { "$outcome is told as recorded: $out" }
        tick(60_000); rig.turn(); rig.turn()
        check(rig.driver.commentaries().isEmpty()) { "$outcome: and nothing is reminded" }
        check(rig.driver.robotStopNotes().size == 1 && rig.driver.latched() && rig.link.stops == 0) { "$outcome: the later counter in its record is still a stop at the robot: one note, robot commands wait for the user" }
      }
    },
    // The phone's own stop advances the counter too. That is the stop fence's to answer, with the user's wording when the user made it.
    "ownStop" to {
      val rig = driver(); rig.driver.say("往前走")
      rig.link.poll = { task -> rig.link.poll = null; val record = rig.link.finished(task, "arrived"); rig.driver.live(LiveAudioCommand.RobotStop("gui")); record }
      rig.complete("n-12", EXECUTE, WALK)
      val out = rig.driver.outputFor("n-12")!!
      check(rig.link.stops == 1 && out.getString("code") == RobotCodes.STOPPED && out.getString("error") == MossRobotProtocol.STOPPED_BY_USER && out.getString("next") == MossRobotProtocol.NEXT_USER_STOPPED) {
        "the user's stop is told as the user's: $out" }
      rig.beat(); rig.beat()
      check(rig.driver.robotStopNotes().isEmpty() && rig.driver.notes().count { "the user stopped MOZI" in it } == 1) { "and the counter it advanced is not taken for a stop at the robot" }
    },
    // The fast path on its own task threads. The stop at the robot lands while the long-poll is out; its answer comes back on the task's thread.
    "threads" to {
      for(outcome in listOf("arrived", "fallen")) for(evidence in listOf("record", "heartbeat", "none")) {
        val bench = Bench(); bench.fast.connected()
        val first = bench.link.epoch
        bench.fast.toolCall(1L, "w", EXECUTE, WALK); bench.polled("t-1")
        if(outcome == "fallen") bench.link.mode = "FALLEN"
        val before = bench.link.finished("t-1", outcome)
        when(evidence) {
          "record" -> { bench.link.epoch++; bench.answer("t-1") { bench.link.finished("t-1", outcome) } }
          // The beat runs on a thread of its own, as in production, and is taken in before the long-poll's answer (from before the stop) is.
          "heartbeat" -> {
            bench.link.epoch++
            Thread { check(bench.fast.heartbeat()) }.apply { isDaemon = true; start(); join(5_000) }
            bench.answer("t-1") { before }
          }
          else -> { Thread { check(bench.fast.heartbeat()) }.apply { isDaemon = true; start(); join(5_000) }; bench.answer("t-1") { before } }
        }
        val result = bench.output("w"); val out = result.result.output
        bench.fast.delivered(result, SystemClock.now)
        val silence = SystemClock.now + if(outcome == "fallen") recoverAt else moveAt
        if(evidence == "none") {
          check(out.getString("outcome") == outcome && !out.has("error") && result.result.follow == (if(outcome == "fallen") MossRobotProtocol.Follow.Recover else MossRobotProtocol.Follow.Move) &&
            out.getString("next") == if(outcome == "fallen") MossRobotProtocol.NEXT_RECOVER else MossRobotProtocol.NEXT_MOVE) { "threads $outcome, counter unchanged: the closed loop: $out" }
          check(bench.fast.nudge(silence, speaking = false) == if(outcome == "fallen") MossRobotProtocol.NUDGE_RECOVER else MossRobotProtocol.NUDGE_MOVE) { "threads $outcome, counter unchanged: the reminder is armed" }
        } else {
          check(result.reply && result.result.follow == MossRobotProtocol.Follow.None && out.getString("code") == RobotCodes.STOPPED && out.getString("error") == MossRobotProtocol.STOPPED_AT_ROBOT &&
            out.getString("next") == MossRobotProtocol.NEXT_STOPPED_AT_ROBOT + lyingNote(outcome)) { "threads $outcome, stop seen in the $evidence: ROBOT_STOPPED with a turn and no follow: $out" }
          check(bench.notes == listOf(MossRobotProtocol.NOTE_STOPPED_AT_ROBOT) && bench.fast.stoppedByUser) { "threads $outcome ($evidence): one context note, robot commands wait for the user" }
          check(bench.fast.nudge(silence, speaking = false) == null && bench.fast.nudge(silence + 60_000, speaking = false) == null) { "threads $outcome ($evidence): no reminder" }
        }
        check(bench.link.stops == 0 && bench.link.epoch == first + (if(evidence == "none") 0 else 1) && bench.link.started.size == 1 && bench.outputs.isEmpty()) { "threads $outcome ($evidence): the phone stopped and started nothing" }
      }
      // The walk fell and the model's robot_recover was accepted before the walk's own answer came back: the later counter in that
      // answer is the recovery's. The walk no longer speaks for the robot; its answer is the gateway's, quiet, and not a stop at the robot.
      val taken = Bench(); taken.fast.connected(); taken.link.recoverBumps = true
      taken.fast.toolCall(1L, "old", EXECUTE, WALK); taken.polled("t-1")
      taken.link.mode = "FALLEN"
      taken.fast.toolCall(1L, "up", RECOVER, "{}"); taken.polled("t-2")
      taken.answer("t-1") { taken.link.finished("t-1", "fallen", JSONObject().put("mozi_mode", "FALLEN").put("fallen", true).put("is_moving", false).put("stop_epoch", taken.link.epoch)) }
      val fell = taken.output("old")
      check(!fell.reply && fell.result.output.let { it.getString("outcome") == "fallen" && !it.has("error") } && taken.notes.isEmpty()) { "threads: a fall the model already answered with robot_recover: ${fell.result.output}" }
      taken.answer("t-2") { taken.link.finished("t-2", "recovered").also { it.body.getJSONObject("task").put("ok", true) } }
      check(taken.output("up").let { it.reply && it.result.follow == MossRobotProtocol.Follow.Move && it.result.output.getString("outcome") == "recovered" } && taken.link.stops == 0) { "threads: and the recovery ends as recovered" }
      // A recovery on its own thread: its own advance of the counter, then recovered with its follow and the reminder.
      val bench = Bench(); bench.fast.connected(); bench.link.mode = "FALLEN"; bench.link.recoverBumps = true
      val first = bench.link.epoch
      bench.fast.toolCall(1L, "r", RECOVER, "{}"); bench.polled("t-1")
      Thread { check(bench.fast.heartbeat()) }.apply { isDaemon = true; start(); join(5_000) }
      bench.answer("t-1") { bench.link.finished("t-1", "recovered").also { it.body.getJSONObject("task").put("ok", true) } }
      val stood = bench.output("r")
      check(bench.link.epoch == first + 1 && stood.result.follow == MossRobotProtocol.Follow.Move && stood.result.output.let { it.getBoolean("ok") && it.getString("next") == MossRobotProtocol.NEXT_RECOVERED }) {
        "threads: a recovery that advanced the counter itself is recovered: ${stood.result.output}" }
      check(bench.notes.isEmpty() && !bench.fast.stoppedByUser) { "threads: and is not taken for a stop at the robot" }
      bench.fast.delivered(stood, SystemClock.now)
      check(bench.fast.nudge(SystemClock.now + moveAt, speaking = false) == MossRobotProtocol.NUDGE_MOVE && bench.link.stops == 0) { "threads: and its reminder is armed" }
    })
  if(only != null) { (cases[only] ?: error("unknown r8m1 case $only"))(); println("PASS r8m1:$only"); return }
  for(case in cases.values) case()
  println("PASS stop at the robot inside a call (R8-M1): arrived, fallen, recovered or a plan, then a stop counter later than the one the motion was accepted under (in the task's record or in a heartbeat) " +
    "is ROBOT_STOPPED (stopped_at_robot) with one turn, one context note, no follow and no reminder, and robot commands wait for the user; the same counter leaves the closed loop as it was; a recovery's own advance is not a stop; " +
    "results that ask for nothing and the phone's own stop are told as before")
}

/**
 * CON579-R9-M1 (the review's R8-M1): the phone has received an answer that shows a stop made at the robot (the gateway's stop
 * counter is later than any this phone caused), and from that moment nothing may ask the model to go on, wherever the old
 * result is: being read, waiting out its settle pause, queued for the worker, sent, delivered with the reminder armed,
 * queued as a late result, or in the model's context with its turn still waiting. Seven moments, arrived and fallen each.
 * The stop goes through the stop fence ([RobotOwnership.witness]), so one rule covers them all; these cases pin each
 * moment down through [MossLiveDriver]'s real frames and on the fast path's own threads ([Bench]).
 *
 * The controls keep what must not change: no stop seen, the model's own `robot_recover` (its advance of the counter is
 * seen in a heartbeat before its own answer), a refused recovery, the phone's own stops, a newer command that took the
 * robot over, a command on the wire, the user's next instruction, the watchdog, a restarted gateway, robot mode off.
 * [only] runs one case by name.
 */
private fun stoppedAtRobotSeen(only: String? = null) {
  val recoverAt = RobotStallGuard.RECOVER_SILENCE_MS + 1; val moveAt = RobotStallGuard.MOVE_SILENCE_MS + 1
  val seconds = java.util.concurrent.TimeUnit.SECONDS
  /** Somebody stops MOZI at the robot: the gateway's counter advances, and nothing of the phone's did it. */
  fun FakeLink.stopAtRobot(watchdog: Boolean = false) { epoch++; moving = false; activeTask = false; if(watchdog) nav = "watchdog_stopped" }
  /** ...and the answer to the next heartbeat shows it to the phone. The driver's worker has handled nothing yet. */
  fun Rig.seen(watchdog: Boolean = false) { link.stopAtRobot(watchdog); check(driver.fast().heartbeat()) { "fixture: the heartbeat runs" } }
  fun stoppedAnswer(out: JSONObject, lying: Boolean) = out.optString("code") == RobotCodes.STOPPED && out.optString("error") == MossRobotProtocol.STOPPED_AT_ROBOT && !out.getBoolean("ok") &&
    out.getString("next") == MossRobotProtocol.NEXT_STOPPED_AT_ROBOT + (if(lying) MossRobotProtocol.NEXT_LYING else "")
  /**
   * After the stop was seen: one context note, robot commands wait for the user, and nothing ever asks the model to go on:
   * no turn, no reminder, no late result, no stop request and no command from the phone, and the model's own next try is refused.
   */
  fun Rig.quiet(why: String, lying: Boolean) {
    driver.drain()
    check(driver.robotStopNotes().size == 1 && driver.latched()) { "$why: one context note about the stop, and robot commands wait for the user: ${driver.notes()}" }
    val asked = driver.turnsAsked(); val started = link.started.size; val lates = driver.lateResults().size
    turn(); tick(recoverAt); turn(); tick(moveAt); turn(); beat(); tick(60_000); turn(); turn(); beat()
    check(driver.turnsAsked() == asked && driver.commentaries().none { it == MossRobotProtocol.NUDGE_MOVE || it == MossRobotProtocol.NUDGE_RECOVER }) { "$why: no turn and no reminder after it, ever: ${driver.commentaries()}" }
    check(driver.lateCues().none { "call $EXECUTE" in it || "right now" in it || "next segment" in it } && driver.lateResults().size == lates) { "$why: no waiting turn sends the model on: ${driver.lateCues()}" }
    check(link.stops == 0 && link.started.size == started && driver.robotStopNotes().size == 1) { "$why: the phone sent no stop request and started nothing" }
    val tool = if(lying) RECOVER else EXECUTE
    driver.call("again", tool, if(lying) "{}" else WALK); runner.run(); driver.drain()
    check(stoppedAnswer(driver.outputFor("again")!!, lying = false) && link.started.size == started && link.stops == 0) { "$why: the model's own next $tool is refused until the user speaks: ${driver.outputFor("again")}" }
  }
  val cases = linkedMapOf<String, () -> Unit>(
    // A motion that ends inside its call. The stop is seen: while the task's answer (made before the stop) is on its way back; during
    // the pause before the result is handed over; while the result waits in the worker's queue; after it was sent and before the
    // provider confirmed it; after it was delivered and the reminder armed.
    "ordinary" to {
      for(outcome in listOf("arrived", "fallen")) for(timing in listOf("poll", "settle", "queued", "sent", "delivered")) {
        val why = "$outcome, stop seen at: $timing"; val fell = outcome == "fallen"
        val rig = driver(); rig.driver.say("往前走"); rig.beat()
        val accepted = rig.link.epoch
        when(timing) {
          "poll" -> rig.link.poll = { task -> rig.link.poll = null; if(fell) rig.link.mode = "FALLEN"; rig.link.finished(task, outcome).also { rig.seen() } }
          "settle" -> { rig.link.outcome = outcome; rig.runner.onPause = { rig.seen() } }
          else -> rig.link.outcome = outcome
        }
        rig.driver.call("o-1", EXECUTE, WALK); rig.runner.run()
        if(timing == "queued") rig.seen()
        rig.driver.drain()
        if(timing == "sent") { rig.seen(); rig.driver.drain() }
        rig.driver.event(MossWireProtocol.Event.ItemCreated("o-1")); rig.driver.drain()
        if(timing == "delivered") { rig.seen(); rig.driver.drain() }
        check(rig.link.epoch == accepted + 1 && rig.link.started.single().second.getLong("expected_stop_epoch") == accepted) { "$why: fixture: accepted under $accepted, stopped at the robot since" }
        val out = rig.driver.outputFor("o-1")!!
        check(rig.driver.outputs("o-1") == 1 && rig.driver.responseCreates("o-1") == 1) { "$why: one answer and one turn" }
        // Until the answer has left the phone it is the truth about the stop. One that had left already was true when it left; the note corrects it.
        if(timing in setOf("poll", "settle", "queued")) check(stoppedAnswer(out, fell) && out.getBoolean("motion_finished") && out.getJSONObject("state").getBoolean("fallen") == fell && !out.has("outcome")) {
          "$why: the call is answered ROBOT_STOPPED, not with a next step: $out" }
        else check(out.getString("outcome") == outcome && out.getString("next") == (if(fell) MossRobotProtocol.NEXT_RECOVER else MossRobotProtocol.NEXT_MOVE)) { "$why: fixture: the answer had left before the stop was seen: $out" }
        check(rig.driver.commentaries().isEmpty() && rig.driver.lateResults().isEmpty()) { "$why: nothing else was said: ${rig.driver.commentaries()}" }
        rig.quiet(why, fell)
      }
    },
    // A motion that outlived its call. The stop is seen: while its record (made before the stop) is on its way back; after its late result was
    // queued for the worker; after the result went into the model's context and its turn is still waiting for the model to finish speaking.
    "late" to {
      for(outcome in listOf("arrived", "fallen")) for(timing in listOf("read", "queued", "cue")) {
        val why = "$outcome, late result, stop seen at: $timing"; val fell = outcome == "fallen"
        val rig = driver(); rig.answeredRunning("d-1", loop = false)
        val accepted = rig.link.epoch
        when(timing) {
          "read" -> {
            rig.over(outcome)
            rig.link.poll = { task -> rig.link.poll = null; rig.link.finished(task, outcome).also { rig.seen() } }
            rig.beat()
            // The motion still held the robot when the stop was seen: its end is told once, as that stop.
            val told = rig.driver.lateResults().single()
            check(stoppedAnswer(told, fell) && told.getBoolean("motion_finished") && !told.has("outcome")) { "$why: told as stopped at the robot, never as $outcome: $told" }
            check(rig.driver.lateCues().single().let { "(${RobotCodes.STOPPED})" in it && it.endsWith(told.getString("next")) }) { "$why: with one turn to tell the user: ${rig.driver.commentaries()}" }
          }
          "queued" -> {
            rig.over(outcome); check(rig.driver.fast().heartbeat())
            rig.seen(); rig.driver.drain()
            check(rig.driver.lateResults().isEmpty() && rig.driver.lateCues().isEmpty()) { "$why: the queued result is dropped unsent: ${rig.driver.lateResults()}" }
          }
          else -> {
            rig.driver.event(MossWireProtocol.Event.AudioStarted("run-talk", "t"))
            rig.over(outcome); rig.beat(); rig.turn()
            check(rig.driver.lateResults().single().getString("outcome") == outcome && rig.driver.lateCues().isEmpty()) { "$why: fixture: the result is in the model's context and its turn waits" }
            rig.seen(); rig.driver.drain()
            rig.driver.event(MossWireProtocol.Event.OutputTranscript("run-talk", "t", "它走得挺稳。", true)); rig.driver.event(MossWireProtocol.Event.ResponseEnded("run-talk", "t", "completed")); rig.driver.io().outputs.clear()
            rig.turn(); rig.turn()
            check(rig.driver.lateCues().isEmpty() && rig.driver.commentaries().isEmpty()) { "$why: the waiting turn is never given: ${rig.driver.commentaries()}" }
          }
        }
        check(rig.link.epoch == accepted + 1 && rig.driver.outputs("d-1") == 1 && rig.driver.responseCreates("d-1") == 1) { "$why: fixture: stopped at the robot since; the call is not answered again" }
        rig.quiet(why, fell)
      }
    },
    // The control: no stop is seen, however many heartbeats pass. The closed loop is what it was, for a call's result and a late one.
    "unchanged" to {
      for(outcome in listOf("arrived", "fallen")) {
        val fell = outcome == "fallen"
        val rig = driver(); rig.driver.say("往前走"); rig.link.outcome = outcome; rig.beat()
        rig.runner.onPause = { check(rig.driver.fast().heartbeat()) }
        rig.driver.call("c-1", EXECUTE, WALK); rig.runner.run(); check(rig.driver.fast().heartbeat()); rig.driver.drain()
        rig.beat(); rig.driver.event(MossWireProtocol.Event.ItemCreated("c-1")); rig.driver.drain(); rig.beat()
        check(rig.driver.outputFor("c-1")!!.let { it.getString("outcome") == outcome && !it.has("error") && it.getString("next") == if(fell) MossRobotProtocol.NEXT_RECOVER else MossRobotProtocol.NEXT_MOVE }) { "$outcome, no stop: the gateway's result: ${rig.driver.outputFor("c-1")}" }
        check(rig.driver.robotStopNotes().isEmpty() && !rig.driver.latched() && rig.link.stops == 0) { "$outcome, no stop: nothing says stopped" }
        tick(if(fell) recoverAt else moveAt); rig.turn()
        check(rig.driver.commentaries() == listOf(if(fell) MossRobotProtocol.NUDGE_RECOVER else MossRobotProtocol.NUDGE_MOVE)) { "$outcome, no stop: the reminder is what it was: ${rig.driver.commentaries()}" }
        val late = driver(); late.answeredRunning("c-2", loop = false)
        late.over(outcome); late.beat(); late.beat(); late.beat()
        check(late.driver.lateResults().single().let { it.getString("outcome") == outcome && it.getString("next") == if(fell) MossRobotProtocol.NEXT_RECOVER else MossRobotProtocol.NEXT_MOVE } &&
          late.driver.lateCues().size == 1 && late.driver.robotStopNotes().isEmpty() && !late.driver.latched()) { "$outcome, no stop: the late result and its turn: ${late.driver.lateResults()}" }
        tick(if(fell) recoverAt else moveAt); late.turn()
        check(late.driver.commentaries().last() == if(fell) MossRobotProtocol.NUDGE_RECOVER else MossRobotProtocol.NUDGE_MOVE) { "$outcome, no stop: and its reminder" }
      }
    },
    // The model's own robot_recover advances the counter by starting. A heartbeat shows the advance before the 202 that explains it is in:
    // nothing is decided until then, and then it is the phone's own. recovered keeps its next step, the reminder and the walk after it.
    "recover" to {
      val rig = driver(); rig.driver.say("站起来"); rig.link.recoverBumps = true; rig.link.mode = "FALLEN"; rig.beat()
      val first = rig.link.epoch
      rig.link.afterStart = { rig.link.afterStart = null; check(rig.link.epoch == first + 1 && rig.driver.fast().heartbeat() && !rig.driver.latched()) { "fixture: the heartbeat shows the recovery's own advance first" } }
      rig.complete("r-1", RECOVER)
      val out = rig.driver.outputFor("r-1")!!
      check(out.getBoolean("ok") && out.getString("outcome") == "recovered" && out.getString("next") == MossRobotProtocol.NEXT_RECOVERED && !out.has("code")) { "the recovery is recovered, with its next step: $out" }
      check(rig.driver.robotStopNotes().isEmpty() && !rig.driver.latched() && rig.link.stops == 0 && rig.link.epoch == first + 1) { "its own advance of the counter is not a stop at the robot: ${rig.driver.notes()}" }
      rig.beat(); tick(moveAt); rig.turn()
      check(rig.driver.commentaries() == listOf(MossRobotProtocol.NUDGE_MOVE)) { "and its reminder is armed: ${rig.driver.commentaries()}" }
      rig.link.outcome = "arrived"; rig.complete("r-2", EXECUTE, WALK)
      check(rig.link.started.last().second.getLong("expected_stop_epoch") == first + 1 && rig.driver.outputFor("r-2")!!.getString("next") == MossRobotProtocol.NEXT_MOVE) { "the walk after it runs under the advanced counter: ${rig.driver.outputFor("r-2")}" }
      // One advance more than the recovery's own, seen while its answer is on its way: judged against the 202, and that one is a stop.
      val twice = driver(); twice.driver.say("站起来"); twice.link.recoverBumps = true; twice.link.mode = "FALLEN"; twice.beat()
      twice.link.afterStart = { twice.link.afterStart = null; twice.seen(); check(!twice.driver.latched()) { "fixture: not judged while the recovery's answer is on its way" } }
      twice.complete("r-3", RECOVER)
      check(stoppedAnswer(twice.driver.outputFor("r-3")!!, lying = false)) { "a stop at the robot after the recovery started: ${twice.driver.outputFor("r-3")}" }
      twice.quiet("recovery, then a stop at the robot", lying = false)
    },
    // A refused recovery advanced nothing, so nothing is waited for; a heartbeat during it is just a heartbeat. Refused because the robot
    // was stopped at the robot meanwhile: the refusal is the call's answer, and the stop is acted on once the refusal is in.
    "recoverRefused" to {
      val rig = driver(); rig.driver.say("站起来"); rig.link.recoverBumps = true; rig.link.mode = "FALLEN"; rig.beat()
      rig.link.beforeStart = { rig.link.beforeStart = null; rig.link.failStart = RobotCodes.NOT_READY; check(rig.driver.fast().heartbeat()) }
      rig.complete("x-1", RECOVER)
      check(rig.driver.outputFor("x-1")!!.getString("code") == RobotCodes.NOT_READY && rig.driver.robotStopNotes().isEmpty() && !rig.driver.latched() && rig.link.stops == 0) {
        "refused: its refusal, and no stop at the robot: ${rig.driver.outputFor("x-1")}" }
      rig.beat(); rig.beat()
      check(rig.driver.robotStopNotes().isEmpty() && !rig.driver.latched()) { "nor later" }
      val stopped = driver(); stopped.driver.say("站起来"); stopped.link.recoverBumps = true; stopped.link.mode = "FALLEN"; stopped.beat()
      stopped.link.beforeStart = { stopped.link.beforeStart = null; stopped.seen(); check(!stopped.driver.latched()) { "fixture: not judged while the command is on the wire" } }
      stopped.complete("x-2", RECOVER)
      check(stopped.driver.outputFor("x-2")!!.let { it.getString("code") == RobotCodes.STOPPED && it.getString("error") == "superseded_by_stop" } && stopped.link.started.isEmpty()) {
        "refused for the stop made at the robot: the gateway's own refusal: ${stopped.driver.outputFor("x-2")}" }
      stopped.quiet("a recovery refused after a stop at the robot", lying = true)
    },
    // A stop at the robot is seen while a walk command is on the wire. Either the gateway refuses the command (the stop came first), or it
    // accepted it under the old counter and the stop ended it. Both are decided when the command's answer is in.
    "onTheWire" to {
      val refused = driver(); refused.driver.say("往前走"); refused.beat()
      refused.link.beforeStart = { refused.link.beforeStart = null; refused.seen(); check(!refused.driver.latched()) { "fixture: not judged while the command is on the wire" } }
      refused.complete("w-1", EXECUTE, WALK)
      check(refused.driver.outputFor("w-1")!!.let { it.getString("code") == RobotCodes.STOPPED && it.getString("error") == "superseded_by_stop" && it.getString("next") == MossRobotProtocol.NEXT_STOPPED } &&
        refused.link.started.isEmpty() && refused.driver.responseCreates("w-1") == 1) { "the stop came first: the gateway refuses the command: ${refused.driver.outputFor("w-1")}" }
      refused.quiet("a command refused for a stop at the robot", lying = false)
      val accepted = driver(); accepted.driver.say("往前走"); accepted.beat()
      val first = accepted.link.epoch
      accepted.link.afterStart = { accepted.link.afterStart = null; accepted.seen(); check(!accepted.driver.latched()) { "fixture: not judged while the command's answer is on its way" } }
      accepted.complete("w-2", EXECUTE, WALK)
      check(accepted.link.started.single().second.getLong("expected_stop_epoch") == first && stoppedAnswer(accepted.driver.outputFor("w-2")!!, lying = false) && accepted.driver.responseCreates("w-2") == 1) {
        "accepted, then stopped at the robot: its result does not send the model on: ${accepted.driver.outputFor("w-2")}" }
      accepted.quiet("a command accepted before a stop at the robot", lying = false)
    },
    // A still runs, answered long ago; the gateway accepted B in its place; then the robot is stopped at the robot. The stop ends B, the
    // holder; A was replaced before and stays silent.
    "replaced" to {
      val rig = driver(); rig.answeredRunning("a-1", loop = false)
      rig.link.poll = { task -> rig.link.poll = null; check(task == "t-2"); rig.link.finished(task, "arrived").also { rig.seen() } }
      rig.complete("b-1", EXECUTE, TURN)
      check(rig.link.started.size == 2 && stoppedAnswer(rig.driver.outputFor("b-1")!!, lying = false) && rig.driver.responseCreates("b-1") == 1) { "B, which held the robot, is answered as stopped: ${rig.driver.outputFor("b-1")}" }
      check(rig.driver.lateResults().isEmpty() && rig.driver.lateCues().isEmpty() && rig.driver.outputs("a-1") == 1) { "and nothing is told for A: ${rig.driver.lateResults()}" }
      val started = rig.link.started.size
      rig.driver.drain(); check(rig.driver.robotStopNotes().size == 1 && rig.driver.latched())
      tick(60_000); rig.turn(); rig.beat(); rig.turn()
      check(rig.driver.commentaries().isEmpty() && rig.driver.lateResults().isEmpty() && rig.link.stops == 0 && rig.link.started.size == started) { "nothing follows for either: ${rig.driver.commentaries()}" }
    },
    // After the stop the user gives a new instruction: the latch opens and the next command runs under the counter the stop left,
    // with its result, its turn and its reminder as ever. A stop word does not open it, nor do words the user began before the stop.
    "newInstruction" to {
      val rig = driver(); rig.driver.say("往前走"); rig.link.outcome = "arrived"; rig.beat()
      rig.driver.call("n-1", EXECUTE, WALK); rig.runner.run()
      rig.driver.fast().speechStarted()
      rig.seen(); rig.driver.drain(); rig.driver.event(MossWireProtocol.Event.ItemCreated("n-1")); rig.driver.drain()
      check(stoppedAnswer(rig.driver.outputFor("n-1")!!, lying = false) && rig.driver.latched()) { "fixture: stopped at the robot" }
      rig.driver.say("继续往前"); check(rig.driver.latched()) { "words begun before the stop do not open the latch" }
      rig.driver.say("停"); check(rig.driver.latched()) { "nor does a stop word" }
      rig.driver.say("好了，再往前走三十厘米"); check(!rig.driver.latched()) { "the user's new instruction opens it" }
      rig.complete("n-2", EXECUTE, WALK)
      check(rig.link.started.last().second.getLong("expected_stop_epoch") == rig.link.epoch && rig.link.started.size == 2 &&
        rig.driver.outputFor("n-2")!!.let { it.getBoolean("ok") && it.getString("next") == MossRobotProtocol.NEXT_MOVE } && rig.driver.responseCreates("n-2") == 1) {
        "the new command runs under the new counter: ${rig.driver.outputFor("n-2")}" }
      rig.beat(); tick(moveAt); rig.turn()
      check(rig.driver.commentaries() == listOf(MossRobotProtocol.NUDGE_MOVE) && rig.driver.robotStopNotes().size == 1 && rig.link.stops == 0) { "and is watched like any other: ${rig.driver.commentaries()}" }
    },
    // The watchdog's stop: the task's record names it and is told as recorded; a motion that outlived its call is told as stopped, with the
    // watchdog's status in its state. Either way robot commands wait for the user.
    "watchdog" to {
      val rig = driver(); rig.driver.say("往前走"); rig.beat()
      rig.link.poll = { task -> rig.link.poll = null; rig.link.stopAtRobot(watchdog = true); rig.link.finished(task, "watchdog_stopped") }
      rig.complete("g-1", EXECUTE, WALK)
      check(rig.driver.outputFor("g-1")!!.let { it.getString("outcome") == "watchdog_stopped" && it.getString("code") == RobotCodes.STOPPED && it.getString("next") == MossRobotProtocol.NEXT_STOPPED } &&
        rig.driver.responseCreates("g-1") == 1) { "the watchdog's stop as the gateway recorded it: ${rig.driver.outputFor("g-1")}" }
      rig.quiet("the watchdog stopped a followed walk", lying = false)
      val late = driver(); late.answeredRunning("g-2", loop = true)
      late.seen(watchdog = true); late.driver.drain()
      val told = late.driver.lateResults().single()
      check(stoppedAnswer(told, lying = false) && told.getJSONObject("state").getString("nav_status") == "watchdog_stopped" && late.driver.lateCues().size == 1) { "the watchdog stopped a loop: $told" }
      late.quiet("the watchdog stopped a loop", lying = false)
    },
    // The phone's own stops advance the counter too. None of them is a stop at the robot: the user's stop keeps its wording, the model's
    // robot_stop does not close the latch, and a stop the phone owed for a lost poll is its own.
    "ownStops" to {
      val user = driver(); user.answeredRunning("u-1", loop = true)
      user.driver.live(LiveAudioCommand.RobotStop("gui")); user.driver.drain(); user.beat(); user.beat()
      check(user.link.stops == 1 && user.driver.robotStopNotes().isEmpty() && user.driver.notes().count { "the user stopped MOZI" in it } == 1) { "the user's stop is the user's: ${user.driver.notes()}" }
      user.driver.call("u-2", EXECUTE, WALK); user.runner.run(); user.driver.drain()
      check(user.driver.outputFor("u-2")!!.getString("error") == MossRobotProtocol.STOPPED_BY_USER) { "and is worded as the user's" }
      val model = driver(); model.answeredRunning("m-1", loop = true)
      val first = model.link.epoch
      model.driver.call("m-stop", MossRobotProtocol.STOP); model.driver.drain(); model.driver.event(MossWireProtocol.Event.ItemCreated("m-stop")); model.driver.drain()
      model.beat(); model.beat()
      check(model.link.stops == 1 && model.driver.robotStopNotes().isEmpty() && !model.driver.latched()) { "robot_stop is the model's own and does not latch: ${model.driver.notes()}" }
      model.link.outcome = "arrived"; model.complete("m-2", EXECUTE, WALK)
      check(model.driver.outputFor("m-2")!!.getString("next") == MossRobotProtocol.NEXT_MOVE && model.link.started.last().second.getLong("expected_stop_epoch") == first + 1 && model.link.stops == 1) {
        "and the model moves MOZI again under the counter its stop left: ${model.driver.outputFor("m-2")}" }
      // A heartbeat that left before the stop comes back showing the stop's own advance, before the stop's answer is in.
      val early = driver(); early.answeredRunning("e-1", loop = true)
      val entered = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
      early.link.duringHeartbeat = { early.link.duringHeartbeat = null; entered.countDown(); check(go.await(5, seconds)) }
      val beat = Thread { check(early.driver.fast().heartbeat()) }.apply { isDaemon = true; start() }
      check(entered.await(5, seconds)) { "fixture: a heartbeat is on the wire" }
      val before = early.link.epoch
      early.link.afterStop = { early.link.afterStop = null; go.countDown(); beat.join(5_000); check(!beat.isAlive && !early.driver.latched()) { "fixture: the heartbeat's answer is in before the stop's" } }
      early.driver.call("e-stop", MossRobotProtocol.STOP); early.driver.drain(); early.beat(); early.beat()
      check(early.link.epoch == before + 1 && early.link.stops == 1 && early.driver.robotStopNotes().isEmpty() && !early.driver.latched()) { "the stop's own advance, seen early, is not a stop at the robot: ${early.driver.notes()}" }
      // The poll of the walk is lost: the phone stops the robot itself.
      val owed = driver(); owed.driver.say("往前走"); owed.beat(); owed.link.pollFail = RobotCodes.UNREACHABLE
      owed.complete("p-1", EXECUTE, WALK); owed.link.pollFail = ""; owed.beat(); owed.beat()
      check(owed.link.stops == 1 && owed.driver.outputFor("p-1")!!.getString("code") == RobotCodes.UNREACHABLE && owed.driver.robotStopNotes().isEmpty() && !owed.driver.latched()) {
        "a stop the phone owed is its own: ${owed.driver.notes()}" }
    },
    // The gateway could not be reached, and when it answers again its counter is lower: it restarted, and whatever ran there is gone.
    // That is a stop at the robot too; the next command is planned under the new counter.
    "restarted" to {
      val rig = driver(); rig.answeredRunning("z-1", loop = true)
      rig.link.fail = RobotCodes.UNREACHABLE; rig.beat()
      rig.link.fail = ""; rig.link.epoch = 0L; rig.link.moving = false; rig.link.activeTask = false; rig.beat()
      check(stoppedAnswer(rig.driver.lateResults().single(), lying = false) && rig.driver.robotStopNotes().size == 1 && rig.driver.latched() && rig.link.stops == 0) { "a restarted gateway ended the motion: ${rig.driver.lateResults()}" }
      rig.driver.say("再跳一次"); rig.link.outcome = "arrived"; rig.complete("z-2", EXECUTE, WALK)
      check(rig.link.started.last().second.getLong("expected_stop_epoch") == 0L && rig.driver.outputFor("z-2")!!.getBoolean("ok")) { "the next command runs under the restarted counter" }
      // An outage alone, with the counter where it was, is nothing of the kind.
      val same = driver(); same.answeredRunning("z-3", loop = true)
      same.link.fail = RobotCodes.UNREACHABLE; same.beat(); same.link.fail = ""; same.beat(); same.beat()
      check(same.driver.robotStopNotes().isEmpty() && !same.driver.latched() && same.driver.fast().moving() && same.driver.lateResults().isEmpty()) { "an outage with the counter unchanged stops nothing" }
      // The watchdog stopped MOZI during the outage: the counter is later when the gateway answers again.
      val dog = driver(); dog.answeredRunning("z-4", loop = true)
      dog.link.fail = RobotCodes.UNREACHABLE; dog.beat(); dog.link.fail = ""; dog.seen(watchdog = true); dog.driver.drain()
      check(stoppedAnswer(dog.driver.lateResults().single(), lying = false) && dog.driver.robotStopNotes().size == 1 && dog.link.stops == 0) { "stopped by the watchdog during an outage: ${dog.driver.lateResults()}" }
    },
    // The fast path alone, with the task on its own thread and the heartbeat on another, as in production.
    "threads" to {
      for(outcome in listOf("arrived", "fallen")) {
        val fell = outcome == "fallen"
        fun Bench.beatSeesStop() { link.epoch++; Thread { check(fast.heartbeat()) }.apply { isDaemon = true; start(); join(5_000); check(!isAlive) } }
        fun Bench.walk(): Bench { fast.connected(); fast.toolCall(1L, "w", EXECUTE, WALK); polled("t-1"); if(fell) link.mode = "FALLEN"; return this }
        // The task's thread is in the pause before it hands its result over.
        val paused = Bench().walk()
        val pausing = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        paused.runner.onPause = { pausing.countDown(); check(go.await(5, seconds)) }
        paused.answer("t-1") { paused.link.finished("t-1", outcome) }
        check(pausing.await(5, seconds)) { "fixture: the result waits out its pause" }
        paused.beatSeesStop(); go.countDown()
        val first = paused.output("w")
        check(first.reply && first.result.follow == MossRobotProtocol.Follow.None && stoppedAnswer(first.result.output, fell)) { "threads $outcome, stop seen in the pause: ${first.result.output}" }
        paused.fast.delivered(first, SystemClock.now)
        check(paused.fast.nudge(SystemClock.now + 60_000, speaking = false) == null && paused.notes == listOf(MossRobotProtocol.NOTE_STOPPED_AT_ROBOT) && paused.link.stops == 0) { "threads $outcome (pause): one note, no reminder, no stop request" }
        // The result is made and waits for the worker; the worker settles it after the stop was seen.
        val queued = Bench().walk()
        queued.answer("t-1") { queued.link.finished("t-1", outcome) }
        val made = queued.output("w")
        check(made.result.follow != MossRobotProtocol.Follow.None) { "fixture: the result asked for a next step when it was made" }
        queued.beatSeesStop()
        val sent = queued.fast.settle(made)
        check(sent.reply && sent.result.follow == MossRobotProtocol.Follow.None && stoppedAnswer(sent.result.output, fell)) { "threads $outcome, stop seen while queued: ${sent.result.output}" }
        queued.fast.delivered(sent, SystemClock.now)
        check(queued.fast.nudge(SystemClock.now + 60_000, speaking = false) == null && queued.link.stops == 0) { "threads $outcome (queued): no reminder" }
        // The result was delivered and the reminder armed.
        val armed = Bench().walk()
        armed.answer("t-1") { armed.link.finished("t-1", outcome) }
        armed.fast.delivered(armed.fast.settle(armed.output("w")), SystemClock.now)
        armed.beatSeesStop()
        check(armed.fast.nudge(SystemClock.now + 60_000, speaking = false) == null && armed.fast.stoppedByUser && armed.link.stops == 0) { "threads $outcome (armed): the reminder is void" }
        // A late result queued for the worker, and one announced whose turn still waits.
        for(announced in listOf(false, true)) {
          val late = Bench(); late.pastItsWait(); late.gatewayIdle(if(fell) "FALLEN" else "STAND", outcome = outcome)
          val result = late.lates.poll(5, seconds) ?: error("fixture: the late result")
          check(result.result.follow != MossRobotProtocol.Follow.None) { "fixture: the late result asked for a next step" }
          if(announced) check(late.fast.late(result, SystemClock.now)) { "fixture: announced" }
          late.beatSeesStop()
          if(!announced) check(!late.fast.late(result, SystemClock.now)) { "threads $outcome: a queued late result is not sent after the stop" }
          check(late.fast.nudge(SystemClock.now + 1, speaking = false) == null && late.fast.nudge(SystemClock.now + 60_000, speaking = false) == null && late.lates.isEmpty() && late.link.stops == 0) {
            "threads $outcome (late, announced=$announced): no turn and no reminder" }
        }
      }
    },
    // Robot mode off: none of this exists.
    "off" to {
      val rig = driver(robot = false)
      rig.link.epoch++; tick(60_000)
      rig.driver.call("f-1", EXECUTE, WALK); rig.driver.drain()
      check(rig.driver.get("robot") == null && rig.link.heartbeats == 0 && rig.link.states == 0 && rig.driver.notes().isEmpty() && rig.driver.commentaries().isEmpty() &&
        rig.driver.outputFor("f-1")!!.getString("code") == RobotCodes.DISABLED) { "robot mode off: no heartbeat, no note, no turn" }
    })
  if(only != null) { (cases[only] ?: error("unknown r9m1 case $only"))(); println("PASS r9m1:$only"); return }
  for(case in cases.values) case()
  println("PASS stop at the robot, once it was seen (R9-M1): arrived or fallen, with the stop seen while the task's answer or record was on its way, in the settle pause, with the result queued, sent or delivered, " +
    "with the late result queued or its turn waiting: no next step, no waiting turn, no reminder, no stop request from the phone, one context note, and robot commands wait for the user's next instruction; " +
    "unchanged without a stop; the model's own robot_recover (seen in a heartbeat before its answer), a refused one, the phone's own stops and a stop it owed are not stops at the robot; " +
    "a command on the wire is judged when its answer is in; a newer command that held the robot is the one stopped; the watchdog and a restarted gateway count; the user's new instruction opens the latch")
}

/**
 * CON579-R10-m1 (the review's R9-m1): a stop is in force and the answer the model has not had yet still says the motion
 * goes on. Two answers say so, "looping" (a routine answered when the gateway started it) and "still executing" (a task
 * that outlasted the wait for it), and both ask for nothing, so the rule for answers that ask for a next step let them
 * through. They are only true while no stop came after the call ([RobotFastPath.settle]), whoever stopped: somebody at
 * the robot, the user, the model's own `robot_stop`, a stop the phone owed.
 *
 * The moments: the `202` that accepted the loop is on its way; the last "running" answer of the wait is on its way; the
 * answer is held back for a newer command and the stop releases it; the answer waits in the worker's queue. Each with a
 * stop at the robot, the user's and the model's. Through [MossLiveDriver], so what is checked are the frames the model
 * gets: one answer, `ROBOT_STOPPED`, worded as that stop; nothing says the motion runs or promises a later result; no late
 * result, no reminder and no new motion follow. The controls: with no stop both answers are what they were, and the
 * motion's own end is still told once. One more answer of the kind is no stop's doing: "still executing" for a walk that
 * a newer command replaced at the gateway meanwhile ends that call quietly, as replaced. [only] runs one case by name, `case@robot`, `case@user` or `case@model` with that stop alone.
 */
private fun stoppedBeforeRunningAnswer(only: String? = null) {
  val PLAY = MossRobotProtocol.PLAY_MOTION
  /** The three kinds of stop, as each reaches the phone, with the `error` and `next` its stopped answer carries and whether it latches. */
  class Kind(val name: String, val error: String, val next: String, val latches: Boolean, val stop: Rig.() -> Unit)
  val kinds = listOf(
    Kind("at the robot", MossRobotProtocol.STOPPED_AT_ROBOT, MossRobotProtocol.NEXT_STOPPED_AT_ROBOT, true) {
      link.epoch++; link.moving = false; link.activeTask = false; check(driver.fast().heartbeat()) { "fixture: the heartbeat runs" } },
    Kind("the user's", MossRobotProtocol.STOPPED_BY_USER, MossRobotProtocol.NEXT_USER_STOPPED_MOTION, true) { driver.live(LiveAudioCommand.RobotStop("gui")) },
    Kind("the model's", MossRobotProtocol.STOPPED_WHILE_RUNNING, MossRobotProtocol.NEXT_STOPPED, false) { driver.call("the-stop", MossRobotProtocol.STOP) })
    .filter { kind -> only?.substringAfter('@', "")?.let { it.isEmpty() || it in kind.name } != false }
  /** The one answer of [id] is the stop of [kind], and nothing in it says the motion runs or that more will come. */
  fun Rig.stoppedAnswer(id: String, kind: Kind, why: String) {
    driver.drain()
    val out = driver.outputFor(id) ?: error("$why: $id is not answered")
    check(driver.outputs(id) == 1) { "$why: one answer for $id" }
    check(!out.getBoolean("ok") && out.optString("code") == RobotCodes.STOPPED && out.optString("error") == kind.error && out.getString("next") == kind.next && out.optBoolean("motion_finished")) {
      "$why: the answer is ROBOT_STOPPED, worded as the stop ${kind.name}: $out" }
    check(!out.has("looping") && !out.has("started") && !out.has("status") && "still executing" !in out.toString() && "keeps repeating" !in out.toString() && "final result" !in out.toString() && "not executed" !in out.toString()) {
      "$why: nothing says the motion runs, promises a later result or says the command did not run: $out" }
    check(!out.getJSONObject("state").getBoolean("is_moving")) { "$why: with the robot's state: $out" }
  }
  /** After it: the model is asked once about [id], and nothing follows by itself: no late result, no turn for one, no reminder, no motion, no second stop. */
  fun Rig.nothingFollows(id: String, kind: Kind, why: String, started: Int = 1) {
    driver.event(MossWireProtocol.Event.ItemCreated(id)); driver.drain()
    check(driver.responseCreates(id) == 1) { "$why: one turn for the answer" }
    val turns = driver.turnsAsked()
    repeat(3) { beat() }; turn(); tick(RobotStallGuard.RECOVER_SILENCE_MS + 1); turn(); tick(60_000); turn(); beat(); turn()
    check(driver.lateResults().isEmpty() && driver.lateCues().isEmpty() && driver.commentaries().isEmpty() && driver.turnsAsked() == turns) {
      "$why: no late result, no turn and no reminder afterwards: ${driver.lateResults()} ${driver.commentaries()}" }
    check(link.started.size == started && link.stops == (if(kind.error == MossRobotProtocol.STOPPED_AT_ROBOT) 0 else 1) && !driver.fast().moving()) { "$why: nothing was started and no stop was sent beyond the one made: ${link.order}" }
    check(driver.latched() == kind.latches && driver.robotStopNotes().size == (if(kind.error == MossRobotProtocol.STOPPED_AT_ROBOT) 1 else 0) &&
      driver.notes().count { "the user stopped MOZI" in it } == (if(kind.error == MossRobotProtocol.STOPPED_BY_USER) 1 else 0)) { "$why: the stop's own note, once: ${driver.notes()}" }
  }
  /** The frames about the stop come no later than the answer of [id]: the last word on the motion is not "it runs". */
  fun Rig.noteFirst(id: String, why: String) {
    val frames = driver.sent()
    val note = frames.indexOfFirst { it.optString("action") == "session.thinking.append" && ("stopped at the robot" in it.getString("content") || "the user stopped MOZI" in it.getString("content")) }
    val answer = frames.indexOfFirst { it.optString("action") == "conversation.item.create" && it.getJSONObject("item").getString("call_id") == id }
    check(note in 0 until answer) { "$why: the note about the stop, then the answer: ${frames.map { it.optString("action") }}" }
  }
  val cases = linkedMapOf<String, () -> Unit>(
    // The gateway accepted the looping routine under the old counter; its 202 is on its way to the phone when the stop is taken in.
    "loop" to {
      for(kind in kinds) {
        val why = "loop accepted, its 202 on the way, stop ${kind.name}"
        val rig = driver(); rig.driver.say("跳个舞"); rig.beat()
        val accepted = rig.link.epoch
        rig.link.afterStart = { rig.link.afterStart = null; kind.stop(rig) }
        rig.driver.call("l-1", PLAY, DANCE); rig.runner.run()
        check(rig.link.started.single().second.getLong("expected_stop_epoch") == accepted && rig.link.epoch == accepted + 1) { "$why: fixture: accepted under $accepted, stopped since" }
        rig.stoppedAnswer("l-1", kind, why)
        if(kind.latches) rig.noteFirst("l-1", why)
        rig.nothingFollows("l-1", kind, why)
      }
    },
    // A walk outlasts the wait for it. The gateway's last "running" answer is made, and the stop is taken in before it is back.
    "budget" to {
      for(kind in kinds) {
        val why = "the wait ran out, its last answer on the way, stop ${kind.name}"
        val rig = driver(); rig.driver.say("往前走"); rig.beat()
        val accepted = rig.link.epoch
        // The answer carries the robot's state of the moment it was made, moving; the stop's own answer or heartbeat is newer.
        rig.link.poll = { task -> rig.link.poll = null
          RobotReply("", JSONObject().put("ok", true).put("task", JSONObject().put("task_id", task).put("status", "running").put("state", JSONObject().put("mozi_mode", "STAND")
            .put("is_moving", true).put("fallen", false).put("stop_epoch", accepted).put("nav_status", "moving").put("active_task", JSONObject().put("task_id", task))))).also { kind.stop(rig) } }
        rig.driver.call("b-1", EXECUTE, WALK); rig.runner.run()
        check(rig.link.started.single().second.getLong("expected_stop_epoch") == accepted && rig.link.epoch == accepted + 1) { "$why: fixture: accepted under $accepted, stopped since" }
        rig.stoppedAnswer("b-1", kind, why)
        if(kind.latches) rig.noteFirst("b-1", why)
        rig.nothingFollows("b-1", kind, why)
      }
    },
    // The walk outlasted its wait while a newer command was still to be sent, so its "still executing" is held back for that
    // command (the walk is Detached, its answer not posted). The stop releases the answer; the newer command is never sent.
    "parked" to {
      for(loop in listOf(false, true)) for(kind in kinds) {
        val why = "${if(loop) "looping" else "still executing"} held back for a newer command, stop ${kind.name}"
        val rig = driver(); rig.driver.say("开始吧"); rig.beat()
        val newer = { rig.driver.call("k-2", EXECUTE, TURN) }
        if(loop) rig.link.afterStart = { rig.link.afterStart = null; newer() } else rig.link.poll = { task -> rig.link.poll = null; newer(); STILL_RUNNING(task) }
        if(loop) rig.driver.call("k-1", PLAY, DANCE) else rig.driver.call("k-1", EXECUTE, WALK)
        rig.runner.tasks.removeFirst()(); rig.driver.drain()
        check(rig.driver.outputFor("k-1") == null && rig.driver.fast().moving() && rig.link.started.size == 1) { "$why: fixture: the motion runs on and its answer waits for the newer command" }
        kind.stop(rig)
        rig.stoppedAnswer("k-1", kind, why)
        rig.runner.run(); rig.driver.drain()
        check(rig.driver.outputFor("k-2")!!.let { it.getString("code") == RobotCodes.STOPPED && it.getString("error") == "stopped_before_start" } && rig.link.started.size == 1) {
          "$why: the newer command is not sent: ${rig.driver.outputFor("k-2")}" }
        rig.nothingFollows("k-1", kind, why)
      }
    },
    // The answer was made while the motion ran and waits in the worker's queue when the stop is taken in. The worker sends the stop.
    // After a stop at the robot the late notice of that stop is queued behind it: the answer has said it, so the notice is not sent too.
    "queued" to {
      for(loop in listOf(false, true)) for(kind in kinds) {
        val why = "${if(loop) "looping" else "still executing"} waiting for the worker, stop ${kind.name}"
        val rig = driver(); rig.driver.say("开始吧"); rig.beat()
        if(loop) rig.driver.call("q-1", PLAY, DANCE) else { rig.link.poll = STILL_RUNNING; rig.driver.call("q-1", EXECUTE, WALK) }
        rig.runner.run(); rig.link.poll = null
        check(rig.driver.outputFor("q-1") == null && rig.driver.fast().moving()) { "$why: fixture: the answer is made and not sent yet" }
        kind.stop(rig)
        rig.stoppedAnswer("q-1", kind, why)
        rig.nothingFollows("q-1", kind, why)
      }
    },
    // Not a stop, the same kind of answer: the wait's last "running" answer of a walk arrives after a newer command took the robot over.
    // It was true when it was made; now the old call ends quietly as replaced, and the newer command's result is the one the model acts on.
    "replaced" to {
      val bench = Bench(); bench.replaced()
      bench.answer("t-1") { STILL_RUNNING("t-1") }
      val old = bench.output("old")
      check(old.result.output.optString("outcome") == "preempted" && !old.reply && !old.result.running && !old.result.output.has("status") && "still executing" !in old.result.output.toString()) {
        "the replaced call ends quietly, not as still executing: ${old.result.output}" }
      check(bench.link.stops == 0 && bench.fast.moving() && bench.link.order == listOf("execute_motion:drive", "execute_motion:turn")) { "and the newer task is left alone: ${bench.link.order}" }
      bench.answer("t-2") { bench.link.finished("t-2", "arrived") }
      check(bench.output("new").let { it.reply && it.result.output.getString("next") == MossRobotProtocol.NEXT_MOVE } && bench.link.stops == 0) { "its result asks for the next step as ever" }
    },
    // The controls. No stop: the heartbeat in the same place shows the counter unchanged, both answers are what they were, the motion
    // holds the robot, and its own end is told once, later, as before.
    "unchanged" to {
      val loop = driver(); loop.driver.say("跳个舞"); loop.beat()
      loop.link.afterStart = { loop.link.afterStart = null; check(loop.driver.fast().heartbeat()) }
      loop.complete("u-1", PLAY, DANCE)
      val looping = loop.driver.outputFor("u-1")!!
      check(looping.getBoolean("ok") && looping.getBoolean("started") && looping.getBoolean("looping") && looping.getString("next") == MossRobotProtocol.NEXT_LOOPING && !looping.has("code") && !looping.has("error") &&
        loop.driver.outputs("u-1") == 1 && loop.driver.responseCreates("u-1") == 1) { "no stop: the loop is answered as started and looping: $looping" }
      loop.link.activeTask = true; loop.link.moving = true; loop.beat(); loop.beat()
      check(loop.driver.fast().moving() && loop.driver.lateResults().isEmpty() && !loop.driver.latched() && loop.link.stops == 0 && loop.driver.robotStopNotes().isEmpty()) { "no stop: the loop holds the robot and nothing else is said" }
      loop.over("fallen"); loop.beat(); loop.beat(); loop.beat()
      check(loop.driver.lateResults().single().let { it.getString("outcome") == "fallen" && it.getString("next") == MossRobotProtocol.NEXT_RECOVER } && loop.driver.lateCues().size == 1 && loop.driver.outputs("u-1") == 1) {
        "no stop: the loop's own end is told once, as a late result: ${loop.driver.lateResults()}" }
      val walk = driver(); walk.driver.say("往前走"); walk.beat()
      walk.link.poll = { task -> walk.link.poll = null; STILL_RUNNING(task).also { check(walk.driver.fast().heartbeat()) } }
      walk.complete("u-2", EXECUTE, WALK)
      val running = walk.driver.outputFor("u-2")!!
      check(!running.getBoolean("ok") && running.getString("status") == "running" && !running.getBoolean("motion_finished") && running.getString("next") == MossRobotProtocol.NEXT_RUNNING && !running.has("code") &&
        walk.driver.outputs("u-2") == 1 && walk.driver.responseCreates("u-2") == 1) { "no stop: the walk is answered as still executing: $running" }
      walk.link.activeTask = true; walk.link.moving = true; walk.beat()
      check(walk.driver.fast().moving() && walk.driver.lateResults().isEmpty() && !walk.driver.latched()) { "no stop: the walk holds the robot" }
      walk.over("arrived"); walk.beat(); walk.beat(); walk.beat()
      check(walk.driver.lateResults().single().let { it.getString("outcome") == "arrived" && it.getString("next") == MossRobotProtocol.NEXT_MOVE } && walk.driver.lateCues().size == 1 && walk.driver.outputs("u-2") == 1) {
        "no stop: the walk's own end is told once, as a late result: ${walk.driver.lateResults()}" }
      // Held back for a newer command that the gateway then refuses: released as it was made, because nothing stopped the motion.
      val held = driver(); held.driver.say("往前走"); held.beat()
      held.link.poll = { task -> held.link.poll = null; held.driver.call("u-4", EXECUTE, TURN); STILL_RUNNING(task) }
      held.driver.call("u-3", EXECUTE, WALK); held.runner.tasks.removeFirst()(); held.driver.drain()
      check(held.driver.outputFor("u-3") == null) { "fixture: the answer waits for the newer command" }
      held.link.failStart = RobotCodes.NOT_READY; held.runner.run(); held.driver.drain()
      check(held.driver.outputFor("u-3")!!.let { it.getString("status") == "running" && it.getString("next") == MossRobotProtocol.NEXT_RUNNING } && held.driver.outputFor("u-4")!!.getString("code") == RobotCodes.NOT_READY &&
        held.driver.fast().moving() && held.link.stops == 0) { "no stop: the held answer is released as still executing when the newer command is refused: ${held.driver.outputFor("u-3")}" }
      // A stop at the robot after the model had the answer: the answer stays, and the stop is told once as the late notice, as before.
      val later = driver(); later.answeredRunning("u-5", loop = true)
      later.link.epoch++; later.link.moving = false; later.link.activeTask = false; later.beat()
      check(later.driver.outputFor("u-5")!!.getBoolean("looping") && later.driver.outputs("u-5") == 1 && later.driver.lateResults().single().getString("error") == MossRobotProtocol.STOPPED_AT_ROBOT &&
        later.driver.lateCues().size == 1) { "a stop at the robot after the answer was delivered is told once, as the late notice: ${later.driver.lateResults()}" }
    })
  if(only != null) { (cases[only.substringBefore('@')] ?: error("unknown r10m1 case $only"))(); println("PASS r10m1:$only"); return }
  for(case in cases.values) case()
  println("PASS stopped before an answer that says the motion goes on (R10-m1): a loop whose 202 is on its way, a wait that runs out, an answer held back for a newer command and one waiting for the worker, " +
    "each with a stop at the robot, the user's and the model's: one answer, ROBOT_STOPPED worded as that stop, nothing says looping or still executing or promises a later result, " +
    "no late result, no reminder, no new motion; a still executing that arrives after a newer command took the robot ends its call quietly as replaced; " +
    "with no stop both answers and the later late result are unchanged")
}

fun main(args: Array<String>) {
  if(args.isNotEmpty()) {
    for(name in args) when {
      name == "m1" -> sightLoss(); name == "m2" -> gestureEpoch(); name == "m3" -> terminalOutcomes(); name == "m4" -> submissionOrder()
      name == "r2m1" -> replacedTaskPoll(); name == "r3m1" -> cancelledTask(); name.startsWith("r3m1:") -> cancelledTask(name.substringAfter(':'))
      name == "r4m1" -> cancelledBeforeItsAnswer(); name.startsWith("r4m1:") -> cancelledBeforeItsAnswer(name.substringAfter(':'))
      name == "r4m2" -> completionAfterReplacement(); name.startsWith("r4m2:") -> completionAfterReplacement(name.substringAfter(':'))
      name == "r5m1" -> answeredWhileRunning(); name.startsWith("r5m1:") -> answeredWhileRunning(name.substringAfter(':'))
      name == "r6m1" -> lateResult(); name.startsWith("r6m1:") -> lateResult(name.substringAfter(':'))
      name == "r8m1" -> stoppedAtRobotInCall(); name.startsWith("r8m1:") -> stoppedAtRobotInCall(name.substringAfter(':'))
      name == "r9m1" -> stoppedAtRobotSeen(); name.startsWith("r9m1:") -> stoppedAtRobotSeen(name.substringAfter(':'))
      name == "r10m1" -> stoppedBeforeRunningAnswer(); name.startsWith("r10m1:") -> stoppedBeforeRunningAnswer(name.substringAfter(':'))
      else -> error("unknown section $name")
    }
    return
  }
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
  // CON579-R5-M1: the command was still waiting on the phone, so there is nothing of its own to stop; a motion that runs is stopped (r3m1 "current").
  check(cancel.link.stops == 0) { "the provider cancelling a command that was not sent yet sends no stop: ${cancel.link.stops}" }
  cancel.runner.run(); cancel.driver.drain()
  check(cancel.link.started.isEmpty() && cancel.link.stops == 0) { "and the command never starts: ${cancel.link.order}" }
  check(cancel.driver.outputFor("c-1") == null && live.none { it is LiveAudioEvent.ToolCancelled }) { "a cancelled robot call is not answered and is not Taku Agent's" }
  cancel.driver.call("c-2", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  cancel.driver.call("c-3", "robot_execute_motion", """{"intent":"turn","angle_deg":-35}""")
  cancel.link.outcome = "preempted"; cancel.runner.tasks.removeFirst()(); cancel.link.outcome = "arrived"
  cancel.runner.run(); cancel.driver.drain()
  check(cancel.driver.outputFor("c-2")!!.getString("outcome") == "preempted" && cancel.driver.outputFor("c-3")!!.getBoolean("ok")) { "both calls are answered" }
  cancel.driver.event(MossWireProtocol.Event.ItemCreated("c-2")); cancel.driver.event(MossWireProtocol.Event.ItemCreated("c-3"))
  check(cancel.driver.responseCreates("c-2") == 0 && cancel.driver.responseCreates("c-3") == 1) { "only the newer command asks the model to continue" }
  cancel.driver.event(MossWireProtocol.Event.ToolCancelRequested("c-2", "task", 1, "superseded"))
  check(cancel.link.stops == 0) { "cancelling an already replaced call does not stop the new motion" }
  // A motion that runs at the gateway, followed by its call: the provider's cancel stops it.
  val running = driver(); running.driver.say("往前走")
  val polling = java.util.concurrent.CountDownLatch(1); val pollEnds = java.util.concurrent.CountDownLatch(1)
  running.link.poll = { polling.countDown(); check(pollEnds.await(5, java.util.concurrent.TimeUnit.SECONDS)); null }
  running.driver.call("c-run", "robot_execute_motion", """{"intent":"drive","distance_cm":100}""")
  val walkThread = Thread(running.runner.tasks.removeFirst()).apply { isDaemon = true; start() }
  check(polling.await(5, java.util.concurrent.TimeUnit.SECONDS) && running.link.started.size == 1) { "fixture: the walk runs and is followed" }
  running.driver.event(MossWireProtocol.Event.ToolCancelRequested("c-run", "task", 1, "cancelled"))
  check(running.link.stops == 1) { "the provider cancelling a running motion stops the robot: ${running.link.stops}" }
  pollEnds.countDown(); walkThread.join(5_000); check(!walkThread.isAlive) { "the walk's thread ended" }; running.driver.drain()
  check(running.driver.outputFor("c-run") == null && running.link.stops == 1) { "and it is not answered" }
  repeat(RobotFastPath.PENDING_MAX) { cancel.driver.call("many-$it", "robot_gesture", """{"gesture":"nod"}""") }
  cancel.driver.call("many-over", "robot_gesture", """{"gesture":"nod"}"""); cancel.driver.drain()
  check(cancel.driver.outputFor("many-over")!!.getString("code") == RobotCodes.REJECTED && cancel.runner.tasks.size == RobotFastPath.PENDING_MAX) { "pending robot calls are bounded" }
  println("PASS cancel and preemption: cancel_requested stops the running motion and only drops a command that was not sent yet; a replaced call is answered quietly; pending calls are bounded")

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
  check(loop.driver.fast().moving()) { "the answered loop holds the robot: it counts as moving before any heartbeat reported it" }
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
  sightLoss(); gestureEpoch(); terminalOutcomes(); submissionOrder(); replacedTaskPoll(); cancelledTask()
  cancelledBeforeItsAnswer(); completionAfterReplacement(); answeredWhileRunning(); lateResult(); stoppedAtRobotInCall(); stoppedAtRobotSeen(); stoppedBeforeRunningAnswer()
  println("PASS MossLiveRobotTest")
}
