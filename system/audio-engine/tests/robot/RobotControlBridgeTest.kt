// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val TOKEN = "pairing-Token_a1b2-c3d4.e5f6"

/** Everything the bridge handed back in this run; none of it may ever contain the token. */
private val replies = ArrayList<RobotReply>()
private fun RobotReply.kept(): RobotReply = also { replies.add(it) }

/**
 * RobotControlBridge against a local gateway over the real OkHttp 4.12: every route, where the
 * bearer token goes and where it never goes, the mapping to phone error codes, and a stop that
 * returns while a long-poll is still open.
 */
fun main() {
  // The local gateway keeps a non-daemon thread: a failed check must still end the process.
  try { run() } catch(error: Throwable) { error.printStackTrace(); System.exit(1) }
  System.exit(0)
}

private fun run() {
  val client = OkHttpClient.Builder().build()
  val gateway = FakeRobotGateway(TOKEN)
  val tokenReads = AtomicInteger()
  val bridge = RobotControlBridge(client, gateway.endpoint, { tokenReads.incrementAndGet(); TOKEN })

  // Health is the one route without a token.
  val health = bridge.health().kept()
  check(health.ok && health.body.getString("api") == "taku-robot/1") { "health: $health" }
  check(gateway.seen.single().let { it.path == "/api/robot/health" && it.authorization == null }) { "health must not carry the token" }
  check(tokenReads.get() == 0) { "health must not read the token" }

  // State, heartbeat and stop: authenticated, and each answer carries the robot state.
  val state = bridge.state().kept()
  check(state.ok && state.state!!.getLong("stop_epoch") == 3L && state.state!!.getString("mozi_mode") == "STAND") { "state: $state" }
  check(bridge.heartbeat().kept().ok && gateway.heartbeats == 1) { "heartbeat" }
  val stopped = bridge.stop().kept()
  check(stopped.ok && stopped.body.getString("action") == "stop" && stopped.state!!.getLong("stop_epoch") == 4L && gateway.stops == 1) { "stop: $stopped" }
  check(gateway.seen.drop(1).all { it.authorization == "Bearer $TOKEN" }) { "every robot route but health carries the bearer token" }
  check(tokenReads.get() == 1) { "the token is read once and kept in memory: ${tokenReads.get()}" }
  println("PASS RobotControlBridge: health without a token; state, heartbeat and stop authenticated with real state")

  // execute_motion -> task -> long-poll to its outcome; the body is the caller's fields plus the epoch.
  val started = bridge.executeMotion(JSONObject().put("intent", "drive").put("distance_cm", 30).put("speed", 70), 4L).kept()
  check(started.ok && started.body.getString("task_id") == "t-000001" && started.body.getLong("stop_epoch") == 4L) { "execute_motion: $started" }
  val sent = JSONObject(gateway.seen.last { it.path == "/api/robot/execute_motion" }.body)
  check(sent.keySet() == setOf("intent", "distance_cm", "speed", "expected_stop_epoch") && sent.get("expected_stop_epoch") == 4) { "execute body: $sent" }
  val finished = bridge.awaitTask("t-000001", 5_000L) { false }.kept()
  val task = finished.body.getJSONObject("task")
  check(finished.ok && task.getString("status") == "done" && task.getString("outcome") == "arrived" && task.getBoolean("ok")) { "task: $finished" }
  check(finished.state!!.getString("mozi_mode") == "STAND") { "the task carries the state" }
  check(gateway.seen.last().path.startsWith("/api/robot/tasks/t-000001?wait_ms=")) { "long-poll route: ${gateway.seen.last().path}" }
  // recover, play_motion and gesture.
  gateway.mode = "FALLEN"
  val recover = bridge.recover(4L).kept()
  check(recover.ok && bridge.awaitTask(recover.body.getString("task_id"), 5_000L) { false }.kept().body.getJSONObject("task").getString("outcome") == "recovered") { "recover" }
  check(JSONObject(gateway.seen.last { it.path == "/api/robot/recover" }.body).keySet() == setOf("expected_stop_epoch")) { "recover body" }
  val play = bridge.playMotion(JSONObject().put("motion_name", "hiphop_dance").put("loop", false), 4L).kept()
  check(play.ok && bridge.awaitTask(play.body.getString("task_id"), 5_000L) { false }.kept().body.getJSONObject("task").getString("outcome") == "finished") { "play_motion" }
  val gesture = bridge.gesture(JSONObject().put("gesture", "wave").put("duration_s", 2.6), 4L).kept()
  check(gesture.ok && gesture.body.getString("gesture") == "wave" && gesture.state != null) { "gesture: $gesture" }
  val waved = JSONObject(gateway.seen.last { it.path == "/api/robot/gesture" }.body)
  check(waved.keySet() == setOf("gesture", "duration_s", "expected_stop_epoch") && waved.get("expected_stop_epoch") == 4) { "gesture body carries the epoch: $waved" }
  // CON579-R1-M2: a gesture sent before a stop reaches the gateway after it. The request is already
  // at the gateway when the stop is confirmed on its own connection; released afterwards it must be refused.
  val gesturesBefore = gateway.gestures.size
  val staleEpoch = gateway.epoch
  gateway.gestureArrived = java.util.concurrent.CountDownLatch(1); gateway.gestureGate = java.util.concurrent.CountDownLatch(1)
  val lateGesture = AtomicReference<RobotReply>()
  val waver = Thread { lateGesture.set(bridge.gesture(JSONObject().put("gesture", "wave"), staleEpoch)) }.apply { start() }
  check(gateway.gestureArrived!!.await(3, java.util.concurrent.TimeUnit.SECONDS)) { "fixture: the gesture request is at the gateway" }
  val stopFirst = bridge.stop().kept()
  check(stopFirst.ok && gateway.epoch == staleEpoch + 1) { "the stop is confirmed while the gesture is still on its way: $stopFirst" }
  gateway.gestureGate!!.countDown(); waver.join(5_000)
  gateway.gestureGate = null; gateway.gestureArrived = null
  val refusedGesture = lateGesture.get().kept()
  check(refusedGesture.code == RobotCodes.STOPPED && refusedGesture.error == "superseded_by_stop" && refusedGesture.body.getLong("stop_epoch") == staleEpoch + 1) { "409 superseded_by_stop -> ROBOT_STOPPED: $refusedGesture" }
  check(gateway.gestures.size == gesturesBefore) { "the late gesture never started: ${gateway.gestures}" }
  check(bridge.gesture(JSONObject().put("gesture", "nod"), gateway.epoch).kept().ok && gateway.gestures.last() == "nod") { "a new gesture under the new epoch runs" }
  gateway.epoch = 4L
  println("PASS RobotControlBridge gesture epoch: a gesture that reaches the gateway after a confirmed stop is refused as ROBOT_STOPPED and never starts")
  println("PASS RobotControlBridge: execute_motion, recover, play_motion and gesture; a task is long-polled to its real outcome")

  // Error mapping.
  val stale = bridge.executeMotion(JSONObject().put("intent", "drive").put("distance_cm", 30), 1L).kept()
  check(stale.code == RobotCodes.STOPPED && stale.error == "superseded_by_stop" && stale.body.getLong("stop_epoch") == 4L) { "409 superseded: $stale" }
  gateway.mode = "ESTOP"
  val notReady = bridge.executeMotion(JSONObject().put("intent", "drive").put("distance_cm", 30), 4L).kept()
  check(notReady.code == RobotCodes.NOT_READY && notReady.error == "robot_not_ready:estop") { "409 not ready: $notReady" }
  gateway.mode = "STAND"
  val invalid = bridge.executeMotion(JSONObject().put("intent", "custom"), 4L).kept()
  check(invalid.code == RobotCodes.REJECTED && invalid.error == "invalid_argument:instruction") { "400: $invalid" }
  // CON-614: a task the gateway no longer knows is an unknown result, not a refusal; a 4xx refusal stays ROBOT_REJECTED (above).
  check(bridge.awaitTask("t-999999", 1_000L) { false }.kept().let { it.code == RobotCodes.OUTCOME_UNKNOWN && it.error == "unknown_task" }) { "404 unknown task" }
  val asked = gateway.seen.size
  check(bridge.awaitTask("../state", 1_000L) { false }.kept().code == RobotCodes.OUTCOME_UNKNOWN && gateway.seen.size == asked) { "a task id is never a path" }
  gateway.failStatus = 503
  check(bridge.state().kept().let { it.code == RobotCodes.UNREACHABLE && it.error == "simulator_not_ready" }) { "503 -> unreachable" }
  check(bridge.stop().kept().ok) { "stop is answered even when everything else is refused" }
  gateway.failStatus = 0
  gateway.garbage = true
  check(bridge.state().kept().let { it.code == RobotCodes.UNREACHABLE && it.error == "invalid_response" }) { "a 200 that is not the gateway's is not trusted" }
  gateway.garbage = false
  println("PASS RobotControlBridge: 409 superseded -> ROBOT_STOPPED, not ready -> ROBOT_NOT_READY, 4xx -> ROBOT_REJECTED, 5xx -> ROBOT_UNREACHABLE")

  // A wrong token: unauthorized, and the token is read again on the next call (it may have been replaced in settings).
  val wrongReads = AtomicInteger()
  val wrong = RobotControlBridge(client, gateway.endpoint, { wrongReads.incrementAndGet(); "wrong-$TOKEN-wrong" })
  val refused = wrong.state().kept()
  check(refused.code == RobotCodes.UNAUTHORIZED && refused.error == "unauthorized") { "401: $refused" }
  check(wrong.stop().kept().code == RobotCodes.UNAUTHORIZED && wrongReads.get() == 2) { "a refused token is re-read: ${wrongReads.get()}" }
  // No token saved, or one that cannot be a header value: nothing is sent at all.
  val before = gateway.seen.size
  val missing = RobotControlBridge(client, gateway.endpoint, { throw AudioFailure("ROBOT_NOT_CONFIGURED", "no token for $TOKEN") })
  check(missing.heartbeat().kept().let { it.code == RobotCodes.NOT_CONFIGURED && it.error == "ROBOT_NOT_CONFIGURED" }) { "no token" }
  val broken = RobotControlBridge(client, gateway.endpoint, { "$TOKEN with spaces\n" })
  check(broken.stop().kept().let { it.code == RobotCodes.NOT_CONFIGURED && it.error == "INVALID_TOKEN" }) { "unusable token" }
  // An address outside the settings rule is refused here too, before any connection.
  val foreign = RobotControlBridge(client, "http://203.0.113.9:8785", { TOKEN })
  check(foreign.stop().kept().let { it.code == RobotCodes.NOT_CONFIGURED && it.error == "invalid_endpoint" }) { "cleartext to a public host" }
  check(gateway.seen.size == before) { "nothing may be sent without a usable token and address" }
  println("PASS RobotControlBridge: 401 -> ROBOT_UNAUTHORIZED; no request leaves without a usable token and an allowed address")

  // The token can be read ahead of the first request, so a stop never waits for that read.
  val aheadReads = AtomicInteger()
  val ahead = RobotControlBridge(client, gateway.endpoint, { aheadReads.incrementAndGet(); TOKEN })
  val unsent = gateway.seen.size
  ahead.prepare(); ahead.prepare()
  check(aheadReads.get() == 1 && gateway.seen.size == unsent) { "prepare reads the token once and sends nothing: ${aheadReads.get()}" }
  check(ahead.stop().kept().ok && aheadReads.get() == 1 && gateway.seen.last().authorization == "Bearer $TOKEN") { "the stop uses the token already in memory" }
  RobotControlBridge(client, gateway.endpoint, { throw AudioFailure("ROBOT_NOT_CONFIGURED", "none") }).prepare()
  println("PASS RobotControlBridge: prepare reads the token ahead of time; a stop then needs no token read")

  // Nobody listening: unreachable, quickly.
  val closedPort = ServerSocket(0).use { it.localPort }
  val dead = RobotControlBridge(client, "http://127.0.0.1:$closedPort", { TOKEN })
  var began = System.nanoTime()
  val refusedConnection = dead.heartbeat().kept()
  check(refusedConnection.code == RobotCodes.UNREACHABLE && refusedConnection.body.length() == 0) { "connection refused: $refusedConnection" }
  check(dead.stop().kept().code == RobotCodes.UNREACHABLE && dead.executeMotion(JSONObject().put("intent", "drive"), 0L).kept().code == RobotCodes.UNREACHABLE) { "unreachable for every call" }
  check((System.nanoTime() - began) / 1_000_000 < 5_000) { "a refused connection fails fast" }
  // A gateway that accepts and then says nothing: the 2 s call limit ends the wait.
  gateway.stateDelayMs = 6_000L
  began = System.nanoTime()
  check(bridge.state().kept().code == RobotCodes.UNREACHABLE) { "a silent gateway is unreachable" }
  val waited = (System.nanoTime() - began) / 1_000_000
  check(waited in 1_500..3_500) { "state gives up after about 2 s, took $waited ms" }
  gateway.stateDelayMs = 0L
  println("PASS RobotControlBridge: connection refused and a silent gateway -> ROBOT_UNREACHABLE within the short timeouts")

  // Stop while a long-poll is open: it returns at once, on its own connection, and the poll then reports the stop.
  gateway.taskMs = 8_000L
  val epoch = bridge.state().kept().state!!.getLong("stop_epoch")
  val long = bridge.executeMotion(JSONObject().put("intent", "drive").put("distance_cm", 100), epoch).kept()
  check(long.ok) { "long task: $long" }
  val polled = AtomicReference<RobotReply>()
  val polling = CountDownLatch(1)
  val poller = Thread { polling.countDown(); polled.set(bridge.awaitTask(long.body.getString("task_id"), 20_000L) { false }) }.apply { start() }
  polling.await(); Thread.sleep(300)
  check(poller.isAlive && polled.get() == null) { "the long-poll should still be open" }
  began = System.nanoTime()
  val urgent = bridge.stop().kept()
  val stopMs = (System.nanoTime() - began) / 1_000_000
  check(urgent.ok && urgent.state!!.getLong("stop_epoch") == epoch + 1) { "stop during a poll: $urgent" }
  check(stopMs < 1_000) { "stop waited behind the long-poll: $stopMs ms" }
  poller.join(3_000)
  check(!poller.isAlive && polled.get().kept().body.getJSONObject("task").getString("outcome") == "stopped") { "the poll ends with the stop: ${polled.get()}" }
  // A newer task preempts the running one.
  val first = bridge.executeMotion(JSONObject().put("intent", "drive").put("distance_cm", 100), epoch + 1).kept()
  val second = bridge.executeMotion(JSONObject().put("intent", "turn").put("angle_deg", -35), epoch + 1).kept()
  check(bridge.awaitTask(first.body.getString("task_id"), 2_000L) { false }.kept().body.getJSONObject("task").getString("outcome") == "preempted") { "preempted" }
  // awaitTask gives up when asked to, and close() ends a poll in flight.
  began = System.nanoTime()
  val abandoned = bridge.awaitTask(second.body.getString("task_id"), 400L) { false }.kept()
  check(abandoned.ok && abandoned.body.getJSONObject("task").getString("status") == "running" && (System.nanoTime() - began) / 1_000_000 < 2_000) { "budget: $abandoned" }
  // CON579-R7-M2: with no budget, or nobody waiting any more, nothing is sent at all, however slow the gateway is with this task.
  val running = second.body.getString("task_id")
  gateway.recordDelayTask = running; gateway.recordDelayMs = 3_300L
  var requests = gateway.seen.size
  began = System.nanoTime()
  val noBudget = bridge.awaitTask(running, 0L) { false }.kept()
  val gaveUp = bridge.awaitTask(running, 20_000L) { true }.kept()
  val unsentMs = (System.nanoTime() - began) / 1_000_000
  check(noBudget.code == RobotCodes.REJECTED && noBudget.error == "no_budget" && gaveUp.code == RobotCodes.REJECTED && gaveUp.error == "cancelled") { "nothing to wait for: $noBudget $gaveUp" }
  check(unsentMs < 200 && gateway.seen.size == requests) { "a zero budget and a cancelled wait return at once and send nothing: $unsentMs ms, ${gateway.seen.size - requests} requests" }
  // One read of a task's record is a short request, not a long-poll: it gives up with the 2 s limit of a state read ...
  began = System.nanoTime()
  val slowRecord = bridge.task(running).kept()
  val recordMs = (System.nanoTime() - began) / 1_000_000
  check(slowRecord.code == RobotCodes.UNREACHABLE && recordMs in 1_500..2_900) { "a slow record read ends with the short timeout, took $recordMs ms: $slowRecord" }
  check(gateway.seen.last().path == "/api/robot/tasks/$running?wait_ms=0") { "and never asks the gateway to wait: ${gateway.seen.last().path}" }
  // ... and answers at once otherwise, with the task as it is.
  gateway.recordDelayMs = 0L
  began = System.nanoTime()
  val record = bridge.task(running).kept()
  check(record.ok && record.body.getJSONObject("task").getString("status") == "running" && (System.nanoTime() - began) / 1_000_000 < 1_000) { "the record of a running task: $record" }
  check(bridge.task("t-999999").kept().let { it.code == RobotCodes.OUTCOME_UNKNOWN && it.error == "unknown_task" } && bridge.task("../state").kept().code == RobotCodes.OUTCOME_UNKNOWN) { "unknown and malformed ids" }
  // A wait that is cancelled while a poll is open ends with that poll's answer, without another request.
  requests = gateway.seen.size
  val waits = AtomicInteger()
  val cut = bridge.awaitTask(running, 300L) { waits.incrementAndGet() > 1 }.kept()
  check(gateway.seen.size == requests + 1 && cut.ok && cut.body.getJSONObject("task").getString("status") == "running") { "one poll, then cancelled: ${gateway.seen.size - requests} requests, $cut" }
  println("PASS RobotControlBridge record read (R7-M2): no budget or a cancelled wait sends nothing ($unsentMs ms); one read of a task's record has the short timeout ($recordMs ms against a 3.3 s answer)")
  val closing = Thread { polled.set(bridge.awaitTask(second.body.getString("task_id"), 20_000L) { false }) }.apply { start() }
  Thread.sleep(300); bridge.close(); closing.join(3_000)
  check(!closing.isAlive && polled.get().kept().code == RobotCodes.UNREACHABLE) { "close ends the poll: ${polled.get()}" }
  check(bridge.heartbeat().kept().code == RobotCodes.UNREACHABLE && bridge.stop().kept().ok) { "after close only stop still goes out" }
  println("PASS RobotControlBridge: stop returns in $stopMs ms while a long-poll is open; preemption, budget and close end a wait")

  // The token appears in the Authorization header and nowhere else.
  for(reply in replies) check(TOKEN !in reply.toString() && TOKEN !in reply.error && TOKEN !in reply.body.toString()) { "token leaked into a reply" }
  for(link in listOf(bridge, wrong, missing, broken, foreign, dead)) check(TOKEN !in link.toString()) { "token in toString" }
  check(gateway.seen.none { TOKEN in it.path || TOKEN in it.body }) { "token in a URL or a body" }
  check(replies.size > 30) { "replies recorded: ${replies.size}" }
  gateway.close()
  client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll()
  println("PASS RobotControlBridge: the token is only ever an Authorization header (${replies.size} replies checked)")
}
