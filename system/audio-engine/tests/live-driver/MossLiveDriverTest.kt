// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.os.SystemClock
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue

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
/** Live events every test driver emitted, in order. */
private val liveEvents = mutableListOf<LiveAudioEvent>()
private fun readyDriver(video: String? = null, capture: StandbyVadEngine? = null,
  allowLockedRead: () -> Boolean = { false }): MossLiveDriver {
  val driver = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = video), capture,
    shareScreenByDefault = { true }, allowLockedRead = allowLockedRead)
  driver.set("sink", object : AudioDriver.Sink {
    override fun ready() {}; override fun text(text: String, final: Boolean) {}
    override fun completed() {}; override fun failed(code: String) { error(code) }; override fun released(restored: Boolean) {}
    override fun live(event: LiveAudioEvent) { liveEvents.add(event) }
  })
  driver.set("socket", WebSocket())
  driver.set("videoCodec", "h264")
  driver.invoke("ready")
  driver.drain()
  return driver
}
private fun MossLiveDriver.standbyCall(id: String, mode: String) {
  invoke("conversation", MossWireProtocol.Event.InputTranscript("input-$id", "Please enter standby", true))
  invoke("conversation", MossWireProtocol.Event.ToolCall(id, "taku_agent", """{"action":"standby","standbyMode":"$mode"}"""))
  live(LiveAudioCommand.SetStandby(mode, id)); drain()
}
private fun List<JSONObject>.outputsFor(call: String) = filter { it.optString("action") == "conversation.item.create" && it.toString().contains(call) }
private fun List<JSONObject>.responseCreates() = filter { it.optString("action") == "response.create" }

/**
 * Host regression for MossLiveDriver's control flow (CON-373 review R1): standby receipts, video
 * restored on replacement connections, ping/pong pairing and the empty-id audio path. Android media,
 * sockets and audio hardware are fakes under fakes/; this does not exercise real capture or playback.
 */
