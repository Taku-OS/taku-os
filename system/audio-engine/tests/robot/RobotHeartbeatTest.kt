// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private const val TOKEN = "pairing-Token_a1b2-c3d4.e5f6"
/** The gateway's dead-man watchdog (`WATCHDOG_TIMEOUT_S` in the simulator's `virtual_mcu.py`). */
private const val WATCHDOG_MS = 2_500L
/** The largest gap between two heartbeats arriving that these tests accept: two ticks, well inside the watchdog, with room for a loaded host. */
private const val GAP_MAX_MS = 1_700L
private const val DANCE = """{"motion_name":"hiphop_dance","loop":true}"""

/**
 * The production pieces together on the real clock: [RobotFastPath] with [RobotFastPath.Threads] (the
 * real heartbeat ticker, record, task and stop threads) over the real [RobotControlBridge] and OkHttp
 * against [FakeRobotGateway] on loopback. The gateway notes when each heartbeat arrives.
 */
private class Live(val gateway: FakeRobotGateway) {
  val client = OkHttpClient.Builder().build()
  val link = RobotControlBridge(client, gateway.endpoint, { TOKEN })
  val outputs = LinkedBlockingQueue<RobotFastPath.Signal.Output>()
  val lates = LinkedBlockingQueue<RobotFastPath.Signal.Late>()
  /** Every link state published, in order. */
  val states = java.util.Collections.synchronizedList(ArrayList<String>())
  val fast = RobotFastPath(RobotMode(link, 4, RobotFastPath.Threads)) {
    if(it is RobotFastPath.Signal.Output) outputs.add(it) else if(it is RobotFastPath.Signal.Late) lates.add(it) else if(it is RobotFastPath.Signal.State) states.add(it.event.state)
  }
  fun output(id: String): JSONObject = (outputs.poll(5, TimeUnit.SECONDS) ?: error("no answer for $id within 5 s")).also { check(it.callId == id) { "expected $id, got ${it.callId}" } }.result.output
  /** Waits until [done], at most [ms]. */
  fun until(ms: Long, what: String, done: () -> Boolean) {
    val end = System.nanoTime() + ms * 1_000_000
    while(!done()) { check(System.nanoTime() < end) { "not within $ms ms: $what" }; Thread.sleep(5) }
  }
  /** The largest gap, in ms, between heartbeats that arrived at the gateway from [since] (`System.nanoTime`) to now, the wait since the last one included. */
  fun maxGap(since: Long): Long {
    val now = System.nanoTime()
    val at = listOf(since) + synchronized(gateway.heartbeatAt) { gateway.heartbeatAt.filter { it >= since } } + now
    return at.zipWithNext { a, b -> (b - a) / 1_000_000 }.max()
  }
  fun close() { fast.shutdown("test"); Thread.sleep(100); client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
}

/** A looping routine is started and answered; the gateway ends it by itself [ms] later, and heartbeats have been seen. */
private fun Live.loopThatEnds(id: String, ms: Long) {
  gateway.taskMs = ms
  fast.connected()
  until(3_000, "the first heartbeat") { gateway.heartbeats > 0 }
  fast.toolCall(1L, id, MossRobotProtocol.PLAY_MOTION, DANCE)
  check(output(id).optBoolean("looping")) { "fixture: the loop is answered while it runs" }
}

/**
 * CON579-R7-M2. The record of a motion that ended is read beside the heartbeat. A's record is held at
 * the gateway far longer than the watchdog allows; B is accepted meanwhile and must be kept alive.
 */
private fun slowRecordBesideANewTask() {
  val gateway = FakeRobotGateway(TOKEN); val live = Live(gateway)
  try {
    gateway.recordDelayTask = "t-000001"; gateway.recordDelayMs = 10_000L
    live.loopThatEnds("A", 300L)
    live.until(4_000, "A's record is being read") { gateway.recordReads["t-000001"]?.get() == 1 }
    // B: a long motion the gateway accepts while A's record read hangs.
    gateway.taskMs = 60_000L
    val since = System.nanoTime(); val beats = gateway.heartbeats
    live.fast.toolCall(1L, "B", MossRobotProtocol.PLAY_MOTION, DANCE)
    val answer = live.output("B")
    check(answer.optBoolean("looping") && gateway.seen.count { it.path == "/api/robot/play_motion" } == 2) { "fixture: B was accepted while A's record is read: $answer" }
    // Longer than the watchdog, than the old 3.1 s of silence and than the 2 s after which A's read gives up: B must be fed all the while.
    Thread.sleep(3_400)
    val gap = live.maxGap(since); val fed = gateway.heartbeats - beats
    check(gap < GAP_MAX_MS && gap < WATCHDOG_MS) { "heartbeats for B arrive $gap ms apart at most; the watchdog stops it after $WATCHDOG_MS ms" }
    check(fed >= 3) { "B was fed $fed times in 3.4 s" }
    check(gateway.stops == 0 && live.fast.moving() && live.fast.status().state == "moving") { "B runs on: nothing stopped it (${gateway.stops} stops)" }
    // A was replaced at the gateway: its end is nobody's business once its record read has given up.
    check(live.lates.isEmpty() && gateway.recordReads["t-000001"]!!.get() == 1) { "A's late result is dropped once B has the robot, and its record is not asked for again: ${gateway.recordReads}" }
    println("PASS robot heartbeat (R7-M2): A's record read hangs for 10 s, B is accepted and fed every $gap ms at most ($fed heartbeats in 3.4 s, watchdog $WATCHDOG_MS ms); B is not stopped and A's late result is dropped")
  } finally { live.close(); gateway.close() }
}

/** B is refused, so A still holds its end: the read that hung gives up after 2 s, the next one answers, and A's end is told once, from the record. */
private fun slowRecordThenTold() {
  val gateway = FakeRobotGateway(TOKEN); val live = Live(gateway)
  try {
    gateway.recordDelayTask = "t-000001"; gateway.recordDelayMs = 10_000L; gateway.recordDelayReads.set(1)
    live.loopThatEnds("A", 300L)
    live.until(4_000, "A's record is being read") { gateway.recordReads["t-000001"]?.get() == 1 }
    gateway.refuseTasks = 409
    val since = System.nanoTime()
    live.fast.toolCall(1L, "B", MossRobotProtocol.PLAY_MOTION, DANCE)
    check(live.output("B").optString("code") == RobotCodes.NOT_READY) { "fixture: B was refused" }
    val late = live.lates.poll(6, TimeUnit.SECONDS) ?: error("A's late result never came")
    val waited = (System.nanoTime() - since) / 1_000_000
    check(late.result.output.getString("outcome") == "finished" && !late.result.output.has("outcome_source") && late.result.follow == MossRobotProtocol.Follow.None) { "A's end, from its record: ${late.result.output}" }
    check(gateway.recordReads["t-000001"]!!.get() == 2 && waited in 1_000..4_500) { "the hung read gave up at its 2 s limit and the next one answered: ${gateway.recordReads}, $waited ms" }
    Thread.sleep(1_800)
    check(live.lates.isEmpty() && gateway.recordReads["t-000001"]!!.get() == 2) { "told once, and the record is not asked for again" }
    check(live.maxGap(since) < GAP_MAX_MS) { "heartbeats went on all the while: ${live.maxGap(since)} ms" }
    println("PASS robot heartbeat (R7-M2): B refused: A's hung record read gives up after 2 s, the second read tells its end once ($waited ms), heartbeats ${live.maxGap(since)} ms apart at most")
  } finally { live.close(); gateway.close() }
}

/** A stop, or the session closing, while a record read hangs: the read ends by itself, nothing is told and nothing is read again. */
private fun recordReadEnds() {
  for(cut in listOf("stop", "close")) {
    val gateway = FakeRobotGateway(TOKEN); val live = Live(gateway)
    try {
      gateway.recordDelayTask = "t-000001"; gateway.recordDelayMs = 10_000L
      live.loopThatEnds("A", 300L)
      live.until(4_000, "A's record is being read") { gateway.recordReads["t-000001"]?.get() == 1 }
      fun reading() = Thread.getAllStackTraces().keys.any { it.name == "audio-robot-record" && it.isAlive }
      check(reading()) { "fixture: the record is read on its own thread" }
      val began = System.nanoTime()
      if(cut == "stop") live.fast.stop("gui", latch = true) else live.fast.shutdown("test")
      // A read under way gives up with its own 2 s limit at the latest; closing the session cancels the request at once.
      live.until(if(cut == "stop") 2_600 else 700, "$cut: the record thread ends") { !reading() }
      val ended = (System.nanoTime() - began) / 1_000_000
      Thread.sleep(1_000)
      check(live.lates.isEmpty() && gateway.recordReads["t-000001"]!!.get() == 1 && gateway.stops >= 1 && !reading()) { "$cut while the record is read: no late result, no further read: ${gateway.recordReads}" }
      println("PASS robot heartbeat (R7-M2): $cut while a record read hangs: the read ends after $ended ms, no late result, no further read")
    } finally { live.close(); gateway.close() }
  }
}

/** Heartbeats whose answers are slow or never come must not hold back the next ones. */
private fun slowHeartbeatAnswer() {
  val gateway = FakeRobotGateway(TOKEN); val live = Live(gateway)
  try {
    gateway.taskMs = 60_000L
    live.fast.connected()
    live.until(3_000, "the first heartbeat") { gateway.heartbeats > 0 }
    live.fast.toolCall(1L, "B", MossRobotProtocol.PLAY_MOTION, DANCE)
    check(live.output("B").optBoolean("looping")) { "fixture: a motion runs" }
    val since = System.nanoTime(); val beats = gateway.heartbeats
    // The answer to the next heartbeat never comes within the request's 2 s limit, and the one after it takes 1.9 s.
    gateway.heartbeatDelays.add(6_000L); gateway.heartbeatDelays.add(1_900L)
    Thread.sleep(4_200)
    val gap = live.maxGap(since); val fed = gateway.heartbeats - beats
    check(gap < GAP_MAX_MS && gap < WATCHDOG_MS && fed >= 4) { "answers held back for 6 s and 1.9 s: heartbeats arrive $gap ms apart at most ($fed in 4.2 s); the watchdog allows $WATCHDOG_MS ms" }
    check(gateway.stops == 0 && live.fast.moving() && live.fast.status().state == "moving") { "the motion runs on: ${live.fast.status().state}" }
    // The request that gave up after 2 s comes back long after later heartbeats were answered: it says nothing about the link now.
    check("unreachable" !in live.states) { "an answer that a later heartbeat's overtook is dropped, so the link is never reported lost: ${live.states}" }
    println("PASS robot heartbeat (R7-M2): a heartbeat that is never answered and one answered after 1.9 s do not delay the next ones: $gap ms apart at most, $fed in 4.2 s; the late failure is not taken for the link's state")
  } finally { live.close(); gateway.close() }
}

/**
 * CON579-R9-M1 on the production threads. A looping routine runs, answered long ago, and is stopped at the robot. The next
 * heartbeat's answer shows the later stop counter: the motion's end is told once as that stop, robot commands wait for the
 * user, no `/api/robot/stop` is sent for a robot that is stopped already, and heartbeats go on. After the user's next words
 * a command runs under the new counter.
 */
private fun stoppedAtTheRobot() {
  val gateway = FakeRobotGateway(TOKEN); val live = Live(gateway)
  try {
    gateway.taskMs = 60_000L
    live.fast.connected()
    live.until(3_000, "the first heartbeat") { gateway.heartbeats > 0 }
    live.fast.toolCall(1L, "A", MossRobotProtocol.PLAY_MOTION, DANCE)
    check(live.output("A").optBoolean("looping")) { "fixture: a motion runs" }
    Thread.sleep(1_000)
    check(live.lates.isEmpty() && live.fast.moving() && !live.fast.stoppedByUser) { "fixture: it runs on and nothing is told" }
    val since = System.nanoTime(); val before = gateway.epoch
    gateway.stopAtRobot()
    val late = live.lates.poll(3, TimeUnit.SECONDS) ?: error("the stop at the robot was never told")
    val took = (System.nanoTime() - since) / 1_000_000
    check(late.halt && late.aloud && late.result.follow == MossRobotProtocol.Follow.None && late.result.output.let { it.getString("code") == RobotCodes.STOPPED && it.getString("error") == MossRobotProtocol.STOPPED_AT_ROBOT }) {
      "told as a stop made at the robot: ${late.result.output}" }
    check(live.fast.late(late, 0L) && live.fast.stoppedByUser && !live.fast.moving()) { "it may be told, and robot commands wait for the user" }
    live.fast.toolCall(1L, "B", MossRobotProtocol.PLAY_MOTION, DANCE)
    check(live.output("B").let { it.getString("code") == RobotCodes.STOPPED && it.getString("error") == MossRobotProtocol.STOPPED_AT_ROBOT }) { "the model's next command is refused" }
    Thread.sleep(2_600)
    check(gateway.stops == 0 && gateway.epoch == before + 1 && gateway.seen.count { it.path == "/api/robot/play_motion" } == 1) { "the phone sent no stop of its own and started nothing: ${gateway.stops} stops" }
    check(live.maxGap(since) < GAP_MAX_MS && live.lates.isEmpty() && "stopped" in live.states) { "heartbeats go on (${live.maxGap(since)} ms apart at most), nothing more is told, and the link shows stopped: ${live.states}" }
    // The user's next instruction opens the latch; the next command is planned under the counter the stop left.
    live.fast.heard("再跳一次", 0L, final = true)
    live.fast.toolCall(1L, "C", MossRobotProtocol.PLAY_MOTION, DANCE)
    check(live.output("C").optBoolean("looping") && JSONObject(gateway.seen.last { it.path == "/api/robot/play_motion" }.body).getLong("expected_stop_epoch") == before + 1) { "after the user's new words a command runs under the new counter" }
    Thread.sleep(1_800)
    check(gateway.stops == 0 && live.fast.moving() && !live.fast.stoppedByUser && live.lates.isEmpty()) { "and runs on: the counter it was accepted under is not taken for another stop" }
    println("PASS robot heartbeat (R9-M1): a routine stopped at the robot is told as that stop $took ms later by the production heartbeat, robot commands wait for the user, " +
      "the phone sends no stop request (0 in 2.6 s) and keeps its heartbeats (${live.maxGap(since)} ms apart at most); the next command after the user's words runs under the new counter")
  } finally { live.close(); gateway.close() }
}

/**
 * CON579-R7-M2 on the real clock; see the functions above. Each section has its own gateway and
 * session; the first three run side by side to keep the run short, the last one alone because it
 * looks for the record thread by name. `RobotHeartbeatTestKt <name>` runs one of `record`, `told`,
 * `heartbeat`, `atRobot`, `ends`.
 */
fun main(args: Array<String>) {
  val all = linkedMapOf("record" to ::slowRecordBesideANewTask, "told" to ::slowRecordThenTold, "heartbeat" to ::slowHeartbeatAnswer, "atRobot" to ::stoppedAtTheRobot, "ends" to ::recordReadEnds)
  val failed = java.util.concurrent.atomic.AtomicReference<Throwable>()
  fun run(name: String) { try { (all[name] ?: error("unknown section $name"))() } catch(error: Throwable) { failed.compareAndSet(null, error); error.printStackTrace() } }
  val names = args.ifEmpty { all.keys.toTypedArray() }
  names.filter { it != "ends" }.map { name -> Thread { run(name) }.apply { start() } }.forEach { it.join() }
  if("ends" in names) run("ends")
  System.exit(if(failed.get() == null) 0 else 1)
}
