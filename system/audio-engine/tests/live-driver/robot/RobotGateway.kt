// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

// The robot gateway and its runner as every Live driver's robot test scripts them (MOSS-Live, Gemini Live).
// Kept apart from ../fakes, which Live Talk's host tests compile without the engine's robot sources.

/** A scriptable gateway: counts what the driver asked of it and answers from its fields. No network. */
internal class FakeLink : RobotLink {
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
  /** A finished task as the gateway reports it, with the robot state [state] or the current one (a walk's `arrived` left in [nav], as the gateway does). */
  fun finished(taskId: String, outcome: String, state: JSONObject? = null, kind: String? = null) = RobotReply("", JSONObject().put("ok", true).also { if(outcome == "arrived") nav = "arrived" }.put("task", JSONObject()
    .put("task_id", taskId).put("kind", kind ?: started.getOrNull((taskId.removePrefix("t-").toIntOrNull() ?: 0) - 1)?.first ?: "execute_motion")
    .put("status", "done").put("outcome", outcome).put("ok", outcome == "arrived")
    .put("steps_completed", 1).put("steps_total", 1).put("plan_summary", "plan").put("state", state ?: robotState())))
  private var tasks = 0
  /** The gateway's `nav_status`; the watchdog leaves `watchdog_stopped` there, a walk that ran its steps `arrived`. */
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
    // The real gateway leaves a walk's end in nav_status: every later state says `arrived` until the next motion (CON-635).
    if(result == "arrived") nav = "arrived"
    return answer(JSONObject().put("task", JSONObject().put("task_id", taskId).put("kind", kind).put("status", "done").put("outcome", result)
      .put("ok", result in setOf("arrived", "recovered", "finished")).put("steps_completed", 1).put("steps_total", 1).put("plan_summary", "plan").put("state", robotState())))
  }
  override fun close() { closed = true }
}

/** Runs stops at once and keeps tasks until the test runs them, like a motion still under way. No timers, no sleeps. */
internal class ManualRunner : RobotFastPath.Runner {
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

/** CON-635: true when [frame] (a wire frame as sent, nested JSON strings included) tells the model the gateway's `nav_status: arrived`. */
internal fun saysNavArrived(frame: String): Boolean = Regex("""nav_status\\*"\s*:\s*\\*"arrived""").containsMatchIn(frame)
