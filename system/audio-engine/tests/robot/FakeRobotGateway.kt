// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * Host-test stand-in for the robot gateway (`taku-robot/1`): the routes, the bearer check, the stop
 * epoch fence, task preemption and long-polling, enough to exercise RobotControlBridge. It moves
 * nothing; a task simply finishes [taskMs] after it started unless a stop or a newer task ends it.
 */
internal class FakeRobotGateway(val token: String) : AutoCloseable {
  class Seen(val method: String, val path: String, val authorization: String?, val body: String)
  private class Task(val id: String, val kind: String, val finishAt: Long) { var outcome: String? = null }
  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
  private val lock = Object()
  private val tasks = LinkedHashMap<String, Task>()
  val seen = java.util.Collections.synchronizedList(ArrayList<Seen>())
  val endpoint get() = "http://127.0.0.1:${server.address.port}"
  var epoch = 3L; var cmdSeq = 17L; var mode = "STAND"; var heartbeats = 0; var stops = 0
  /** How long a task runs, and how it ends when nothing interrupts it. */
  @Volatile var taskMs = 60L
  @Volatile var outcome = "arrived"
  /** Answers every authenticated route with this status instead (e.g. 503). */
  @Volatile var failStatus = 0
  /** Holds every `state` answer back this long, like a gateway that stopped responding. */
  @Volatile var stateDelayMs = 0L
  /** Answers `state` with a body that is not the gateway's. */
  @Volatile var garbage = false
  /** Holds the answer to a read of this task's record back this long (the request has arrived and is counted); [recordDelayReads] reads, then none. */
  @Volatile var recordDelayTask = ""
  @Volatile var recordDelayMs = 0L
  val recordDelayReads = java.util.concurrent.atomic.AtomicInteger(Int.MAX_VALUE)
  /** Reads of task records that arrived, by task id. */
  val recordReads = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
  /** When each heartbeat arrived (`System.nanoTime`), and how long the answers to the next ones are held back (one entry each, then none). */
  val heartbeatAt = java.util.Collections.synchronizedList(ArrayList<Long>())
  val heartbeatDelays = java.util.concurrent.ConcurrentLinkedQueue<Long>()
  /** The next task commands are refused with this status (e.g. 409 `robot_not_ready`); 0 accepts them. */
  @Volatile var refuseTasks = 0
  /** A gesture request that has arrived waits here before it is looked at, like one still on its way while a stop is served. */
  @Volatile var gestureGate: java.util.concurrent.CountDownLatch? = null
  /** Counted down when a gesture request arrived (before [gestureGate]). */
  @Volatile var gestureArrived: java.util.concurrent.CountDownLatch? = null
  /** Gestures really started, in order. */
  val gestures = java.util.Collections.synchronizedList(ArrayList<String>())

  init {
    server.executor = Executors.newCachedThreadPool { Thread(it, "fake-robot-gateway").apply { isDaemon = true } }
    server.createContext("/") { exchange -> runCatching { handle(exchange) }.onFailure { runCatching { exchange.close() } } }
    server.start()
  }
  override fun close() = server.stop(0)

  /** Somebody stops the robot at the robot (its stop button, its dashboard, its watchdog): the stop counter advances, running tasks end, and no `/api/robot/stop` was asked for. */
  fun stopAtRobot(outcome: String = "superseded_by_stop") = synchronized(lock) { epoch++; cmdSeq++; tasks.values.filter { !done(it) }.forEach { it.outcome = outcome }; lock.notifyAll() }

  private fun active(): Task? = tasks.values.lastOrNull { it.outcome == null && System.currentTimeMillis() < it.finishAt }
  private fun state(): JSONObject = synchronized(lock) {
    val running = active()
    JSONObject().put("mozi_mode", mode).put("is_moving", running != null).put("fallen", mode == "FALLEN").put("stop_epoch", epoch)
      .put("cmd_seq", cmdSeq).put("active_motion", JSONObject.NULL).put("active_gesture", JSONObject.NULL).put("vision_only", true)
      .put("nav_status", if(running != null) "moving" else "idle").put("watchdog_armed", heartbeats > 0)
      .put("active_task", running?.let { JSONObject().put("task_id", it.id).put("kind", it.kind).put("status", "running") } ?: JSONObject.NULL)
  }
  private fun done(task: Task): Boolean = task.outcome != null || System.currentTimeMillis() >= task.finishAt
  private fun view(task: Task): JSONObject {
    val finished = done(task)
    val result = task.outcome ?: if(task.kind == "recover") "recovered" else if(task.kind == "play_motion") "finished" else outcome
    return JSONObject().put("task_id", task.id).put("kind", task.kind).put("status", if(finished) "done" else "running")
      .put("outcome", if(finished) result else JSONObject.NULL).put("ok", finished && result in setOf("arrived", "idle", "recovered", "finished"))
      .put("steps_completed", if(finished) 1 else 0).put("steps_total", 1).put("plan_summary", "fake plan").put("state", state())
  }
  private fun reply(exchange: HttpExchange, status: Int, body: JSONObject) {
    val bytes = body.toString().toByteArray()
    exchange.responseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }
  private fun error(exchange: HttpExchange, status: Int, code: String, extra: JSONObject = JSONObject()) =
    reply(exchange, status, extra.put("ok", false).put("error", code))