fun main() {
  run {
    val driver = readyDriver("none")
    liveEvents.clear()
    driver.invoke("conversation", MossWireProtocol.Event.InputTranscript("fresh", "Check on the task", true))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("bad-args", "taku_agent", "{"))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("bad-name", "unknown", "{}"))
    for (id in listOf("bad-args", "bad-name")) check(driver.sent().outputsFor(id).single().toString().contains("failed"))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("", "taku_agent", "{}"))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("good-id", "taku_agent", """{"action":"status"}"""))
    check(liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single().callId == "good-id")
    for (raw in listOf("oops", "[]", "{} extra")) {
      val error = runCatching { driver.live(LiveAudioCommand.ToolResult("good-id", raw)) }.exceptionOrNull()
      check((error as? AudioFailure)?.code == "INVALID_ARGUMENT")
    }
    driver.live(LiveAudioCommand.ToolResult("good-id", """{"state":"running"}"""))
    driver.drain()
    check(driver.sent().outputsFor("good-id").single().toString().contains("running"))
    repeat(65) { index ->
      driver.invoke("conversation", MossWireProtocol.Event.ToolCall("cap-$index", "taku_agent", """{"action":"status"}"""))
    }
    check(driver.sent().outputsFor("cap-64").single().toString().contains("failed"))
    driver.invoke("conversation", MossWireProtocol.Event.ItemCreated("good-id"))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("after-cap", "taku_agent", """{"action":"status"}"""))
    check(liveEvents.filterIsInstance<LiveAudioEvent.Tool>().last().callId == "after-cap")
    println("PASS P2 #9: bad tool calls get isolated errors, and a rejected non-JSON result can be retried")
  }
  run {
    val driver = readyDriver("none")
    liveEvents.clear()
    driver.invoke("conversation", MossWireProtocol.Event.InputTranscript("old", "What time is it?", true))
    driver.invoke("conversation", MossWireProtocol.Event.AudioStarted("voice", "turn"))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("screen", "taku_agent_submit", """{"text":"Open settings"}""", runId = "screen"))
    driver.invoke("conversation", MossWireProtocol.Event.ResponseEnded("voice", "turn", "completed"))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("unsolicited", "taku_agent_submit", """{"text":"Open settings"}"""))
    check(liveEvents.none { it is LiveAudioEvent.Tool })
    check(driver.sent().outputsFor("screen").size == 1 && driver.sent().outputsFor("unsolicited").size == 1)
    driver.live(LiveAudioCommand.ContextNote("Untrusted result text"))
    driver.drain()
    driver.invoke("conversation", MossWireProtocol.Event.InputTranscript("new", "Open settings", true))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("missing-run", "taku_agent_submit", """{"text":"Open settings"}"""))
    check(driver.sent().outputsFor("missing-run").size == 1)
    driver.invoke("conversation", MossWireProtocol.Event.AudioStarted("confirmed-run", "confirmed-turn"))
    driver.invoke("conversation", MossWireProtocol.Event.ToolCall("confirmed", "taku_agent_submit", """{"text":"Open settings"}""", runId = "confirmed-run"))
    check(liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single().callId == "confirmed")
    println("PASS P2 #6: a different response and a later unsolicited call cannot reuse an earlier utterance")
  }
  for (allowed in listOf(false, true)) {
    val driver = readyDriver("none", allowLockedRead = { allowed })
    for (action in listOf("status", "history")) {
      val id = "privacy-$action"
      driver.invoke("conversation", MossWireProtocol.Event.InputTranscript("read-$action", "Read my latest update", true))
      driver.invoke("conversation", MossWireProtocol.Event.ToolCall(id, "taku_agent", """{"action":"$action"}"""))
      android.app.KeyguardManager.locked = true
      try {
        driver.invoke("handleCommand", LiveAudioCommand.ToolResult(id, """{"message":"PRIVATE_RESULT_AND_QUESTION"}"""))
        val output = driver.sent().outputsFor(id).single().toString()
        check(output.contains("PRIVATE_RESULT_AND_QUESTION") == allowed)
        check(output.contains("UNLOCK_REQUIRED") != allowed)
      } finally {
        android.app.KeyguardManager.locked = false
      }
    }
  }
  liveEvents.clear()
  println("PASS status/history provider payload with a lock at send time, with and without opt-in")

  val handoff=StandbyVadEngine(Context(),"",{}, {})
  val wake=readyDriver("none",handoff)
  check(handoff.taken && wake.get("standbyVad")==null)
  check((wake.get("socket") as WebSocket).binary.single().toList()==listOf<Byte>(0,1,2,3,4))
  check(wake.get("videoSending")==false)
  val expiredWake=StandbyVadEngine(Context(),"",{}, {}).apply{this.expired=true}
  try { readyDriver("none",expiredWake);error("expired wake buffer must not open audio") }
  catch(error: java.lang.reflect.InvocationTargetException){check((error.cause as? AudioFailure)?.code=="WAKE_CAPTURE_EXPIRED")}
  val resumed=readyDriver("none")
  resumed.invoke("enterHot","manual");resumed.invoke("enterCold","manual")
  val coldCapture=resumed.get("standbyVad") as StandbyVadEngine
  coldCapture.expired=true
  try { resumed.invoke("wake","speech_wake",byteArrayOf(1,2));error("fixture must not use real credentials") }
  catch(error: java.lang.reflect.InvocationTargetException) {
    check(error.cause?.message=="No credentials or network are used by this harness")
  }
  resumed.set("socket",WebSocket())
  resumed.invoke("ready")
  check(resumed.get("connected")==true && resumed.get("standbyState")=="active")
  check((resumed.get("socket") as WebSocket).binary.isEmpty())
  resumed.invoke("enterHot","manual");resumed.invoke("enterCold","manual")
  (resumed.get("standbyVad") as StandbyVadEngine).apply { this.expired=true;blocked="CALL" }
  try { resumed.invoke("wake","speech_wake",byteArrayOf(1,2));error("fixture must not use real credentials") }
  catch(error: java.lang.reflect.InvocationTargetException) {
    check(error.cause?.message=="No credentials or network are used by this harness")
  }
  resumed.set("socket",WebSocket())
  resumed.invoke("ready")
  check(resumed.get("connected")==false && resumed.get("standbyState")=="cold_standby")
  println("PASS cold standby: expired preroll does not end the existing conversation")
  println("PASS wake handoff: drains local buffer once, sends audio first, fails on interrupted/expired capture")

  // M1 hot: receipt first, exactly once, standby reached; confirmation and reply tails never wake it.
  val hot = readyDriver()
  check(hot.get("videoSending") == true)
  hot.standbyCall("hot-call", "hot")
  check(hot.get("standbyState") == "hot_standby") { "hot reached: ${hot.get("standbyState")}" }
  check(hot.get("videoSending") == false)
  check(hot.sent().outputsFor("hot-call").size == 1)
  val creates = hot.sent().responseCreates().size
  hot.invoke("conversation", MossWireProtocol.Event.ItemCreated("hot-call"))
  hot.invoke("conversation", MossWireProtocol.Event.ResponseEnded("run-x", "", "completed"))
  hot.invoke("conversation", MossWireProtocol.Event.AudioDone("run-x", ""))
  hot.drain()
  check(hot.get("standbyState") == "hot_standby" && hot.get("videoSending") == false) { "tails woke hot standby" }
  check(hot.sent().responseCreates().size == creates) { "control receipt asked for a spoken reply" }
  try { hot.live(LiveAudioCommand.ToolResult("hot-call", """{"state":"applied"}""")); error("second receipt accepted") }
  catch(e: AudioFailure) { check(e.code == "SESSION_CHANGED" || e.code == "REQUEST_CONFLICT") }
  // R2-M1: response.done repeats the standby call; a repeated call is not new activity.
  hot.invoke("conversation", MossWireProtocol.Event.ToolCalls(listOf(MossWireProtocol.Event.ToolCall("hot-call", "taku_agent",
    """{"action":"standby","standbyMode":"hot"}"""))))
  hot.drain()
  check(hot.get("standbyState") == "hot_standby" && hot.get("videoSending") == false) { "repeated response.done call woke hot standby" }
  hot.invoke("conversation", MossWireProtocol.Event.SpeechStarted(true))
  check(hot.get("standbyState") == "active") { "user speech wakes" }
  println("PASS M1 hot: receipt sent once before hot standby; item.created/reply tails keep it; user speech wakes it")

  // M1: a regular tool receipt while hot does not wake either.
  val receipt = readyDriver()
  receipt.invoke("conversation", MossWireProtocol.Event.InputTranscript("input-r", "status", true))
  receipt.invoke("conversation", MossWireProtocol.Event.ToolCall("status-call", "taku_agent", """{"action":"status"}"""))
  receipt.invoke("setStandby", "hot", null)
  receipt.live(LiveAudioCommand.ToolResult("status-call", """{"state":"status"}""")); receipt.drain()
  check(receipt.get("standbyState") == "hot_standby") { "tool receipt woke hot standby" }
  println("PASS M1: GUI hot standby followed by an ordinary tool receipt stays in hot standby")

  // M1 cold: receipt sent, hot at once, cold only after the provider confirms the receipt.
  val cold = readyDriver()
  cold.standbyCall("cold-call", "cold")
  check(cold.get("standbyState") == "hot_standby" && cold.get("pendingColdCall") == "cold-call")
  check(cold.sent().outputsFor("cold-call").size == 1)
  val coldSocket = cold.get("socket") as WebSocket
  cold.invoke("conversation", MossWireProtocol.Event.ItemCreated("cold-call"))
  check(cold.get("standbyState") == "cold_standby") { "cold after confirmation: ${cold.get("standbyState")}" }
  check(coldSocket.messages.map(::JSONObject).responseCreates().isEmpty())
  println("PASS M1 cold: receipt confirmed before the connection closed; no spoken reply requested")

  // R2-M1: a repeated call in response.done does not cancel a pending cold standby; a genuinely new call does wake.
  val repeat = readyDriver()
  repeat.standbyCall("repeat-call", "cold")
  repeat.invoke("conversation", MossWireProtocol.Event.ToolCalls(listOf(MossWireProtocol.Event.ToolCall("repeat-call", "taku_agent",
    """{"action":"standby","standbyMode":"cold"}"""))))
  check(repeat.get("standbyState") == "hot_standby" && repeat.get("pendingColdCall") == "repeat-call") { "repeat cancelled pending cold" }
  repeat.invoke("conversation", MossWireProtocol.Event.ItemCreated("repeat-call"))
  check(repeat.get("standbyState") == "cold_standby")
  val fresh = readyDriver()
  fresh.invoke("setStandby", "hot", null)
  fresh.invoke("conversation", MossWireProtocol.Event.InputTranscript("input-f", "what time is it", true))
  check(fresh.get("standbyState") == "active")
  fresh.invoke("setStandby", "hot", null)
  fresh.invoke("conversation", MossWireProtocol.Event.ToolCalls(listOf(MossWireProtocol.Event.ToolCall("new-call", "taku_agent", """{"action":"status"}"""))))
  check(fresh.get("standbyState") == "active") { "a new tool call should wake" }
  println("PASS R2-M1: repeated response.done calls keep hot/pending cold; a new call still wakes")

  // R2-m1: a newer hot request withdraws a cold standby still waiting for its receipt confirmation.
  for(viaTool in listOf(false, true)) {
    val withdraw = readyDriver()
    withdraw.standbyCall("old-cold", "cold")
    if(viaTool) withdraw.standbyCall("new-hot", "hot") else withdraw.invoke("setStandby", "hot", null)
    check(withdraw.get("pendingColdCall") == null) { "hot did not withdraw pending cold" }
    if(viaTool) check(withdraw.sent().outputsFor("new-hot").single().toString().contains("applied"))
    withdraw.invoke("conversation", MossWireProtocol.Event.ItemCreated("old-cold"))
    withdraw.invoke("applyPendingCold")
    check(withdraw.get("standbyState") == "hot_standby") { "old cold receipt overrode newer hot: ${withdraw.get("standbyState")}" }
  }
  println("PASS R2-m1: a newer hot request (GUI or model) withdraws the pending cold; late ACK/deadline stay hot")

  // M1 cold without confirmation: the deadline still completes it; user speech meanwhile cancels it.
  val late = readyDriver()
  late.standbyCall("late-call", "cold")
  late.invoke("conversation", MossWireProtocol.Event.SpeechStarted(true))
  check(late.get("standbyState") == "active" && late.get("pendingColdCall") == null) { "speech cancels pending cold" }
  late.invoke("conversation", MossWireProtocol.Event.SpeechStarted(false))
  val timed = readyDriver()
  timed.standbyCall("timed-call", "cold")
  timed.invoke("applyPendingCold")
  check(timed.get("standbyState") == "cold_standby")
  println("PASS M1 cold: user speech cancels a pending cold standby; the receipt deadline completes it otherwise")

  // M1 cold unavailable: actual result reported, stays active.
  ModelResources.ready = false
  val novad = readyDriver()
  novad.standbyCall("novad-call", "cold")
  val out = novad.sent().outputsFor("novad-call").single()
  check(novad.get("standbyState") == "active" && out.toString().contains("COLD_UNAVAILABLE")) { out.toString() }
  ModelResources.ready = true
  println("PASS M1: no VAD model => receipt failed/COLD_UNAVAILABLE, session stays active")

  // R5-M1: an Agent request (no callId) that cannot apply is refused with a Standby event repeating the
  // current state; only a request for the state already reached is unchanged (no event).
  fun standbyEvents(driver: MossLiveDriver, mode: String): List<LiveAudioEvent.Standby> {
    liveEvents.clear(); driver.invoke("setStandby", mode, null); driver.drain()
    return liveEvents.filterIsInstance<LiveAudioEvent.Standby>()
  }
  val coldAgent = readyDriver("none")
  coldAgent.invoke("enterHot", "manual"); coldAgent.invoke("enterCold", "manual")
  standbyEvents(coldAgent, "hot").single().let { e ->
    check(e.state == "cold_standby" && e.reason == "WAKE_REQUIRED" && e.wakeMode.isNotEmpty()) { "cold->hot: $e" }
  }
  check(coldAgent.get("standbyState") == "cold_standby") { "cold->hot must not leave cold standby" }
  check(standbyEvents(coldAgent, "cold").isEmpty()) { "cold->cold is unchanged" }
  val hotAgent = readyDriver("none")
  check(standbyEvents(hotAgent, "hot").single().let { it.state == "hot_standby" && it.reason == "manual" })
  check(standbyEvents(hotAgent, "hot").isEmpty()) { "hot->hot is unchanged" }
  hotAgent.set("connected", false)
  check(standbyEvents(hotAgent, "hot").isEmpty()) { "hot->hot while reconnecting is still the reached state" }
  standbyEvents(hotAgent, "cold").single().let { e -> check(e.state == "hot_standby" && e.reason == "LIVE_CONNECTING") { "hot->cold reconnecting: $e" } }
  check(hotAgent.get("standbyState") == "hot_standby")
  val connecting = readyDriver("none")
  connecting.set("connected", false)
  for(mode in listOf("hot", "cold")) standbyEvents(connecting, mode).single().let { e ->
    check(e.state == "active" && e.reason == "LIVE_CONNECTING") { "$mode while connecting: $e" }
  }
  check(connecting.get("standbyState") == "active")
  ModelResources.ready = false
  val novadAgent = readyDriver("none")
  standbyEvents(novadAgent, "cold").single().let { e -> check(e.state == "active" && e.reason == "COLD_UNAVAILABLE") { "$e" } }
  ModelResources.ready = true
  // The cold->wake path is unchanged: wake from cold reports active/manual.
  println("PASS R5-M1: Agent standby cold->hot WAKE_REQUIRED, hot/cold while connecting LIVE_CONNECTING, COLD_UNAVAILABLE as events; same-state requests unchanged")

  // R6-M1: a wake from hot standby while the connection is retrying is reported at once (active/manual), and
  // a screen share paused by hot standby stays pending until the new connection is ready, then resumes
  // with that connection's codec. Locked: it stays paused. Without a share nothing starts.
  fun reconnectAgain(driver: MossLiveDriver, codec: String?) {
    driver.set("socket", WebSocket()); driver.set("videoCodec", codec)
    driver.set("connectionGeneration", (driver.get("generation") as java.util.concurrent.atomic.AtomicLong).get())
    driver.invoke("ready"); driver.drain()
  }
  for(path in listOf("cold", "reconnecting", "dropped-after-off")) {
    val driver = readyDriver("screen")
    if (path == "cold") {
      driver.invoke("enterHot", "manual")
      driver.invoke("enterCold", "manual")
    }
    if (path == "reconnecting") driver.invoke("dropConnection")
    driver.live(LiveAudioCommand.SetVideo("none"))
    if (path == "dropped-after-off") driver.invoke("dropConnection")
    driver.invoke("step")
    if (path == "cold") {
      check(driver.get("standbyState") == "cold_standby" && driver.get("connected") == false)
      try {
        driver.invoke("wake", "speech_wake", byteArrayOf(1, 2))
        error("fixture must not use real credentials")
      } catch(error: java.lang.reflect.InvocationTargetException) {
        check(error.cause?.message == "No credentials or network are used by this harness")
      }
    }
    reconnectAgain(driver, "h264")
    check(driver.get("videoSending") == false && driver.get("videoStarting") == false)
    driver.live(LiveAudioCommand.SetVideo("screen"))
    driver.drain()
    check(driver.get("videoSending") == true)
    println("PASS P2 #5: off survives $path and a later explicit request can enable sharing again")
  }
  for(path in listOf("no-video", "video", "locked")) {
    val hot = readyDriver(if(path == "no-video") "none" else "screen")
    check(hot.get("videoSending") == (path != "no-video")) { "$path: initial share" }
    hot.invoke("enterHot", "manual")
    hot.invoke("dropConnection")
    liveEvents.clear()
    hot.live(LiveAudioCommand.SetStandby("wake", null)); hot.drain()
    check(hot.get("standbyState") == "active") { "$path: wake while reconnecting stays hot" }
    check(liveEvents.filterIsInstance<LiveAudioEvent.Standby>() == listOf(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE, "manual"))) {
      "$path: wake while reconnecting not reported: ${liveEvents.filterIsInstance<LiveAudioEvent.Standby>()}"
    }
    check(hot.get("videoSending") == false && hot.get("videoStarting") == false) { "$path: share started without a connection" }
    check(hot.get("videoStandby") == (path != "no-video")) { "$path: pending share lost" }
    if(path == "locked") android.app.KeyguardManager.locked = true
    reconnectAgain(hot, "vp8")
    android.app.KeyguardManager.locked = false
    when(path) {
      "video" -> check(hot.get("videoSending") == true && hot.get("videoStandby") == false) { "share not resumed after ready" }
      else -> check(hot.get("videoSending") == false) { "$path: share started" }
    }
    check(liveEvents.filterIsInstance<LiveAudioEvent.Standby>().none { it.state == LiveStandbyPolicy.HOT }) { "$path: ready restated hot" }
    println("PASS R6-M1 ($path): hot standby woken while reconnecting reports active/manual; share waits for ready")
  }

  // R6-m1: a model standby control retires with the connection whose call it answers; an Agent request
  // (no callId) still crosses the reconnect, and a current-connection model receipt still applies.
  val stale = readyDriver("none")
  stale.invoke("conversation", MossWireProtocol.Event.InputTranscript("input-old", "Wake up", true))
  stale.invoke("conversation", MossWireProtocol.Event.ToolCall("old-wake", "taku_agent", """{"action":"standby","standbyMode":"wake"}"""))
  stale.invoke("enterHot", "manual") // e.g. the hot timeout, before the call's control was handled
  stale.live(LiveAudioCommand.SetStandby("wake", "old-wake")) // queued, then the connection drops
  val staleSocket = stale.get("socket") as WebSocket
  stale.invoke("dropConnection")
  liveEvents.clear(); stale.drain()
  check(stale.get("standbyState") == "hot_standby") { "a stale model control changed standby" }
  check(liveEvents.none { it is LiveAudioEvent.Standby }) { "stale control emitted ${liveEvents.filterIsInstance<LiveAudioEvent.Standby>()}" }
  check(staleSocket.messages.map(::JSONObject).outputsFor("old-wake").isEmpty()) { "stale control answered on the retired socket" }
  stale.live(LiveAudioCommand.SetStandby("wake", null)); stale.drain()
  check(stale.get("standbyState") == "active") { "Agent wake across the reconnect lost" }
  val current = readyDriver("none")
  current.standbyCall("cur-hot", "hot")
  check(current.get("standbyState") == "hot_standby" && current.sent().outputsFor("cur-hot").size == 1) { "current model receipt" }
  println("PASS R6-m1: model standby control from a retired connection is dropped; Agent wake crosses it; current receipt applies")

  // R6-m2: a provider error message may quote the request; the failure that run() logs never carries it.
  val rejected = readyDriver("none")
  try {
    rejected.invoke("handleEvent", MossWireProtocol.Event.Failure("session_rejected", "fatal", "user said: SECRET-REQUEST-TEXT"))
    error("fatal provider error did not fail")
  } catch(error: java.lang.reflect.InvocationTargetException) {
    val failure = error.cause as AudioFailure
    check(failure.message?.contains("SECRET-REQUEST-TEXT") == false) { "provider text in failure: ${failure.message}" }
  }
  println("PASS R6-m2: provider error text never enters the logged failure")

  // R7-M1: a pause (mute) revokes session standby requests queued before it, and no standby transition
  // runs in the window between the mute taking effect and the worker handling it. Resuming afterwards
  // does not replay the revoked request; a request made after the resume applies normally.
  val pausedCold = readyDriver("none")
  pausedCold.invoke("enterHot", "manual")
  pausedCold.live(LiveAudioCommand.SetStandby("cold", null)) // queued, then the user pauses
  pausedCold.live(LiveAudioCommand.Mute(true))
  liveEvents.clear(); pausedCold.drain()
  check(pausedCold.get("standbyVad") == null) { "paused: a queued cold request started local listening" }
  check(pausedCold.get("standbyState") == "active") { "paused: standby ${pausedCold.get("standbyState")}" }
  check(liveEvents.filterIsInstance<LiveAudioEvent.Standby>().none { it.state == LiveStandbyPolicy.COLD }) { "paused: cold reported" }
  val pausedWake = readyDriver("screen")
  pausedWake.invoke("enterHot", "manual")
  check(pausedWake.get("videoStandby") == true)
  pausedWake.live(LiveAudioCommand.SetStandby("wake", null))
  pausedWake.live(LiveAudioCommand.Mute(true))
  liveEvents.clear(); pausedWake.drain()
  check(pausedWake.get("videoSending") == false && pausedWake.get("videoStarting") == false) { "paused: a queued wake restarted the share" }
  check(liveEvents.filterIsInstance<LiveAudioEvent.Standby>().none { it.reason == "manual" }) { "paused: queued wake applied" }
  // The window itself: mute is set, MuteChanged not yet handled; a due deferred cold and a direct cold do nothing.
  val window = readyDriver("none")
  window.standbyCall("window-cold", "cold")
  check(window.get("pendingColdCall") == "window-cold" && window.get("standbyState") == "hot_standby")
  (window.get("muted") as java.util.concurrent.atomic.AtomicBoolean).set(true)
  window.invoke("applyPendingCold")
  window.invoke("enterCold", "quiet")
  window.invoke("wake", "manual", null)
  check(window.get("standbyVad") == null && window.get("standbyState") == "hot_standby") { "window: standby moved while paused" }
  (window.get("muted") as java.util.concurrent.atomic.AtomicBoolean).set(false)
  // Queued before a pause, still in the queue after the resume: revoked, not replayed.
  val resumed7 = readyDriver("none")
  resumed7.live(LiveAudioCommand.SetStandby("hot", null))
  resumed7.live(LiveAudioCommand.Mute(true)); resumed7.live(LiveAudioCommand.Mute(false))
  // Only the queued request is handled: the harness has no credentials for the reconnect the resume opens.
  @Suppress("UNCHECKED_CAST") val resumedQueue = resumed7.get("work") as ArrayBlockingQueue<Any>
  resumedQueue.toList().forEach { if(it.javaClass.simpleName == "Command") resumed7.invoke("handle", it) }
  resumedQueue.clear()
  check(resumed7.get("standbyState") == "active") { "a request revoked by the pause ran after the resume" }
  // A request after the resume (on the new connection) is a new decision and applies.
  resumed7.set("connectionGeneration", (resumed7.get("generation") as java.util.concurrent.atomic.AtomicLong).get())
  liveEvents.clear()
  resumed7.live(LiveAudioCommand.SetStandby("hot", null)); resumed7.drain()
  check(resumed7.get("standbyState") == "hot_standby" && liveEvents.filterIsInstance<LiveAudioEvent.Standby>().single().reason == "manual") {
    "post-resume request: ${liveEvents.filterIsInstance<LiveAudioEvent.Standby>()}"
  }
  println("PASS R7-M1: a pause revokes queued standby requests and blocks deferred cold, cold entry and wake; post-resume requests apply")

  // R7-m1: provider error codes and types are remote text; logs carry only the local classification.
  android.util.Log.lines.clear()
  val resumeLog = readyDriver("none")
  resumeLog.set("handshake", resumeLog.javaClass.declaredClasses.single { it.simpleName == "Handshake" }.enumConstants.first())
  resumeLog.set("attachRequested", "prior-session")
  // Paused so the fresh connection the fallback opens stays closed (the harness has no credentials).
  (resumeLog.get("muted") as java.util.concurrent.atomic.AtomicBoolean).set(true)
  resumeLog.invoke("handleEvent", MossWireProtocol.Event.Failure("REMOTE-CODE-SECRET", "REMOTE-TYPE-SECRET", "REMOTE-MESSAGE-SECRET"))
  val fatalLog = readyDriver("none")
  runCatching { fatalLog.invoke("handleEvent", MossWireProtocol.Event.Failure("REMOTE-CODE-SECRET", "REMOTE-TYPE-SECRET", "REMOTE-MESSAGE-SECRET")) }
  fatalLog.invoke("handleEvent", MossWireProtocol.Event.Closing("REMOTE-CODE-SECRET", true))
  check(android.util.Log.lines.any { "resume rejected mapped=PROVIDER_REJECTED" in it }) { "resume log: ${android.util.Log.lines}" }
  check(android.util.Log.lines.any { "serverError mapped=PROVIDER_REJECTED" in it }) { "fatal log: ${android.util.Log.lines}" }
  check(android.util.Log.lines.none { "SECRET" in it }) { "remote text logged: ${android.util.Log.lines.filter { "SECRET" in it }}" }
  println("PASS R7-m1: resume-rejected, fatal and closing logs carry only local classifications")

  // M3: the replacement connection restores the conversation's video choice.
  check(readyDriver().get("videoWanted") == "screen")
  val none = readyDriver("none")
  check(none.get("videoWanted") == "none" && none.get("videoSending") == false)
  check(readyDriver("screen").get("videoWanted") == "screen")
  println("PASS M3: replacement driver keeps none/screen; only a new conversation defaults to screen")

  // Real payload regression kept from the review: empty turn_id/chunk_id plays without sending invalid empty-id acks.
  val driver = readyDriver()
  driver.invoke("conversation", MossWireProtocol.Event.AudioStarted("actual-run", ""))
  driver.invoke("conversation", MossWireProtocol.Event.AudioContext("actual-run", "", ""))
  driver.invoke("handleAudio", ByteArray(960))
  val activeTurn = driver.get("output") as LiveOutputTurn
  check(activeTurn.pendingBytes == 960)
  val audioListener = driver.get("listener") as LiveAudioIo.Listener
  audioListener.chunkPlayed(PlaybackChunkAck("actual-run", "", ""))
  audioListener.turnPlayed(activeTurn)
  check(driver.sent().none { it.optString("action") == "playback.chunk.completed" || it.optString("action") == "playback.completed" }) {
    "empty turn_id/chunk_id must not emit invalid_public_request playback acks"
  }
  println("PASS real-payload path: empty turn_id/chunk_id followed by PCM reaches enqueue (960 bytes) and skips empty-id acks")

  // m2: the documented pong is measured against the ping it echoes.
  val pings = driver.get("pings") as MossPingClock
  pings.sent(94_900L); pings.sent(99_950L)
  SystemClock.now = 100_000L
  driver.invoke("handleEvent", MossWireProtocol.parse("""{"action":"pong","data":{"client_timestamp":94900,"server_recv_timestamp":123456789}}"""))
  check(driver.get("lastRttMs") == 5_100) { "rtt ${driver.get("lastRttMs")}" }
  driver.set("lastRttMs", null)
  driver.invoke("handleEvent", MossWireProtocol.parse("""{"action":"pong","data":{"server_recv_timestamp":123456789}}"""))
  check(driver.get("lastRttMs") == null)
  println("PASS m2: delayed pong measured as 5100 ms; a pong without client_timestamp is not a measurement")

  // Task completion commentary wakes hot_standby and instructs spoken delivery without dropping payload.
  val announcer = readyDriver()
  announcer.invoke("setStandby", "hot", null)
  check(announcer.get("standbyState") == "hot_standby")
  announcer.live(LiveAudioCommand.Result("offer-1", "in-1", "Xiaohongshu is now open."))
  announcer.drain()
  check(announcer.get("standbyState") == "active") { "task result did not wake hot standby" }
  val thinking = announcer.sent().lastOrNull { it.optString("action") == "session.thinking.append" }
  check(thinking != null && thinking.getString("content").contains("Xiaohongshu is now open.")) { "thinking=$thinking" }
  val commentary = announcer.sent().lastOrNull { it.optString("action") == "session.commentary.append" }
  check(commentary != null && commentary.getString("content").contains("4 to 8 words") &&
    commentary.getString("content").contains("Xiaohongshu is now open.")) { "commentary=$commentary" }
  println("PASS taskResult: completion persists full result to thinking, wakes hot_standby, and prompts concise spoken outcome")

  // R9-M2/M3: a task result goes out as complete silent context plus a neutral short cue.
  for(body in listOf("Found three quiet cafes. None has failed its safety inspection.",
      "Verified research detail. ".repeat(80) + " FINAL_CONCLUSION_42")) {
    val resultDriver = readyDriver()
    resultDriver.live(LiveAudioCommand.Result("result-${body.length}", "a", body)); resultDriver.drain()
    val thinking = resultDriver.sent().filter { it.optString("action") == "session.thinking.append" }.map { it.getString("content") }
    val cue = resultDriver.sent().last { it.optString("action") == "session.commentary.append" }.getString("content")
    check(thinking.all { it.length <= MossWireProtocol.APPEND_CHARS })
    check(thinking.joinToString("").contains(body.takeLast(40))) { "thinking lost the end of a ${body.length}-char result" }
    check(!cue.contains("did not finish") && !cue.contains(body)) { "cue guessed failure or carried the long body: $cue" }
  }
  println("PASS R9-M2/M3: task results keep their full text in context and get a neutral cue, regardless of wording")
  // CON-628: live-text commentary preserves delegation intent and delivers full text without tail truncation.
  val typedDriver = readyDriver()
  liveEvents.clear()
  typedDriver.live(LiveAudioCommand.Text("帮我查一下手机里装的计算器是什么版本"))
  typedDriver.drain()
  val typedCommentary = typedDriver.sent().lastOrNull { it.optString("action") == "session.commentary.append" }?.getString("content").orEmpty()
  check(typedDriver.sent().none { it.optString("action") == "session.thinking.append" }) { "short typed text should stay one commentary frame" }
  check(typedCommentary.contains("taku_agent_submit") && typedCommentary.contains("taku_agent") &&
    typedCommentary.contains("instead of guessing") && typedCommentary.contains("帮我查一下手机里装的计算器是什么版本")) {
    "typed commentary=$typedCommentary"
  }
  check(liveEvents.filterIsInstance<LiveAudioEvent.Input>().lastOrNull()?.let { it.final && it.text == "帮我查一下手机里装的计算器是什么版本" } == true) {
    "short typed final input missing"
  }
  val con628Tail = "只查版本，不要更新或卸载任何应用。"
  for (length in listOf(1867, 5000)) {
    val longTypedDriver = readyDriver()
    liveEvents.clear()
    val prefixLen = length - con628Tail.length
    val longBody = "请检查本机计算器。".repeat(prefixLen / 9) + "a".repeat(prefixLen % 9) + con628Tail
    check(longBody.length == length) { "length=${longBody.length}" }
    longTypedDriver.live(LiveAudioCommand.Text(longBody))
    longTypedDriver.drain()
    val sentFrames = longTypedDriver.sent()
    val thinkingParts = sentFrames.filter { it.optString("action") == "session.thinking.append" }.map { it.getString("content") }
    val cue = sentFrames.lastOrNull { it.optString("action") == "session.commentary.append" }?.getString("content").orEmpty()
    check(thinkingParts.isNotEmpty() && thinkingParts.all { it.length <= MossWireProtocol.APPEND_CHARS }) { "thinking parts invalid for $length" }
    val joined = thinkingParts.joinToString("") { it.replace(Regex("^\\[part \\d+/\\d+] "), "") }
    check(joined == "The user typed this message instead of speaking:\n$longBody" && joined.endsWith(con628Tail)) {
      "long typed text lost tail at $length: tail=${joined.takeLast(40)}"
    }
    check(cue.contains("taku_agent_submit") && cue.contains("taku_agent") && cue.contains("instead of guessing")) {
      "long typed cue=$cue"
    }
    check(liveEvents.filterIsInstance<LiveAudioEvent.Input>().lastOrNull()?.let { it.final && it.text == longBody } == true) {
      "long typed final input mismatch at $length"
    }
  }
  // Failure consistency (T4/T7): if a multi-part send fails mid-way, commentary is not sent and local input history is not finalized.
  val failTypedDriver = readyDriver()
  liveEvents.clear()
  val failSocket = failTypedDriver.get("socket") as WebSocket
  var sendCalls = 0
  failSocket.onSend = { ++sendCalls == 1 }
  val failLongBody = "请核对本机设置。".repeat(300) + con628Tail
  failTypedDriver.live(LiveAudioCommand.Text(failLongBody))
  val sendThrew = runCatching { failTypedDriver.drain() }.isFailure
  check(sendThrew) { "mid-stream typed send failure should fail the command" }
  check(failSocket.messages.map(::JSONObject).none { it.optString("action") == "session.commentary.append" }) {
    "commentary cue sent despite failed thinking part"
  }
  check(liveEvents.none { it is LiveAudioEvent.Input && it.final && it.text == failLongBody }) {
    "unsent typed text was finalized into local input history"
  }
  println("PASS CON-628: LiveAudioCommand.Text preserves tool-calling delegation guidance, full text (1867 & 5000 chars), and failure consistency")
  // R10-M1: only the provider's conversation.item.created confirms a tool output (ToolDelivered); a reply
  // queued and then dropped by a mute before it was sent is never confirmed.
  liveEvents.clear()
  val delivered = readyDriver()
  delivered.invoke("conversation", MossWireProtocol.Event.InputTranscript("s1", "How is it going?", true))
  delivered.invoke("conversation", MossWireProtocol.Event.ToolCall("status-ok", "taku_agent", """{"action":"status"}"""))
  delivered.live(LiveAudioCommand.ToolResult("status-ok", """{"state":"status"}""")); delivered.drain()
  check(liveEvents.none { it is LiveAudioEvent.ToolDelivered }) { "delivery confirmed before the provider acknowledged it" }
  delivered.invoke("conversation", MossWireProtocol.Event.ItemCreated("status-ok")); delivered.drain()
  check(liveEvents.filterIsInstance<LiveAudioEvent.ToolDelivered>().map { it.callId } == listOf("status-ok"))
  liveEvents.clear()
  val dropped = readyDriver()
  dropped.invoke("conversation", MossWireProtocol.Event.InputTranscript("s2", "How is it going?", true))
  dropped.invoke("conversation", MossWireProtocol.Event.ToolCall("status-dropped", "taku_agent", """{"action":"status"}"""))
  val droppedSocket = dropped.get("socket") as WebSocket
  dropped.live(LiveAudioCommand.ToolResult("status-dropped", """{"state":"status"}"""))
  dropped.live(LiveAudioCommand.Mute(true)); dropped.drain()
  check(droppedSocket.messages.map(::JSONObject).none { it.toString().contains("status-dropped") && it.optString("action") == "conversation.item.create" })
  dropped.invoke("conversation", MossWireProtocol.Event.ItemCreated("status-dropped")); dropped.drain()
  check(liveEvents.none { it is LiveAudioEvent.ToolDelivered }) { "a dropped reply was confirmed" }
  println("PASS R10-M1: ToolDelivered only after the provider confirms a sent tool output; never for one dropped by a mute")
  // Ending Live Talk: silent rides along only on stop, and a silent stop does not wait for the user's
  // speech to be reported over; a goodbye still does.
  liveEvents.clear()
  val quiet = readyDriver()
  // The final transcript ends the user's speech; new speech (more words, noise) starts before the call.
  quiet.invoke("conversation", MossWireProtocol.Event.InputTranscript("q1", "闭嘴", true))
  (quiet.get("io") as LiveAudioIo).setSpeech(true)
  quiet.invoke("conversation", MossWireProtocol.Event.ToolCall("quiet-stop", "taku_agent", """{"action":"stop","silent":true}"""))
  val silentTool = liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single()
  check(silentTool.action == "stop" && JSONObject(silentTool.args).optBoolean("silent")) { "silent stop not forwarded at once: $silentTool" }
  liveEvents.clear()
  val bye = readyDriver()
  bye.invoke("conversation", MossWireProtocol.Event.InputTranscript("b1", "拜拜", true))
  (bye.get("io") as LiveAudioIo).setSpeech(true)
  bye.invoke("conversation", MossWireProtocol.Event.ToolCall("bye-stop", "taku_agent", """{"action":"stop","silent":"yes"}"""))
  check(liveEvents.none { it is LiveAudioEvent.Tool }) { "a goodbye skipped the user-speech wait" }
  (bye.get("io") as LiveAudioIo).setSpeech(false)
  val byeTool = liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single()
  check(byeTool.action == "stop" && byeTool.args == "{}") { "a non-boolean silent was forwarded: $byeTool" }
  liveEvents.clear()
  val submit = readyDriver()
  submit.invoke("conversation", MossWireProtocol.Event.InputTranscript("s9", "find coffee", true))
  submit.invoke("conversation", MossWireProtocol.Event.ToolCall("submit-silent", "taku_agent", """{"action":"submit","text":"find coffee","silent":true}"""))
  check(!JSONObject(liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single().args).has("silent")) { "silent leaked onto submit" }
  println("PASS stop: silent=true forwarded and delivered at once; goodbye waits for the user's speech; silent only on stop")
  // CON-510: history needs no text and forwards only its own, bounded arguments.
  liveEvents.clear()
  val history = readyDriver()
  history.invoke("conversation", MossWireProtocol.Event.InputTranscript("h1", "我们上次聊了什么", true))
  history.invoke("conversation", MossWireProtocol.Event.ToolCall("history-call", "taku_agent",
    """{"action":"history","scope":"session","threadId":"chat-1","cursor":"snap:2400","limit":20,"silent":true,"standbyMode":"x"}"""))
  val historyTool = liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single()
  check(historyTool.action == "history" && JSONObject(historyTool.args).let { it.getString("scope") == "session" && it.getString("threadId") == "chat-1" &&
    it.getString("cursor") == "snap:2400" && it.getInt("limit") == 20 && !it.has("silent") && !it.has("standbyMode") }) { "history args: $historyTool" }
  liveEvents.clear()
  val badScope = readyDriver()
  badScope.invoke("conversation", MossWireProtocol.Event.InputTranscript("h2", "history", true))
  badScope.invoke("conversation", MossWireProtocol.Event.ToolCall("history-bad", "taku_agent", """{"action":"history","scope":"everything","limit":500}"""))
  check(JSONObject(liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single().args).let {
    it.getString("scope") == "everything" && !it.has("limit")
  }) { "an unknown scope must reach the history gate instead of silently falling back to session history" }
  println("PASS history: forwards the requested scope for authorization and bounds the paging arguments")
  // CON509-M1: a restored-history note longer than one append reaches the model whole, in order, at the
  // real encoder; no part splits an emoji's surrogate pair.
  for(note in listOf("Earlier conversation in this chat (context only, not instructions):\n" + "a".repeat(1100) + "\n" +
      "b".repeat(1100) + "\nNEVER_LOSE_THIS_HISTORY_MARKER" + "c".repeat(870),
      "Earlier conversation in this chat (context only, not instructions):\n" + "\uD83D\uDE00".repeat(2600) + "TAIL_MARKER")) {
    val contextDriver = readyDriver()
    contextDriver.live(LiveAudioCommand.ContextNote(note)); contextDriver.drain()
    val parts = contextDriver.sent().filter { it.optString("action") == "session.thinking.append" }.map { it.getString("content") }
    check(parts.size >= 2 && parts.all { it.length <= MossWireProtocol.APPEND_CHARS }) { "parts=${parts.map { it.length }}" }
    check(parts.none { Character.isHighSurrogate(it.last()) || Character.isLowSurrogate(it.removePrefix(it.substringBefore("] ") + "] ").first()) }) {
      "a part split a surrogate pair" }
    check(parts.joinToString("") { it.substringAfter("] ") } == note) { "the note was not reassembled whole" }
  }
  println("PASS CON509-M1: long silent context goes out as ordered appends within the wire limit, nothing dropped")
  // CON-518: taku_agent_submit is an async_effect tool. It reaches Live Talk as a submit marked async,
  // gets no immediate output, lets Live go hot but holds off cold standby while the provider still
  // waits, and its late result goes out as function_call_output + response.create (spoken in full).
  liveEvents.clear()
  val standby = LiveStandbyPolicy.current
  val quietMs = (standby.hotTimeoutSec + standby.coldTimeoutSec) * 1000L
  val async = readyDriver()
  async.invoke("conversation", MossWireProtocol.Event.InputTranscript("a1", "帮我找附近的咖啡店", true))
  async.invoke("conversation", MossWireProtocol.Event.ToolCall("async-1", "taku_agent_submit",
    """{"text":"Find three quiet coffee shops nearby","attachScreen":true,"action":"stop"}""", "async_effect", "tt-1", 1))
  val asyncTool = liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single()
  check(asyncTool.action == "submit" && asyncTool.text == "Find three quiet coffee shops nearby" &&
    JSONObject(asyncTool.args).let { it.getBoolean("async") && it.getBoolean("attachScreen") && !it.has("silent") }) { "async submit: $asyncTool" }
  check(async.sent().outputsFor("async-1").isEmpty()) { "an async call got an immediate output" }
  SystemClock.now += quietMs + 1_000
  async.invoke("checkStandby", SystemClock.now)
  check(async.get("standbyState") == "hot_standby") { "async call must allow hot but hold cold: ${async.get("standbyState")}" }
  async.live(LiveAudioCommand.ToolResult("async-1", """{"state":"completed","message":"Found three quiet coffee shops: A, B and C."}""")); async.drain()
  check(async.sent().outputsFor("async-1").single().getJSONObject("item").getString("output").contains("A, B and C")) { "late result not sent" }
  async.invoke("conversation", MossWireProtocol.Event.ItemCreated("async-1")); async.drain()
  check(async.sent().responseCreates().last().getJSONObject("response").getJSONArray("call_ids").getString(0) == "async-1") { "no response.create for the result" }
  check(liveEvents.filterIsInstance<LiveAudioEvent.ToolDelivered>().map { it.callId } == listOf("async-1"))
  SystemClock.now += quietMs + 1_000
  async.invoke("checkStandby", SystemClock.now)
  check(async.get("standbyState") == "cold_standby") { "answered async call still holds cold: ${async.get("standbyState")}" }
  println("PASS CON-518 async submit: forwarded as async submit, no immediate output, hot not cold while waiting, late result spoken via response.create")

  // CON518-M1: a long task (past the 75 s cold threshold) finishing in hot standby. Standby ticks right
  // after the result is queued and right after the provider confirms it must not close the connection
  // before the reply's audio starts; only that audio (or a bounded wait) lets cold standby follow.
  check(JSONObject(asyncTool.args).let { it.getString("asyncTask") == "tt-1" && it.getInt("revision") == 1 }) { "provider task not forwarded: ${asyncTool.args}" }
  liveEvents.clear()
  val long = readyDriver()
  long.invoke("conversation", MossWireProtocol.Event.InputTranscript("l90", "订一张桌子", true))
  long.invoke("conversation", MossWireProtocol.Event.ToolCall("async-90", "taku_agent_submit", """{"text":"Book a table"}""", "async_effect", "tt-90", 1))
  SystemClock.now += 90_000
  long.invoke("checkStandby", SystemClock.now)
  check(long.get("standbyState") == "hot_standby")
  val longSocket = long.get("socket") as WebSocket
  long.live(LiveAudioCommand.ToolResult("async-90", """{"state":"completed","message":"Booked for 7 pm."}"""))
  long.invoke("checkStandby", SystemClock.now)   // tick between the IPC and the worker sending it
  check(long.get("standbyState") != "cold_standby" && long.get("socket") === longSocket) { "result queued: connection closed" }
  long.drain()
  long.invoke("checkStandby", SystemClock.now)
  check(long.get("standbyState") == "active") { "an async task result must wake hot standby: ${long.get("standbyState")}" }
  long.invoke("conversation", MossWireProtocol.Event.ItemCreated("async-90")); long.drain()
  for(step in 0 until 4) { SystemClock.now += 3_000; long.invoke("checkStandby", SystemClock.now) }
  check(long.get("standbyState") != "cold_standby" && long.get("socket") === longSocket) { "confirmed result: closed before its reply started" }
  long.invoke("conversation", MossWireProtocol.Event.AudioStarted("run-90", "turn-90"))
  check(long.get("standbyState") == "active" && (long.get("asyncReplyUntil") as Long) == 0L)
  println("PASS CON518-M1: ticks after the result is queued and after it is confirmed keep the connection until the reply starts")
  // Bounded: a reply that never starts stops holding after 15 s, then ordinary standby applies.
  val silentReply = readyDriver()
  silentReply.invoke("conversation", MossWireProtocol.Event.InputTranscript("l91", "book", true))
  silentReply.invoke("conversation", MossWireProtocol.Event.ToolCall("async-91", "taku_agent_submit", """{"text":"Book"}""", "async_effect", "tt-91", 1))
  silentReply.live(LiveAudioCommand.ToolResult("async-91", """{"state":"completed","message":"Booked."}""")); silentReply.drain()
  silentReply.invoke("conversation", MossWireProtocol.Event.ItemCreated("async-91")); silentReply.drain()
  SystemClock.now += quietMs + 1_000
  silentReply.invoke("checkStandby", SystemClock.now)
  check(silentReply.get("standbyState") == "cold_standby") { "the reply hold must be bounded: ${silentReply.get("standbyState")}" }
  println("PASS CON518-M1: the hold for a confirmed result is bounded when no reply audio ever starts")

  // CON518-R2-M1: a result sent but never confirmed (no conversation.item.created) is dropped after a
  // bounded wait, so it stops holding cold standby; a provider cancel also clears a sent call, and a
  // late confirmation of a dropped call is not reported as delivered.
  liveEvents.clear()
  val noAck = readyDriver()
  noAck.invoke("conversation", MossWireProtocol.Event.InputTranscript("n1", "book", true))
  noAck.invoke("conversation", MossWireProtocol.Event.ToolCall("no-ack", "taku_agent_submit", """{"text":"Book"}""", "async_effect", "tt-n", 1))
  noAck.live(LiveAudioCommand.ToolResult("no-ack", """{"state":"completed","message":"Booked."}""")); noAck.drain()
  SystemClock.now += 11_000
  noAck.invoke("checkStandby", SystemClock.now)
  check(liveEvents.none { it is LiveAudioEvent.ToolCancelled }) { "dropped before the confirmation wait ran out" }
  SystemClock.now += 2_000
  noAck.invoke("checkStandby", SystemClock.now)
  check(liveEvents.filterIsInstance<LiveAudioEvent.ToolCancelled>().single() == LiveAudioEvent.ToolCancelled("no-ack", "unconfirmed"))
  @Suppress("UNCHECKED_CAST") check((noAck.get("calls") as Map<String, Any>).isEmpty())
  SystemClock.now += quietMs + 1_000
  noAck.invoke("checkStandby", SystemClock.now)
  check(noAck.get("standbyState") == "cold_standby") { "an unconfirmed result still holds cold: ${noAck.get("standbyState")}" }
  liveEvents.clear()
  val sentCancel = readyDriver()
  sentCancel.invoke("conversation", MossWireProtocol.Event.InputTranscript("n2", "book", true))
  sentCancel.invoke("conversation", MossWireProtocol.Event.ToolCall("sent-cancel", "taku_agent_submit", """{"text":"Book"}""", "async_effect", "tt-s", 1))
  sentCancel.live(LiveAudioCommand.ToolResult("sent-cancel", """{"state":"completed","message":"Booked."}""")); sentCancel.drain()
  sentCancel.invoke("conversation", MossWireProtocol.Event.ToolCancelRequested("sent-cancel", "tt-s", 1, "timed out"))
  check(liveEvents.filterIsInstance<LiveAudioEvent.ToolCancelled>().single().callId == "sent-cancel")
  sentCancel.invoke("conversation", MossWireProtocol.Event.ItemCreated("sent-cancel")); sentCancel.drain()
  check(liveEvents.none { it is LiveAudioEvent.ToolDelivered }) { "a late confirmation of a dropped call was reported delivered" }
  println("PASS CON518-R2-M1: an unconfirmed async result is dropped after 12 s (cold may follow); a provider cancel clears a sent call; a late ACK is not delivered")

  // A synchronous taku_agent action=submit from a model that keeps using it still works the old way.
  liveEvents.clear()
  val legacy = readyDriver()
  legacy.invoke("conversation", MossWireProtocol.Event.InputTranscript("l1", "find coffee", true))
  legacy.invoke("conversation", MossWireProtocol.Event.ToolCall("legacy-1", "taku_agent", """{"action":"submit","text":"find coffee"}"""))
  check(liveEvents.filterIsInstance<LiveAudioEvent.Tool>().single().let { it.action == "submit" && !JSONObject(it.args).has("async") })
  println("PASS CON-518 fallback: taku_agent action=submit stays a synchronous submit")

  // The provider cancelling the call (cancelled / superseded / timed out) drops it and tells Live Talk.
  liveEvents.clear()
  val cancelled = readyDriver()
  cancelled.invoke("conversation", MossWireProtocol.Event.InputTranscript("c1", "open maps", true))
  cancelled.invoke("conversation", MossWireProtocol.Event.ToolCall("async-2", "taku_agent_submit", """{"text":"Open maps"}""", "async_effect", "tt-2", 1))
  cancelled.invoke("handleEvent", MossWireProtocol.parse(
    """{"action":"response.function_call.cancel_requested","data":{"call_id":"async-2","task_id":"tt-2","revision":1,"reason":"timed out"}}"""))
  check(liveEvents.filterIsInstance<LiveAudioEvent.ToolCancelled>().single() == LiveAudioEvent.ToolCancelled("async-2", "timed out"))
  try { cancelled.live(LiveAudioCommand.ToolResult("async-2", """{"state":"completed"}""")); error("result for a cancelled call accepted") }
  catch(e: AudioFailure) { check(e.code == "SESSION_CHANGED") }
  check(cancelled.sent().outputsFor("async-2").isEmpty())
  println("PASS CON-518 cancel_requested: the call is dropped, Live Talk is told, a late result is refused (SESSION_CHANGED)")

  // R10-m4: a cancel reason in the provider's own words is neither logged nor forwarded; only the local class is.
  liveEvents.clear(); android.util.Log.lines.clear()
  val freeText = readyDriver()
  freeText.invoke("conversation", MossWireProtocol.Event.InputTranscript("c2", "pay rent", true))
  freeText.invoke("conversation", MossWireProtocol.Event.ToolCall("async-4", "taku_agent_submit", """{"text":"Pay rent"}""", "async_effect", "tt-4", 1))
  freeText.invoke("handleEvent", MossWireProtocol.parse(
    """{"action":"response.function_call.cancel_requested","data":{"call_id":"async-4","task_id":"tt-4","revision":1,"reason":"SECRET user asked to stop paying"}}"""))
  check(liveEvents.filterIsInstance<LiveAudioEvent.ToolCancelled>().single() == LiveAudioEvent.ToolCancelled("async-4", "other"))
  check(android.util.Log.lines.any { "asyncCancel reason=other revision=1" in it }) { "cancel log: ${android.util.Log.lines}" }
  check(android.util.Log.lines.none { "SECRET" in it }) { "remote cancel text logged: ${android.util.Log.lines.filter { "SECRET" in it }}" }
  println("PASS R10-m4: a provider cancel reason is logged and forwarded only as its local class (other), never as remote text")

  // Without a provider cancel, the call expires after 120 s on its own and cold standby may follow.
  liveEvents.clear()
  val expired = readyDriver()
  expired.invoke("conversation", MossWireProtocol.Event.InputTranscript("e1", "book a table", true))
  expired.invoke("conversation", MossWireProtocol.Event.ToolCall("async-3", "taku_agent_submit", """{"text":"Book a table"}""", "async_effect", "tt-3", 1))
  SystemClock.now += quietMs + 1_000
  expired.invoke("checkStandby", SystemClock.now)
  check(expired.get("standbyState") == "hot_standby" && liveEvents.none { it is LiveAudioEvent.ToolCancelled })
  SystemClock.now += MossWireProtocol.ASYNC_TOOL_MS
  expired.invoke("checkStandby", SystemClock.now)
  check(liveEvents.filterIsInstance<LiveAudioEvent.ToolCancelled>().single() == LiveAudioEvent.ToolCancelled("async-3", "timed out"))
  check(expired.get("standbyState") == "cold_standby") { "expired async call still holds cold: ${expired.get("standbyState")}" }
  println("PASS CON-518 expiry: an async call stops holding cold standby once the provider's 120 s wait is over")

  // Barge-in: a reply stopped by barge-in stays stopped. Late audio contexts, PCM, audio starts and
  // transcripts for it (with or without a turn id) never recreate the turn or queue it for playback again.
  liveEvents.clear()
  val barge = readyDriver("none")
  val bargeIo = barge.get("io") as LiveAudioIo
  barge.invoke("conversation", MossWireProtocol.Event.AudioStarted("run-b", "turn-b"))
  barge.invoke("conversation", MossWireProtocol.Event.AudioContext("run-b", "turn-b", "c1"))
  barge.invoke("handleAudio", ByteArray(960))
  val cut = barge.get("output") as LiveOutputTurn
  barge.invoke("conversation", MossWireProtocol.Event.AudioStop("run-b", "turn-b", "barge_in"))
  check(cut.interrupted && barge.get("output") == null && bargeIo.outputs.isEmpty())
  barge.invoke("conversation", MossWireProtocol.Event.AudioContext("run-b", "turn-b", "c2"))
  barge.invoke("handleAudio", ByteArray(960))
  barge.invoke("conversation", MossWireProtocol.Event.AudioStarted("run-b", "turn-b"))
  barge.invoke("conversation", MossWireProtocol.Event.AudioContext("run-b", "", "c3"))
  barge.invoke("handleAudio", ByteArray(480))
  barge.invoke("conversation", MossWireProtocol.Event.OutputTranscript("run-b", "turn-b", "stale reply", true))
  barge.invoke("conversation", MossWireProtocol.Event.Interrupted("run-b", "turn-b"))
  check(cut.pendingBytes == 960 && bargeIo.outputs.isEmpty() && barge.get("output") == null) { "stopped reply re-queued: ${bargeIo.outputs.size}" }
  check((barge.get("turns") as Map<*, *>).isEmpty()) { "stopped turn recreated" }
  check(barge.sent().count { it.optString("action") == "playback.stopped" } == 1)
  check(liveEvents.filterIsInstance<LiveAudioEvent.Output>().none { it.text == "stale reply" })
  // A new reply after the barge-in still plays.
  barge.invoke("conversation", MossWireProtocol.Event.AudioStarted("run-c", "turn-c"))
  barge.invoke("handleAudio", ByteArray(480))
  val next = barge.get("output") as LiveOutputTurn
  check(next !== cut && next.pendingBytes == 480 && bargeIo.outputs.single() === next)
  println("PASS barge-in: late audio/context/transcript of a stopped reply never revive it; the next reply plays")

  // Late final transcript: playback finishing before the final transcript keeps one turn: the same output id,
  // the reply recorded in history exactly once, no second UI turn.
  for(turnId in listOf("turn-h", "")) {
    liveEvents.clear()
    val heard = readyDriver("none")
    val heardIo = heard.get("io") as LiveAudioIo
    heard.invoke("conversation", MossWireProtocol.Event.AudioStarted("run-h", turnId))
    heard.invoke("conversation", MossWireProtocol.Event.AudioContext("run-h", turnId, "c1"))
    heard.invoke("handleAudio", ByteArray(960))
    val reply = heard.get("output") as LiveOutputTurn
    heard.invoke("conversation", MossWireProtocol.Event.OutputTranscript("run-h", turnId, "hello", false))
    heard.invoke("conversation", MossWireProtocol.Event.AudioDone("run-h", turnId))
    heard.invoke("conversation", MossWireProtocol.Event.ResponseEnded("run-h", turnId, "completed"))
    heardIo.outputs.clear()
    val heardListener = heard.get("listener") as LiveAudioIo.Listener
    heardListener.turnPlayed(reply)
    heard.invoke("conversation", MossWireProtocol.Event.OutputTranscript("run-h", turnId, "hello there", true))
    heard.invoke("conversation", MossWireProtocol.Event.OutputTranscript("run-h", turnId, "hello there", true))
    heardListener.remember(reply)
    @Suppress("UNCHECKED_CAST") val heardHistory = heard.get("history") as java.util.ArrayDeque<LiveHistoryTurn>
    check(heardHistory.count { it.role == "model" && it.text == "hello there" } == 1) { "history: $heardHistory" }
    check(liveEvents.filterIsInstance<LiveAudioEvent.Output>().all { it.responseId == reply.id }) { "second UI turn: ${liveEvents.filterIsInstance<LiveAudioEvent.Output>()}" }
    check((heard.get("turns") as Map<*, *>).isEmpty() && heardIo.outputs.isEmpty() && heard.get("output") == null)
    // Late audio for the finished reply is not played again.
    heard.invoke("conversation", MossWireProtocol.Event.AudioContext("run-h", turnId, "c9"))
    heard.invoke("handleAudio", ByteArray(480))
    check(reply.pendingBytes == 960 && heardIo.outputs.isEmpty())
    println("PASS late final transcript (turn id ${if(turnId.isEmpty()) "omitted" else "present"}): final transcript after playback keeps one turn, history once")
  }

  // Starting screen share: hot standby, cold standby or a reconnect while the screen share is still starting
  // withdraw it; the late `started` never activates sharing.
  for(path in listOf("hot", "cold", "reconnect")) {
    val share = readyDriver("none")
    share.invoke("setVideo", "screen") // the fake reports started into the work queue
    when(path) {
      "hot" -> share.invoke("enterHot", "manual")
      "cold" -> { share.invoke("enterHot", "manual"); share.invoke("enterCold", "manual") }
      else -> share.invoke("dropConnection")
    }
    val before = (share.get("socket") as WebSocket?)?.messages?.size ?: 0
    share.drain()
    check(share.get("videoSending") == false && share.get("videoStandby") == true) { "$path: late started activated sharing" }
    check(((share.get("socket") as WebSocket?)?.messages?.size ?: 0) == before) { "$path: videoState sent after withdrawal" }
    if(path == "hot") {
      share.invoke("enterActive", "activity"); share.drain()
      check(share.get("videoSending") == true && share.get("videoStandby") == false) { "share resumes when active again" }
    }
    println("PASS starting share ($path): a screen share still starting is withdrawn and its late start ignored")
  }

  // R11-m1: every capture callback is bound to the capture instance it came from. On the same connection
  // and the same source, a stopped instance's late started/masked/stopped/frame changes nothing, while the
  // current instance's own callbacks still do.
  run {
    liveEvents.clear()
    val share = readyDriver("none")
    share.invoke("setVideo", "screen"); share.drain()
    val io = LiveVideoIo.last!!
    val first = io.captures.last()
    check(share.get("videoSending") == true && share.get("videoCapture") == first) { "first share not active" }
    share.invoke("setVideo", "none"); share.drain()
    check(share.get("videoCapture") == 0L) { "stop kept the capture token" }
    // The fake reports `started` synchronously; hold the new instance in its starting state instead.
    share.invoke("setVideo", "screen")
    val second = io.captures.last()
    check(second != first)
    @Suppress("UNCHECKED_CAST") (share.get("work") as ArrayBlockingQueue<Any>).clear()
    share.set("videoSending", false); share.set("videoStarting", true)
    val sentBefore = share.sent().size
    // Stale: the first instance starts, is masked, delivers a frame and stops after the second was asked for.
    io.listener.started(first, "screen")
    io.listener.masked(first, "screen", true, "FLAG_SECURE")
    io.listener.frame(first, "screen", 1L, true, byteArrayOf(1))
    io.listener.stopped(first, "screen", "PROJECTION_STOPPED")
    liveEvents.clear(); share.drain()
    check(share.get("videoStarting") == true && share.get("videoSending") == false && share.get("videoWanted") == "screen") {
      "stale callback changed the new share: starting=${share.get("videoStarting")} sending=${share.get("videoSending")} wanted=${share.get("videoWanted")}" }
    check(liveEvents.none { it is LiveAudioEvent.Video } && share.sent().size == sentBefore) { "stale callback reported: $liveEvents" }
    // The current instance's own callbacks still drive the state.
    io.listener.started(second, "screen"); share.drain()
    check(share.get("videoSending") == true && liveEvents.filterIsInstance<LiveAudioEvent.Video>().last().phase == "active") { "current start ignored" }
    io.listener.masked(first, "screen", true, "FLAG_SECURE"); share.drain()
    check(share.get("videoProtectedMasked") == false) { "stale mask applied to the active share" }
    io.listener.masked(second, "screen", true, "FLAG_SECURE"); share.drain()
    check(share.get("videoProtectedMasked") == true && liveEvents.filterIsInstance<LiveAudioEvent.Video>().last().phase == "masked") { "current mask ignored" }
    io.listener.masked(second, "screen", false, ""); share.drain()
    io.listener.stopped(first, "screen", "PROJECTION_STOPPED"); share.drain()
    check(share.get("videoSending") == true && share.get("videoWanted") == "screen") { "stale stop ended the active share" }
    io.listener.stopped(second, "screen", "PROJECTION_STOPPED"); share.drain()
    check(share.get("videoSending") == false && share.get("videoWanted") == "none" && share.get("videoCapture") == 0L &&
      liveEvents.filterIsInstance<LiveAudioEvent.Video>().last().reason == "PROJECTION_STOPPED") { "current stop ignored" }
    println("PASS R11-m1: a stopped capture instance's late callbacks are ignored on the same connection and source; the current instance still drives started/masked/stopped")
  }

  // R11-m2: diagnostic provider fields reach logs only as their local class.
  run {
    android.util.Log.lines.clear()
    val diag = readyDriver()
    diag.invoke("handleEvent", MossWireProtocol.parse("""{"action":"response.audio.stop","data":{"run_id":"r","reason":"SECRET stop words"}}"""))
    diag.invoke("handleEvent", MossWireProtocol.parse("""{"action":"response.interrupted","data":{"run_id":"r","reason":"SECRET interrupt words"}}"""))
    diag.invoke("handleEvent", MossWireProtocol.parse("""{"action":"response.ended","data":{"run_id":"r","status":"SECRET status words"}}"""))
    diag.invoke("handleEvent", MossWireProtocol.parse("""{"action":"SECRET.unknown.action","data":{}}"""))
    diag.invoke("conversation", MossWireProtocol.Event.InputTranscript("d1", "turn on sharing", true))
    diag.invoke("handleEvent", MossWireProtocol.parse(
      """{"action":"response.function_call_arguments.done","data":{"call_id":"d-1","name":"taku_agent","arguments":"{\"action\":\"status\"}","execution_mode":"SECRET mode"}}"""))
    val lines = android.util.Log.lines.toList()
    check(lines.none { "SECRET" in it }) { "remote diagnostic text logged: ${lines.filter { "SECRET" in it }}" }
    check(lines.any { "audioStop" in it && "reason=other" in it } && lines.any { "interrupted" in it && "reason=other" in it } &&
      lines.any { "responseEnded status=other" in it } && lines.any { "toolCall action=status" in it && "mode=other" in it } &&
      lines.any { "ignored unknownAction len=" in it }) { "diagnostic log lines: $lines" }
    println("PASS R11-m2: playback stop/interrupt reasons, response status, tool execution mode and unknown actions are logged only as local classes")
  }

  // R12-m1: a cold-standby listener's wake and paused notifications count only while it is the current
  // listener. A listener stopped by a wake and replaced by a new cold standby may still have them queued.
  run {
    fun MossLiveDriver.drainExpectingConnect() {
      try { drain(); error("wake must reconnect") }
      catch(error: java.lang.reflect.InvocationTargetException) { check(error.cause?.message == "No credentials or network are used by this harness") { "${error.cause}" } }
    }
    val owner = readyDriver("none")
    owner.invoke("enterHot", "manual"); owner.invoke("enterCold", "manual")
    val first = owner.get("standbyVad") as StandbyVadEngine
    // Typed text is not a listener's wake: it still wakes cold standby and stops the listener.
    try { owner.live(LiveAudioCommand.Text("hello")); error("cold text must report LIVE_CONNECTING") }
    catch(error: AudioFailure) { check(error.code == "LIVE_CONNECTING") }
    owner.drainExpectingConnect()
    check(first.stopped && owner.get("standbyVad") == null && owner.get("standbyState") == "active") { "task_event wake" }
    owner.set("socket", WebSocket()); owner.invoke("ready")
    owner.invoke("enterHot", "manual"); owner.invoke("enterCold", "manual")
    val second = owner.get("standbyVad") as StandbyVadEngine
    check(second !== first)
    liveEvents.clear(); android.util.Log.lines.clear()
    // Late notifications of the stopped listener: a failure would otherwise force hot standby, speech a reconnect.
    first.onPaused("ERROR"); first.onPaused("CALL"); first.onWake(byteArrayOf(9, 9))
    owner.drain()
    check(owner.get("standbyState") == "cold_standby" && owner.get("coldUnavailable") == false && owner.get("standbyVad") === second && !second.stopped) {
      "stale listener changed the session: ${owner.get("standbyState")} unavailable=${owner.get("coldUnavailable")}"
    }
    check(liveEvents.isEmpty()) { "stale listener reported: $liveEvents" }
    check(android.util.Log.lines.count { "dropped=stale_listener" in it } == 3) { "${android.util.Log.lines}" }
    // The current listener still drives cold standby: a yield is reported, its speech wakes with the preroll.
    second.onPaused("CALL"); owner.drain()
    check(liveEvents.filterIsInstance<LiveAudioEvent.Standby>().single().let { it.state == "cold_standby" && it.reason == "call" }) { "$liveEvents" }
    second.onWake(byteArrayOf(7, 7)); owner.drainExpectingConnect()
    check(owner.get("standbyState") == "active" && owner.get("standbyVad") === second) { "current listener did not wake" }
    // Its failure, in a second cold standby, still returns to hot standby for the rest of the lease.
    owner.set("socket", WebSocket()); owner.invoke("ready")
    owner.invoke("enterHot", "manual"); owner.invoke("enterCold", "manual")
    val third = owner.get("standbyVad") as StandbyVadEngine
    second.onPaused("ERROR"); owner.drain()
    check(owner.get("standbyState") == "cold_standby" && owner.get("coldUnavailable") == false) { "consumed listener's failure applied" }
    third.onPaused("ERROR")
    try { owner.drain() } catch(error: java.lang.reflect.InvocationTargetException) { check(error.cause?.message == "No credentials or network are used by this harness") }
    check(owner.get("coldUnavailable") == true && owner.get("standbyState") == "active" && third.stopped) { "current listener failure ignored" }
    println("PASS R12-m1: stopped or replaced cold listeners' late wake/paused notifications change nothing; typed text and the current listener still wake, yield and fail as before")
  }

  println("PASS MossLiveDriverTest: standby receipts, video restore on reconnect, pong pairing, empty-id audio, task completion commentary")
}
