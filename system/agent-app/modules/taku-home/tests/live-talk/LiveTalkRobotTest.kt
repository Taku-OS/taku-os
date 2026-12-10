// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import org.agentos.agent.home.LiveViewfinderWatch
import org.agentos.agent.home.ScreenState
import org.agentos.audio.AudioClient
import org.json.JSONObject
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private suspend fun LiveTalk.step(name: String) = suspendCoroutine<Any?> { continuation ->
  try {
    val method = javaClass.declaredMethods.single { it.name == name && it.parameterCount == 2 }
    val result = method.apply { isAccessible = true }.invoke(this, field("session")!!, continuation)
    if (result !== COROUTINE_SUSPENDED) continuation.resume(result)
  } catch (failure: java.lang.reflect.InvocationTargetException) { continuation.resumeWithException(failure.targetException) }
}
private fun AudioClient.live(value: JSONObject) = listener.event(JSONObject().put("type", "event").put("data", JSONObject()
  .put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())
private fun AudioClient.respond(id: String, ok: Boolean, code: String? = null, result: JSONObject = JSONObject()) =
  listener.event(JSONObject().put("type", "response").put("id", id).put("ok", ok).apply {
    if (ok) put("result", result) else put("error", JSONObject().put("code", code))
  }.toString())
private fun AudioClient.robot(state: String, reason: String = "", motion: String = "") =
  live(JSONObject().put("kind", "Robot").put("state", state).put("reason", reason).put("motion", motion))
private fun AudioClient.stops() = calls.filter { it.method == "audio.live.robot" }
private fun AudioClient.results() = calls.filter { it.method == "audio.live.result" }
private fun AudioClient.opens() = calls.filter { it.method == "audio.session.open" }

/**
 * One Live Talk against the fake engine; [robotMode] is whether Taku Audio's settings read has the
 * robot enabled (MOSS-Live selected, no capability table: an older Taku Audio), [fallback] its own `robot stop`.
 */
private class Robot(fallback: suspend () -> JSONObject? = { null }, robotMode: suspend () -> Boolean = { false }) {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val states = mutableMapOf<String, JSONObject>()
  val talk = LiveTalk(Context(), scope, delivery, {}, {}, audioSettings = { settings(enabled = robotMode()) }, robotFallback = fallback)
  lateinit var client: AudioClient
  init {
    delivery.onSubmit = { val id = "t-${delivery.submitted.size}"; states[id] = status(id, "running"); LiveReceipt("accepted", id) }
    delivery.onTask = { _, _, id -> states.getValue(id) }
  }
  fun status(id: String, state: String) = JSONObject().put("taskId", id).put("turnId", "turn-$id").put("state", state)
    .put("terminal", state == "completed").put("needsUser", false).put("progress", "Searching")
    .put("reply", if (state == "completed") "Found three coffee shops" else "")
  /** Binds the engine and returns its client; the open request may still be waiting for the robot mode read. */
  fun bind(): AudioClient {
    talk.connect(talk.snapshot!!.sessionId)
    client = AudioClient.latest
    client.listener.connected()
    return client
  }
  fun ready(provider: String = "moss-live"): AudioClient.Call {
    val request = client.opens().last()
    client.respond(request.id, true, result = JSONObject().put("sessionId", "engine").put("profileId", provider))
    client.live(JSONObject().put("kind", "Mic").put("muted", false))
    return request
  }
  fun open(): AudioClient.Call { talk.begin(null); bind(); return ready() }
  fun submit(item: String) {
    client.live(JSONObject().put("kind", "Input").put("itemId", item).put("text", "Find coffee shops").put("final", true))
    client.live(JSONObject().put("kind", "Tool").put("callId", "submit-$item").put("itemId", item).put("action", "submit")
      .put("text", "Find three nearby quiet coffee shops").put("args", "{}"))
  }
  fun close() { talk.close(); scope.cancel() }
}

private fun settings(profile: String = "moss-live", enabled: Any? = true, endpoint: Any? = "http://192.168.1.20:8785", token: Any? = true) =
  JSONObject().put("live", JSONObject().put("profileId", profile).put("robot", JSONObject().put("enabled", enabled)
    .put("endpoint", endpoint).put("tokenConfigured", token).put("tokenMasked", "••••a1b2").put("fps", 4)))

/**
 * Host regression for Live Talk robot mode (CON-579): when robot mode is on the conversation opens
 * with the back camera, the engine's Robot events reach the snapshot, the emergency stop goes to the
 * engine at once and again on close, background and lock, and a moving robot holds announcements.
 * The GUI's and the Agent's stop reports its real outcome and falls back to Taku Audio's own stop.
 * With robot mode off nothing changes. Android, AudioClient and delivery are fakes.
 */
fun main() = runBlocking {
  ScreenState.isUsable = true
  android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE

  // Robot mode is Taku Audio's setting: enabled, endpoint and token set, and a provider that can run it
  // selected. These reads carry no capability table, where that is MOSS-Live (LiveTalkCapabilitiesTest has the table).
  check(LiveRobotMode.active(settings()))
  check(!LiveRobotMode.active(null) && !LiveRobotMode.active(JSONObject()) && !LiveRobotMode.active(JSONObject().put("live", JSONObject().put("profileId", "moss-live"))))
  check(!LiveRobotMode.active(settings(enabled = false)) && !LiveRobotMode.active(settings(enabled = "true")))
  check(!LiveRobotMode.active(settings(endpoint = "")) && !LiveRobotMode.active(settings(endpoint = "  ")) && !LiveRobotMode.active(settings(endpoint = JSONObject.NULL)))
  check(!LiveRobotMode.active(settings(token = false)) && !LiveRobotMode.active(settings(token = JSONObject.NULL)))
  check(!LiveRobotMode.active(settings(profile = "gemini-live")) && !LiveRobotMode.active(settings(profile = "fal-grok")))
  println("PASS robot mode: on only with MOSS-Live selected (no capability table), enabled, an endpoint and a configured token")

  // Robot mode off: the engine default video, no robot in the snapshot, and never a robot IPC.
  val plain = Robot()
  try {
    val request = plain.open()
    check(!request.params.has("video")) { "a plain conversation keeps the engine default: ${request.params}" }
    check(plain.talk.snapshot!!.robot == null && plain.talk.snapshot!!.json().isNull("robot"))
    check(!plain.talk.snapshot!!.robotMode && !plain.talk.snapshot!!.json().getBoolean("robotMode") && plain.talk.snapshot!!.json().isNull("robotStopError"))
    check(!plain.talk.robotStop("app_background", onlyActive = true))
    ScreenState.isUsable = false; plain.talk.refreshLock()
    check(plain.talk.snapshot!!.lockScreenMode)
    ScreenState.isUsable = true; plain.talk.refreshLock()
    // A model that names a robot tool as a taku_agent action gets a refusal, not an error or a task.
    plain.client.live(JSONObject().put("kind", "Input").put("itemId", "a").put("text", "walk forward").put("final", true))
    plain.client.live(JSONObject().put("kind", "Tool").put("callId", "robot-a").put("itemId", "a").put("action", "robot_execute_motion")
      .put("text", "").put("args", JSONObject().put("intent", "drive").put("distance_cm", 50).toString()))
    val refused = plain.client.calls.last { it.method == "audio.live.tool" && it.params.optString("callId") == "robot-a" }
    check(JSONObject(refused.params.getString("result")).getString("state") == "notSent" && plain.delivery.submitted.isEmpty())
    check(plain.talk.snapshot!!.lifecycle == "active") { "a robot tool event must not break the session" }
    plain.talk.close()
    check(plain.client.stops().isEmpty()) { "no robot IPC outside robot mode: ${plain.client.stops()}" }
    println("PASS robot mode off: default video, robot null, no stop on lock, background or close; a stray robot tool is refused")
  } finally { plain.close() }

  // The explicit emergency stop is always forwarded when an engine session exists, even outside robot mode:
  // the engine answers with the truth (ROBOT_DISABLED), which is not shown as a robot state.
  val agent = Robot()
  try {
    agent.open()
    check(agent.talk.robotStop("user"))
    val stop = agent.client.stops().single()
    agent.client.respond(stop.id, false, "ROBOT_DISABLED")
    check(agent.talk.snapshot!!.robot == null && agent.talk.snapshot!!.robotStopError == null && !agent.talk.snapshot!!.robotMode)
    println("PASS explicit stop outside robot mode: forwarded to the engine, its refusal invents no robot state")
  } finally { agent.close() }

  // Robot mode on: the conversation opens with the back camera.
  val robot = Robot { true }
  try {
    val request = robot.open()
    check(request.params.getString("video") == "camera") { request.params.toString() }
    check(robot.talk.snapshot!!.robot == null) { "no robot state before the engine reports one" }
    check(robot.talk.snapshot!!.robotMode && robot.talk.snapshot!!.json().getBoolean("robotMode")) { "robot mode is known before the engine's first report" }
    // The engine's Robot events are the snapshot's robot, as reported.
    robot.client.robot("connecting")
    check(robot.talk.snapshot!!.robot == LiveRobotView("connecting"))
    robot.client.robot("ready")
    robot.client.robot("moving", motion = "robot_execute_motion")
    val view = robot.talk.snapshot!!.json().getJSONObject("robot")
    check(view.getString("state") == "moving" && view.getString("reason") == "" && view.getString("motion") == "robot_execute_motion") { view.toString() }
    val before = robot.talk.snapshot!!.sequence
    robot.client.robot("moving", motion = "robot_execute_motion")
    check(robot.talk.snapshot!!.sequence == before) { "an unchanged robot state is not republished" }
    robot.client.robot("Moving!"); robot.client.robot("")
    check(robot.talk.snapshot!!.robot!!.state == "moving") { "a malformed state is ignored" }
    robot.client.robot("unreachable", reason = "ROBOT_UNREACHABLE")
    check(robot.talk.snapshot!!.robot == LiveRobotView("unreachable", "ROBOT_UNREACHABLE", ""))
    println("PASS robot mode on: opens with video=camera; Robot events become snapshot.robot {state, reason, motion}")

    // The user's own video choice wins over the robot default on the next connection.
    robot.talk.setVideo("screen")
    check(robot.client.calls.last { it.method == "audio.live.video" }.params.getString("source") == "screen")
    robot.client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine").put("kind", "Closed").put("reason", "NETWORK_FAILED")).toString())
    check(robot.talk.snapshot!!.robot == null) { "a closed engine session has no robot link" }
    check(robot.talk.snapshot!!.robotMode && robot.talk.snapshot!!.lifecycle == "disconnected") { "robot mode holds after the connection is lost, where the stop matters: ${robot.talk.snapshot!!.json()}" }
    check(robot.open().params.getString("video") == "screen")
    println("PASS robot mode on: the user's video choice survives a reconnect; a lost connection clears the robot state")
  } finally { robot.close() }

  // Camera is an ordinary source for GUI, Agent and model; a locked phone still refuses it.
  val camera = Robot()
  try {
    camera.open()
    check(LiveTalk.VIDEO_SOURCES == setOf("none", "screen", "camera"))
    camera.talk.setVideo("camera")
    check(camera.client.calls.last { it.method == "audio.live.video" }.params.getString("source") == "camera")
    check(camera.talk.snapshot!!.video == LiveVideoView("camera", phase = "switching"))
    camera.client.live(JSONObject().put("kind", "Video").put("source", "camera").put("active", true))
    check(camera.talk.snapshot!!.video == LiveVideoView("camera", active = true, phase = "active"))
    check(camera.client.calls.last { it.method == "audio.live.context" }.params.getString("text") == "Live video status: the back camera is active.")
    camera.client.live(JSONObject().put("kind", "Video").put("source", "none").put("active", false).put("reason", "CAMERA_UNAVAILABLE"))
    check(camera.talk.snapshot!!.video == LiveVideoView("none", reason = "CAMERA_UNAVAILABLE", phase = "error"))
    camera.client.live(JSONObject().put("kind", "Input").put("itemId", "a").put("text", "look at this").put("final", true))
    camera.client.live(JSONObject().put("kind", "Tool").put("callId", "video-a").put("itemId", "a").put("action", "video")
      .put("text", "").put("args", JSONObject().put("videoSource", "camera").toString()))
    check(camera.client.calls.last { it.method == "audio.live.video" }.params.getString("source") == "camera")
    camera.client.live(JSONObject().put("kind", "Video").put("source", "camera").put("active", true))
    withTimeout(3_000) { while (camera.client.calls.none { it.method == "audio.live.tool" && it.params.optString("callId") == "video-a" }) delay(20) }
    val receipt = JSONObject(camera.client.calls.last { it.method == "audio.live.tool" && it.params.optString("callId") == "video-a" }.params.getString("result"))
    check(receipt.getString("state") == "applied" && receipt.getString("message") == "The back camera is now active and streaming.") { receipt.toString() }
    ScreenState.isUsable = false
    camera.client.live(JSONObject().put("kind", "Input").put("itemId", "b").put("text", "camera again").put("final", true))
    camera.client.live(JSONObject().put("kind", "Tool").put("callId", "video-b").put("itemId", "b").put("action", "video")
      .put("text", "").put("args", JSONObject().put("videoSource", "camera").toString()))
    val locked = JSONObject(camera.client.calls.last { it.method == "audio.live.tool" && it.params.optString("callId") == "video-b" }.params.getString("result"))
    check(locked.getString("code") == "UNLOCK_REQUIRED")
    ScreenState.isUsable = true
    println("PASS camera source: setVideo and the model's video tool accept camera, report its real state, and stay locked out by keyguard")
  } finally { ScreenState.isUsable = true; camera.close() }

  // A locked fresh entry and a wake attach never ask for video, robot mode or not.
  val lockedEntry = Robot { true }
  try {
    ScreenState.isUsable = false
    lockedEntry.talk.begin(null); lockedEntry.bind()
    check(lockedEntry.client.opens().single().params.getString("video") == "none")
    lockedEntry.talk.close()
    lockedEntry.talk.begin(null)
    lockedEntry.talk.connect(lockedEntry.talk.snapshot!!.sessionId, attachTo = "audio-7")
    AudioClient.latest.listener.connected()
    check(AudioClient.latest.opens().isEmpty() && AudioClient.latest.calls.single { it.method == "audio.session.attach" }.params.length() == 1)
    println("PASS robot mode on: a locked entry opens with video=none and a wake attach requests no video")
  } finally { ScreenState.isUsable = true; lockedEntry.close() }

  // The open waits for a slow robot mode read, and stops waiting after 1.5 s.
  val gate = CompletableDeferred<Boolean>()
  val slow = Robot { gate.await() }
  try {
    slow.talk.begin(null); slow.bind()
    check(slow.client.opens().isEmpty()) { "the open waits for the robot mode read" }
    slow.client.listener.connected()
    gate.complete(true)
    check(slow.client.opens().single().params.getString("video") == "camera")
    println("PASS robot mode read: the engine open waits for it and then opens once with the camera, even if the bind is reported twice")
  } finally { slow.close() }
  val never = Robot { awaitCancellation() }
  try {
    never.talk.begin(null); never.bind()
    check(never.client.opens().isEmpty())
    withTimeout(4_000) { while (never.client.opens().isEmpty()) delay(20) }
    check(!never.client.opens().single().params.has("video")) { "an unanswered read keeps the default video" }
    println("PASS robot mode read: an unanswered read delays the open by at most 1.5 s and keeps the default video")
  } finally { never.close() }
  val failing = Robot { throw IllegalStateException("Taku Audio is not installed") }
  try {
    check(!failing.open().params.has("video"))
    println("PASS robot mode read: a failed read is robot mode off")
  } finally { failing.close() }

  // E-Stop: one IPC, at once, whatever the conversation is doing; a refusal is shown with the engine's code.
  val stop = Robot { true }
  try {
    stop.open()
    stop.client.robot("moving", motion = "robot_execute_motion")
    // A command waiting in the work queue, a muted microphone and a locked phone do not delay it.
    stop.submit("a")
    stop.talk.setMuted(true)
    ScreenState.isUsable = false
    val sent = stop.client.calls.size
    check(stop.talk.robotStop("user"))
    val call = stop.client.calls[sent]
    check(call.method == "audio.live.robot" && call.params.getString("sessionId") == "engine" &&
      call.params.getString("action") == "stop" && call.params.getString("reason") == "user" && call.params.length() == 3) { call.toString() }
    stop.client.respond(call.id, true)
    check(stop.talk.snapshot!!.robot == LiveRobotView("moving", "", "robot_execute_motion")) { "only the engine's Robot event changes the state" }
    stop.client.robot("stopped", reason = "ROBOT_STOPPED")
    check(stop.talk.snapshot!!.robot == LiveRobotView("stopped", "ROBOT_STOPPED", ""))
    check(stop.talk.robotStop("locked"))
    stop.client.respond(stop.client.stops().last().id, false, "INPUT_CLOSED")
    check(stop.talk.snapshot!!.robot == LiveRobotView("stopped", "ROBOT_STOPPED", "") && stop.talk.snapshot!!.robotStopError == "INPUT_CLOSED") {
      "a refused stop is kept beside the robot state, not written into it: ${stop.talk.snapshot!!.json()}" }
    check(runCatching { stop.talk.robotStop("Not A Reason") }.isFailure)
    println("PASS E-Stop: audio.live.robot {sessionId, action=stop, reason} leaves at once while muted, locked and with queued work; a refusal is shown")
  } finally { ScreenState.isUsable = true; stop.close() }

  // Lock, background and close each stop the robot from this side too.
  val lifecycle = Robot { true }
  try {
    lifecycle.open()
    lifecycle.client.robot("moving", motion = "robot_play_motion")
    ScreenState.isUsable = false
    lifecycle.talk.refreshLock(); lifecycle.talk.refreshLock()
    check(lifecycle.client.stops().map { it.params.getString("reason") } == listOf("locked")) { "one stop per lock: ${lifecycle.client.stops()}" }
    ScreenState.isUsable = true; lifecycle.talk.refreshLock()
    ScreenState.isUsable = false; lifecycle.talk.refreshLock()
    check(lifecycle.client.stops().map { it.params.getString("reason") } == listOf("locked", "locked"))
    ScreenState.isUsable = true; lifecycle.talk.refreshLock()
    check(lifecycle.talk.robotStop("app_background", onlyActive = true))
    check(lifecycle.client.stops().last().params.getString("reason") == "app_background")
    val before = lifecycle.client.calls.size
    lifecycle.talk.close()
    check(lifecycle.client.calls[before].let { it.method == "audio.live.robot" && it.params.getString("reason") == "live_closed" }) { "the stop precedes the close" }
    check(lifecycle.client.closed && lifecycle.talk.snapshot!!.robot == null && lifecycle.talk.snapshot!!.lifecycle == "closed")
    check(!lifecycle.talk.snapshot!!.robotMode) { "a closed conversation is not in robot mode" }
    // The session is gone: a late press or lifecycle stop is harmless and sends nothing.
    check(!lifecycle.talk.robotStop("user") && !lifecycle.talk.robotStop("app_background", onlyActive = true))
    lifecycle.talk.refreshLock(); lifecycle.talk.close()
    check(lifecycle.client.stops().size == 4)
    println("PASS robot lifecycle: lock (once per lock), background and close each send a stop; after close nothing is sent")
  } finally { ScreenState.isUsable = true; lifecycle.close() }

  // Robot mode read on, engine not reporting yet (no Robot event): the stops still go out.
  val silent = Robot { true }
  try {
    silent.open()
    ScreenState.isUsable = false; silent.talk.refreshLock(); ScreenState.isUsable = true
    silent.talk.close()
    check(silent.client.stops().map { it.params.getString("reason") } == listOf("locked", "live_closed"))
    println("PASS robot lifecycle: stops are sent in robot mode even before the engine's first Robot event")
  } finally { ScreenState.isUsable = true; silent.close() }

  // A conversation still handing off or connecting has no engine session: nothing to send, nothing thrown.
  val early = Robot { true }
  try {
    early.talk.begin(null, handoff = true)
    check(!early.talk.robotStop("user"))
    early.talk.close()
    println("PASS E-Stop before an engine session exists: returns false so the caller falls back to Taku Audio's own stop")
  } finally { early.close() }

  // A moving robot is the model's turn still running: a finished task is not announced over it, the
  // response watch does not give up on it, and afterwards the model's reaction comes first.
  val moving = Robot { true }
  val control = Robot()
  try {
    for (side in listOf(moving, control)) {
      side.open()
      side.submit("a"); side.talk.step("observe")
      side.states["t-1"] = side.status("t-1", "completed")
    }
    moving.client.robot("ready")
    // The user asks for a move; the robot tool runs in the engine, so no Tool event and no reply follow.
    for (side in listOf(moving, control)) {
      side.client.live(JSONObject().put("kind", "Speech").put("active", true))
      side.client.live(JSONObject().put("kind", "Speech").put("active", false))
    }
    moving.client.robot("moving", motion = "robot_execute_motion")
    for (side in listOf(moving, control)) side.talk.step("observe")
    check(moving.client.results().isEmpty() && control.client.results().isEmpty()) { "nothing is announced while a reply is awaited" }
    delay(8_600)
    check(control.client.results().size == 1) { "without a robot the response watch gives up after its grace: ${control.client.results().size}" }
    check(moving.client.results().isEmpty()) { "a moving robot holds the announcement past the response grace" }
    check(moving.talk.snapshot!!.standby == "active" && moving.client.calls.none { it.method == "audio.live.standby" }) { "Live Talk never asks for standby by itself" }
    // The motion ends: its result goes to the model, whose reaction is awaited before the announcement.
    moving.client.robot("ready")
    moving.talk.step("observe")
    check(moving.client.results().isEmpty()) { "the model reacts to the motion result first" }
    moving.client.live(JSONObject().put("kind", "Playback").put("responseId", "r1").put("state", "speaking"))
    moving.client.live(JSONObject().put("kind", "Playback").put("responseId", "r1").put("state", "stopped"))
    check(moving.client.results().single().params.getString("text") == "Found three coffee shops")
    println("PASS moving robot: announcements wait through the motion and the model's reaction; without a robot the 8 s grace is unchanged")
  } finally { moving.close(); control.close() }

  // A motion reported for longer than the provider waits for a tool call no longer holds anything.
  val stuck = Robot { true }
  try {
    stuck.open()
    stuck.submit("a"); stuck.talk.step("observe")
    stuck.states["t-1"] = stuck.status("t-1", "completed")
    stuck.client.robot("moving", motion = "robot_play_motion")
    stuck.talk.step("observe")
    check(stuck.client.results().isEmpty())
    SystemClock.now += 121_000L
    stuck.talk.step("observe")
    check(stuck.client.results().size == 1) { "a 120 s old motion report releases announcements" }
    println("PASS moving robot: a motion reported for over 120 s (a looping motion) stops holding announcements")
  } finally { stuck.close() }

  // B1: robot mode is part of the snapshot for the whole conversation, so the E-Stop button stays while
  // connecting, reconnecting, disconnected and failed, where the engine reports no robot link.
  var modeOn = true
  val mode = Robot { modeOn }
  try {
    mode.talk.begin(null)
    check(mode.talk.snapshot!!.robotMode && mode.talk.snapshot!!.lifecycle == "connecting" && mode.talk.snapshot!!.robot == null) { "known while connecting" }
    mode.bind(); mode.ready()
    mode.client.robot("moving", motion = "robot_execute_motion")
    mode.client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine").put("kind", "Closed").put("reason", "PROVIDER_PROTOCOL_ERROR")).toString())
    check(mode.talk.snapshot!!.lifecycle == "failed" && mode.talk.snapshot!!.robot == null && mode.talk.snapshot!!.robotMode) { "robot mode holds after a failure: ${mode.talk.snapshot!!.json()}" }
    // B3: the camera default is this entry's read, not a remembered choice. Robot mode was turned off
    // meanwhile: the reused conversation reconnects with the engine default and without robot mode.
    modeOn = false
    mode.talk.begin(null)
    check(!mode.talk.snapshot!!.robotMode) { "the next entry's read replaces the last" }
    mode.bind()
    check(!mode.client.opens().last().params.has("video")) { "robot mode off must not reopen the camera: ${mode.client.opens().last().params}" }
    mode.ready()
    // The engine is the other source: a robot link it reports means robot mode, whatever the read said.
    mode.client.robot("ready")
    check(mode.talk.snapshot!!.robotMode)
    println("PASS robot mode in the snapshot: on from the entry's read through reconnects and failures; the camera default is recomputed per entry")
  } finally { mode.close() }
  // B3: an explicit choice is still kept, including `none`.
  val chosen = Robot { true }
  try {
    chosen.open(); chosen.talk.setVideo("none")
    chosen.client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine").put("kind", "Closed").put("reason", "PROVIDER_PROTOCOL_ERROR")).toString())
    chosen.talk.begin(null); chosen.bind()
    check(chosen.client.opens().last().params.getString("video") == "none")
    println("PASS robot mode on: turning video off is the user's choice and survives the next entry")
  } finally { chosen.close() }

  // B4 + B5: the GUI's and the Agent's stop returns its real outcome and is never refused for bookkeeping.
  var fallbacks = 0
  var answer: JSONObject? = JSONObject().put("ok", true).put("result", JSONObject().put("action", "stop").put("state", JSONObject().put("mozi_mode", "STAND")))
  val estop = Robot({ fallbacks++; answer }) { true }
  try {
    // No conversation at all: Taku Audio's own stop is asked.
    check(estop.talk.stopRobot("anything") == LiveRobotStop("provider", answer!!.getJSONObject("result").getJSONObject("state")) && fallbacks == 1) { "no session still stops" }
    estop.open()
    estop.client.robot("moving", motion = "robot_execute_motion")
    val id = estop.talk.snapshot!!.sessionId
    // The engine session takes it: no second stop is sent.
    for (named in listOf(id, null)) {
      val sent = async(Dispatchers.Unconfined) { estop.talk.stopRobot(named) }
      val call = estop.client.stops().last()
      check(call.params.getString("reason") == "user" && !sent.isCompleted) { "the stop leaves at once and its answer is awaited" }
      estop.client.respond(call.id, true)
      check(sent.await().let { it.via == "session" && it.json().let { json -> json.getBoolean("ok") && json.getString("via") == "session" && json.isNull("state") } } && fallbacks == 1)
    }
    check(estop.client.stops().size == 2 && estop.talk.snapshot!!.robotStopError == null)
    // A stale session id is no reason to refuse: nothing goes to the wrong engine session, Taku Audio stops the robot.
    check(estop.talk.stopRobot("stale").via == "provider" && fallbacks == 2 && estop.client.stops().size == 2)
    // The engine session refuses (any code): Taku Audio's own stop is tried and its answer returned.
    val relayed = async(Dispatchers.Unconfined) { estop.talk.stopRobot(id) }
    estop.client.respond(estop.client.stops().last().id, false, "INPUT_CLOSED")
    check(relayed.await().via == "provider" && fallbacks == 3 && estop.talk.snapshot!!.robotStopError == null)
    // Neither got through: the caller gets the real code and the snapshot shows the failed stop beside "moving".
    answer = JSONObject().put("ok", false).put("code", "ROBOT_UNREACHABLE").put("message", "The robot gateway did not answer")
    val failed = async(Dispatchers.Unconfined) { runCatching { estop.talk.stopRobot(id) }.exceptionOrNull() }
    estop.client.respond(estop.client.stops().last().id, false, "ROBOT_UNREACHABLE")
    val failure = failed.await() as? AssistantException
    check(failure?.code == "ROBOT_UNREACHABLE" && failure.message == "The robot gateway did not answer" && fallbacks == 4) { "$failure" }
    check(estop.talk.snapshot!!.robot == LiveRobotView("moving", "", "robot_execute_motion") && estop.talk.snapshot!!.robotStopError == "ROBOT_UNREACHABLE" &&
      estop.talk.snapshot!!.json().getString("robotStopError") == "ROBOT_UNREACHABLE") { estop.talk.snapshot!!.json().toString() }
    // The same state reported again does not hide the failure; `stopped` (or another state) does.
    estop.client.robot("moving", motion = "robot_play_motion")
    check(estop.talk.snapshot!!.robotStopError == "ROBOT_UNREACHABLE")
    estop.client.robot("stopped", reason = "ROBOT_STOPPED")
    check(estop.talk.snapshot!!.robotStopError == null)
    // Taku Audio does not answer at all: an honest ENGINE_UNAVAILABLE, never a success.
    answer = null
    val unanswered = runCatching { estop.talk.stopRobot("stale") }.exceptionOrNull() as? AssistantException
    check(unanswered?.code == "ENGINE_UNAVAILABLE" && estop.talk.snapshot!!.robotStopError == "ENGINE_UNAVAILABLE") { "$unanswered" }
    // The next stop that gets through clears it.
    val cleared = async(Dispatchers.Unconfined) { estop.talk.stopRobot(null) }
    estop.client.respond(estop.client.stops().last().id, true)
    check(cleared.await().via == "session" && estop.talk.snapshot!!.robotStopError == null)
    // An engine that does not answer the stop in time is not waited for: Taku Audio's own stop goes out after 1.5 s.
    answer = JSONObject().put("ok", true).put("result", JSONObject().put("action", "stop"))
    val before = fallbacks
    check(withTimeout(4_000) { estop.talk.stopRobot(id) } == LiveRobotStop("provider") && fallbacks == before + 1)
    // The connection is lost (no engine session): straight to Taku Audio's own stop.
    estop.client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine").put("kind", "Closed").put("reason", "NETWORK_FAILED")).toString())
    val stops = estop.client.stops().size
    check(estop.talk.stopRobot(id).via == "provider" && fallbacks == before + 2 && estop.client.stops().size == stops)
    println("PASS assistant/live-robot-stop: session stop or Taku Audio's own stop, real outcome and code, never SESSION_CHANGED; a failed stop is in the snapshot")
  } finally { estop.close() }

  // B8: every engine report that the camera is starting or running asks the viewfinder to lend its surface again.
  val finder = Robot()
  try {
    finder.open()
    fun video(source: String, phase: String) = finder.client.live(JSONObject().put("kind", "Video").put("source", source)
      .put("active", phase == "active").put("masked", phase == "masked").put("phase", phase))
    check(finder.talk.snapshot!!.cameraEpoch == 0L && finder.talk.snapshot!!.json().getLong("cameraEpoch") == 0L)
    video("screen", "active"); finder.talk.setVideo("camera")
    check(finder.talk.snapshot!!.cameraEpoch == 0L) { "only the engine's own reports count" }
    video("camera", "switching"); video("camera", "active"); video("camera", "active")
    check(finder.talk.snapshot!!.cameraEpoch == 3L) { "a repeated identical report still counts: ${finder.talk.snapshot!!.cameraEpoch}" }
    video("camera", "masked"); video("none", "off")
    check(finder.talk.snapshot!!.cameraEpoch == 3L && finder.talk.snapshot!!.json().getLong("cameraEpoch") == 3L)
    println("PASS viewfinder: cameraEpoch counts every engine camera switching/active report")
  } finally { finder.close() }
  // B8: a preview the engine dropped without an event is lent again, a bounded number of times.
  val watch = LiveViewfinderWatch()
  check(watch.check(0) == LiveViewfinderWatch.Verdict.KEEP && watch.check(5) == LiveViewfinderWatch.Verdict.KEEP && watch.check(9) == LiveViewfinderWatch.Verdict.KEEP)
  check(List(LiveViewfinderWatch.RETRIES) { watch.check(9) }.all { it == LiveViewfinderWatch.Verdict.REATTACH })
  check(watch.check(9) == LiveViewfinderWatch.Verdict.GIVE_UP && watch.check(9) == LiveViewfinderWatch.Verdict.GIVE_UP) { "it cannot spin" }
  check(watch.check(10) == LiveViewfinderWatch.Verdict.KEEP && watch.check(10) == LiveViewfinderWatch.Verdict.REATTACH) { "a frame starts the count over" }
  watch.reset()
  check(List(LiveViewfinderWatch.RETRIES) { watch.check(10) }.all { it == LiveViewfinderWatch.Verdict.REATTACH } && watch.check(10) == LiveViewfinderWatch.Verdict.GIVE_UP)
  println("PASS viewfinder watch: frames keep the lend, a stall re-attaches ${LiveViewfinderWatch.RETRIES} times, then gives up until asked again")
}