  private fun handle(exchange: HttpExchange) {
    val path = exchange.requestURI.path
    val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
    val authorization = exchange.requestHeaders.getFirst("Authorization")
    seen.add(Seen(exchange.requestMethod, exchange.requestURI.toString(), authorization, body))
    if(path == "/api/robot/health") return reply(exchange, 200, JSONObject().put("ok", true).put("api", "taku-robot/1").put("robot", "mozi-v1")
      .put("sim", true).put("auth", "bearer").put("watchdog_timeout_s", 2.5))
    if(authorization != "Bearer $token") return error(exchange, 401, "unauthorized")
    if(path == "/api/robot/stop") {
      synchronized(lock) { epoch++; cmdSeq++; stops++; tasks.values.filter { !done(it) }.forEach { it.outcome = "stopped" }; lock.notifyAll() }
      return reply(exchange, 200, JSONObject().put("ok", true).put("action", "stop").put("state", state()))
    }
    if(failStatus != 0) return error(exchange, failStatus, "simulator_not_ready")
    when {
      path == "/api/robot/state" -> {
        if(stateDelayMs > 0) Thread.sleep(stateDelayMs)
        if(garbage) reply(exchange, 200, JSONObject().put("hello", "world")) else reply(exchange, 200, JSONObject().put("ok", true).put("state", state()))
      }
      path == "/api/robot/heartbeat" -> {
        heartbeatAt.add(System.nanoTime()); synchronized(lock) { heartbeats++ }
        heartbeatDelays.poll()?.let { Thread.sleep(it) }
        reply(exchange, 200, JSONObject().put("ok", true).put("state", state()))
      }
      path == "/api/robot/gesture" -> {
        gestureArrived?.countDown()
        gestureGate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
        val request = runCatching { JSONObject(body) }.getOrNull() ?: return error(exchange, 400, "invalid_json")
        // As the real gateway: the epoch is required, strictly an integer, and compared in one step with starting the gesture.
        val expected = request.opt("expected_stop_epoch")
        if(expected !is Int && expected !is Long || (expected as Number).toLong() < 0) return error(exchange, 400, "invalid_argument:expected_stop_epoch")
        val gesture = request.optString("gesture")
        if(gesture.isEmpty()) return error(exchange, 400, "unknown_gesture")
        synchronized(lock) {
          if(expected.toLong() != epoch) return error(exchange, 409, "superseded_by_stop", JSONObject().put("stop_epoch", epoch))
          gestures.add(gesture)
        }
        reply(exchange, 200, JSONObject().put("ok", true).put("gesture", gesture).put("state", state()))
      }
      path in setOf("/api/robot/execute_motion", "/api/robot/recover", "/api/robot/play_motion") -> {
        val request = runCatching { JSONObject(body) }.getOrNull() ?: return error(exchange, 400, "invalid_json")
        val expected = request.opt("expected_stop_epoch")
        if(expected !is Int && expected !is Long || (expected as Number).toLong() < 0) return error(exchange, 400, "invalid_argument:expected_stop_epoch")
        val kind = path.substringAfterLast('/')
        synchronized(lock) {
          if(expected.toLong() != epoch) return error(exchange, 409, "superseded_by_stop", JSONObject().put("stop_epoch", epoch))
          if(kind != "recover" && mode in setOf("DISARM", "ESTOP", "FALLEN", "RECOVER", "NEUTRAL")) return error(exchange, 409, "robot_not_ready:${mode.lowercase()}")
          if(refuseTasks != 0) return error(exchange, refuseTasks, "robot_not_ready:busy")
          if(kind == "execute_motion" && request.optString("intent", "custom") == "custom" && request.optString("instruction").isEmpty())
            return error(exchange, 400, "invalid_argument:instruction")
          tasks.values.filter { !done(it) }.forEach { it.outcome = "preempted" }
          val task = Task("t-%06d".format(tasks.size + 1), kind, System.currentTimeMillis() + taskMs)
          tasks[task.id] = task
          if(kind == "recover") mode = "STAND"
          cmdSeq++
          lock.notifyAll()
          reply(exchange, 202, JSONObject().put("ok", true).put("task_id", task.id).put("stop_epoch", epoch))
        }
      }
      path.startsWith("/api/robot/tasks/") -> {
        val wait = Regex("wait_ms=(\\d+)").find(exchange.requestURI.query.orEmpty())?.groupValues?.get(1)?.toLong() ?: 0L
        val id = path.substringAfterLast('/')
        recordReads.computeIfAbsent(id) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        if(id == recordDelayTask && recordDelayMs > 0 && recordDelayReads.getAndDecrement() > 0) Thread.sleep(recordDelayMs)
        val until = System.currentTimeMillis() + wait.coerceAtMost(15_000L)
        val task = synchronized(lock) {
          val found = tasks[path.substringAfterLast('/')] ?: return error(exchange, 404, "unknown_task")
          while(!done(found) && System.currentTimeMillis() < until) lock.wait((minOf(until, found.finishAt) - System.currentTimeMillis()).coerceIn(1L, 50L))
          found
        }
        reply(exchange, 200, JSONObject().put("ok", true).put("task", view(task)))
      }
      else -> error(exchange, 404, "not_found")
    }
  }
}
