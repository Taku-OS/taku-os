// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import okhttp3.OkHttpClient
import org.json.JSONObject

/**
 * Cross-repository contract probe: runs the phone's real RobotControlBridge against a running robot
 * gateway (the simulator's `/api/robot/` routes) and prints each answer. Not part of test.sh; it needs a
 * live gateway and it makes the robot walk 30 cm.
 *
 *   java -cp <robot.jar>:<okhttp>:<okio>:<json> org.agentos.audio.RobotContractProbeKt http://127.0.0.1:8785 <token>
 *
 * The token may also come from the ROBOT_API_TOKEN environment variable. It is never printed.
 * Exit code 0 when every step answered as the contract says, 1 otherwise.
 */
fun main(args: Array<String>) {
  val endpoint = args.getOrNull(0) ?: "http://127.0.0.1:8785"
  val token = args.getOrNull(1) ?: System.getenv("ROBOT_API_TOKEN").orEmpty()
  if(token.isEmpty()) { System.err.println("usage: RobotContractProbe <endpoint> <token>   (or set ROBOT_API_TOKEN)"); System.exit(2) }
  val client = OkHttpClient.Builder().build()
  val bridge = RobotControlBridge(client, endpoint, { token })
  var failed = 0
  fun show(step: String, reply: RobotReply, expected: Boolean): RobotReply {
    val text = "${reply.code.ifEmpty { "ok" }} ${reply.error} ${reply.body}".replace(token, "[redacted]")
    println("${if(expected) "PASS" else "FAIL"} $step -> $text")
    if(!expected) failed++
    return reply
  }
  println("probe endpoint=$bridge token=[redacted, ${token.length} chars]")
  val health = bridge.health()
  show("health", health, health.ok && health.body.optString("api") == "taku-robot/1" && health.body.optString("auth") == "bearer")
  val state = bridge.state()
  val epoch = (state.state?.opt("stop_epoch") as? Number)?.toLong()
  show("state", state, state.ok && epoch != null && state.state?.has("mozi_mode") == true)
  val beat = bridge.heartbeat()
  show("heartbeat", beat, beat.ok && beat.state != null)
  val wrong = RobotControlBridge(client, endpoint, { "not-the-token" }).state()
  show("state with a wrong token", wrong, wrong.code == RobotCodes.UNAUTHORIZED)
  if(epoch != null) {
    val stale = bridge.executeMotion(JSONObject().put("intent", "drive").put("distance_cm", 30), epoch + 1000)
    show("execute_motion with a stale epoch", stale, stale.code == RobotCodes.STOPPED && stale.error == "superseded_by_stop")
    // The heartbeat keeps the watchdog fed while the task runs, as Live Talk does.
    val feeding = Thread { while(!Thread.currentThread().isInterrupted) { bridge.heartbeat(); try { Thread.sleep(800) } catch(_: InterruptedException) { break } } }
      .apply { isDaemon = true; start() }
    val started = bridge.executeMotion(JSONObject().put("intent", "drive").put("distance_cm", 30).put("speed", 70), epoch)
    val taskId = started.body.optString("task_id")
    show("execute_motion drive 30 cm", started, started.ok && taskId.isNotEmpty())
    if(taskId.isNotEmpty()) {
      val done = bridge.awaitTask(taskId, 60_000L) { false }
      val task = done.body.optJSONObject("task")
      show("awaitTask $taskId", done, done.ok && task?.optString("status") == "done" && task.has("outcome") && task.optJSONObject("state") != null)
      println("     outcome=${task?.optString("outcome")} ok=${task?.optBoolean("ok")} -> model sees ${MossRobotProtocol.taskResult(MossRobotProtocol.EXECUTE_MOTION, task ?: JSONObject()).output}")
    }
    feeding.interrupt()
  }
  val stop = bridge.stop()
  val after = (stop.state?.opt("stop_epoch") as? Number)?.toLong()
  show("stop", stop, stop.ok && stop.body.optString("action") == "stop" && epoch != null && after != null && after > epoch)
  bridge.close()
  client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll()
  println(if(failed == 0) "PROBE PASSED" else "PROBE FAILED: $failed step(s)")
  System.exit(if(failed == 0) 0 else 1)
}
