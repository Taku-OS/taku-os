// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.agent.home.ScreenState
import org.agentos.audio.AudioClient
import org.json.JSONArray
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
private fun AudioClient.closed(reason: String) = listener.event(JSONObject().put("type", "event").put("data", JSONObject()
  .put("sessionId", "engine").put("kind", "Closed").put("reason", reason)).toString())
private fun AudioClient.video(source: String, active: Boolean) =
  live(JSONObject().put("kind", "Video").put("source", source).put("active", active).put("phase", if (active) "active" else "off"))
private fun AudioClient.sent(method: String) = calls.filter { it.method == method }
private fun code(block: () -> Unit): String? = (runCatching(block).exceptionOrNull() as? AssistantException)?.code

private fun row(camera: Any? = false, screen: Any? = false, robot: Any? = false, transport: String = "none",
  standby: Any? = false, engineReconnect: Any? = false, silentContext: Any? = false) = JSONObject()
  .put("camera", camera).put("screen", screen).put("robot", robot).put("videoTransport", transport)
  .put("standby", standby).put("engineReconnect", engineReconnect).put("silentContext", silentContext)
/** The table Taku Audio reports as `live.providers`. */
private fun table() = JSONObject().put("fal-grok", row())
  .put("gemini-live", row(camera = true, screen = true, robot = true, transport = "jpeg_frames"))
  .put("moss-live", row(camera = true, screen = true, robot = true, transport = "encoded_stream", standby = true, engineReconnect = true, silentContext = true))
/** Taku Audio's settings read; [providers] null is an older Taku Audio without the table. */
private fun settings(profile: String, providers: Any? = table(), robot: Boolean = true) =
  JSONObject().put("live", JSONObject().put("profileId", profile).put("robot", JSONObject().put("enabled", robot)
    .put("endpoint", "http://192.168.1.20:8787").put("tokenConfigured", true).put("tokenMasked", "••••a1b2").put("fps", 4))
    .apply { providers?.let { put("providers", it) } })

/** One Live Talk against the fake engine, with [read] as Taku Audio's settings read. */
private class Talk(val provider: String, read: suspend () -> JSONObject?) {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {}, audioSettings = read)
  lateinit var client: AudioClient
  val view get() = talk.snapshot!!
  init {
    delivery.onSubmit = { LiveReceipt("accepted", "t-1") }
    delivery.onTask = { _, _, id -> JSONObject().put("taskId", id).put("turnId", "turn-$id").put("state", "running")
      .put("terminal", false).put("needsUser", false).put("progress", "Searching coffee shops").put("reply", "") }
  }
  fun bind() { talk.connect(view.sessionId); client = AudioClient.latest; client.listener.connected() }
  fun ready(): AudioClient.Call {
    val request = client.sent("audio.session.open").last()
    client.listener.event(JSONObject().put("type", "response").put("id", request.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", provider)).toString())
    client.live(JSONObject().put("kind", "Mic").put("muted", false))
    return request
  }
  fun open(): AudioClient.Call { talk.begin(null); bind(); return ready() }
  /** A delegated task whose progress is polled once, a Video report, and a lock: everything that sends silent context. */
  suspend fun stir() {
    client.live(JSONObject().put("kind", "Input").put("itemId", "a").put("text", "Find coffee shops").put("final", true))
    client.live(JSONObject().put("kind", "Tool").put("callId", "submit-a").put("itemId", "a").put("action", "submit")
      .put("text", "Find three nearby quiet coffee shops").put("args", "{}"))
    talk.step("observe")
    client.video("screen", true)
    ScreenState.isUsable = false; talk.refreshLock()
    ScreenState.isUsable = true; talk.refreshLock()
  }
  fun close() { talk.close(); scope.cancel() }
}

/**
 * Host regression for provider-neutral Live Talk (CON-608): what a provider can do is Taku Audio's
 * capability table (`live.providers` of its settings read), never its profile id. Gemini Live with
 * the table has video and robot mode but no standby, engine reconnect or silent context; without
 * the table (an older Taku Audio) every provider behaves as before. Android, AudioClient and
 * delivery are fakes.
 */
fun main() = runBlocking {
  ScreenState.isUsable = true
  android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
  val all = LiveProviderCapabilities(camera = true, screen = true, robot = true, standby = true, engineReconnect = true, silentContext = true)
  val none = LiveProviderCapabilities()
  val gemini = LiveProviderCapabilities(camera = true, screen = true, robot = true)

  // The table as reported.
  check(LiveProviderCapabilities.from(settings("gemini-live"), "moss-live") == all)
  check(LiveProviderCapabilities.from(settings("moss-live"), "gemini-live") == gemini) { "the row asked for, not the selected profile" }
  check(LiveProviderCapabilities.from(settings("gemini-live"), "fal-grok") == none)
  check(gemini.videoSources == listOf("screen", "camera") && none.videoSources.isEmpty())
  check(LiveProviderCapabilities(camera = true).videoSources == listOf("camera") && LiveProviderCapabilities(screen = true).videoSources == listOf("screen"))
  check(gemini.accepts("camera") && gemini.accepts("screen") && gemini.accepts("none") && !gemini.accepts("hologram"))
  check(!none.accepts("camera") && !none.accepts("screen") && !none.accepts("none"))
  LiveProviderCapabilities(camera = true).let { check(it.accepts("camera") && !it.accepts("screen") && it.accepts("none")) }
  // The table wins over the profile id, also against MOSS-Live.
  check(LiveProviderCapabilities.from(settings("moss-live", JSONObject().put("moss-live", row(camera = true))), "moss-live") == LiveProviderCapabilities(camera = true))
  println("PASS capabilities: each provider's row of live.providers is read as reported")

  // An older Taku Audio (no table), or no row for the profile: MOSS-Live has everything, the others nothing.
  val old = listOf(null, JSONObject(), JSONObject().put("live", JSONObject()), settings("gemini-live", providers = null),
    settings("gemini-live", providers = "all"), settings("gemini-live", providers = JSONArray().put("gemini-live")),
    settings("gemini-live", providers = JSONObject.NULL), settings("gemini-live", providers = JSONObject()),
    settings("gemini-live", providers = JSONObject().put("another-live", row(camera = true))),
    settings("gemini-live", providers = JSONObject().put("gemini-live", true).put("moss-live", "everything")))
  for (read in old) {
    check(LiveProviderCapabilities.from(read, "moss-live") == all) { "moss-live with $read" }
    for (profile in listOf("gemini-live", "fal-grok", "another-live", "", null))
      if (!(profile == "another-live" && read?.optJSONObject("live")?.optJSONObject("providers")?.has(profile) == true))
        check(LiveProviderCapabilities.from(read, profile) == none) { "$profile with $read" }
  }
  check(LiveProviderCapabilities.legacy("moss-live") == all && LiveProviderCapabilities.legacy("gemini-live") == none && LiveProviderCapabilities.legacy(null) == none)
  check(LiveProviderCapabilities.from(settings("moss-live"), null) == none) { "no provider, no capability" }
  println("PASS capabilities: without the table or the profile's row, only MOSS-Live has them (the rule before the table)")

  // Inside a row only a JSON true counts.
  val odd = JSONObject().put("gemini-live", JSONObject().put("camera", "true").put("screen", 1).put("robot", JSONObject.NULL)
    .put("standby", JSONObject().put("hot", true)).put("silentContext", JSONArray().put(true)).put("videoTransport", 7))
  check(LiveProviderCapabilities.from(settings("gemini-live", odd), "gemini-live") == none)
  check(LiveProviderCapabilities.from(settings("gemini-live", JSONObject().put("gemini-live", JSONObject())), "gemini-live") == none) { "an empty row is a row" }
  check(LiveProviderCapabilities.from(settings("gemini-live", JSONObject().put("gemini-live", JSONObject().put("camera", true).put("hologram", true))), "gemini-live")
    == LiveProviderCapabilities(camera = true)) { "an unknown capability is ignored" }
  println("PASS capabilities: a malformed or unknown value in a row reads as false")

  // Robot mode: the robot's own settings and the selected provider's `robot` capability.
  check(LiveRobotMode.active(settings("gemini-live")) && LiveRobotMode.active(settings("moss-live")))
  check(!LiveRobotMode.active(settings("fal-grok")))
  check(!LiveRobotMode.active(settings("gemini-live", robot = false)))
  check(!LiveRobotMode.active(settings("gemini-live", JSONObject().put("gemini-live", row(camera = true, screen = true)))))
  check(!LiveRobotMode.active(settings("gemini-live", JSONObject().put("gemini-live", row(camera = true, robot = "true")))))
  check(!LiveRobotMode.active(settings("moss-live", JSONObject().put("moss-live", row(camera = true, screen = true))))) { "the table wins for MOSS-Live too" }
  // Without the table: as before it existed.
  check(LiveRobotMode.active(settings("moss-live", providers = null)))
  check(!LiveRobotMode.active(settings("gemini-live", providers = null)) && !LiveRobotMode.active(settings("fal-grok", providers = null)))
  check(!LiveRobotMode.active(JSONObject().put("live", JSONObject().put("providers", table()).put("robot", JSONObject().put("enabled", true)
    .put("endpoint", "http://192.168.1.20:8787").put("tokenConfigured", true))))) { "no selected profile" }
  println("PASS robot mode: enabled, endpoint, token and the selected provider's robot capability; without the table only MOSS-Live")

  // Gemini Live with the table: robot mode opens with the camera like MOSS-Live, video is accepted,
  // the emergency stop is there; standby, engine reconnect and silent context are not.
  val g = Talk("gemini-live") { settings("gemini-live") }
  try {
    val request = g.open()
    check(request.params.getString("video") == "camera") { request.params.toString() }
    check(g.view.robotMode && g.view.json().getBoolean("robotMode"))
    check(g.view.videoSources == listOf("screen", "camera") && g.view.json().getJSONArray("videoSources").toString() == """["screen","camera"]""")
    g.talk.setVideo("screen"); g.talk.setVideo("camera"); g.talk.setVideo("none"); g.talk.setVideo("camera")
    check(g.client.sent("audio.live.video").map { it.params.getString("source") } == listOf("screen", "camera", "none", "camera"))
    check(g.talk.robotStop("user") && g.client.sent("audio.live.robot").single().params.getString("action") == "stop")
    for (mode in listOf("hot", "cold", "wake")) check(code { g.talk.setStandby(mode) } == "UNSUPPORTED_PROFILE") { mode }
    check(g.client.sent("audio.live.standby").isEmpty())
    g.stir()
    check(g.delivery.submitted.size == 1 && g.client.sent("audio.live.context").isEmpty()) { "no silent context: ${g.client.sent("audio.live.context")}" }
    // A lock stops the robot (once), like with MOSS-Live.
    check(g.client.sent("audio.live.robot").map { it.params.getString("reason") } == listOf("user", "locked"))
    // The engine reports its phases; they are shown, but nothing is treated as an engine-side reconnect.
    g.client.live(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
    check(g.view.lifecycle == "active" && g.view.connection.phase == "reconnecting")
    g.client.live(JSONObject().put("kind", "Connection").put("phase", "connected"))
    // A lost connection is retried by Live Talk itself: the driver does not reconnect.
    val before = g.client
    g.client.closed("NETWORK_FAILED")
    check(g.view.lifecycle == "connecting" && g.view.connection.phase == "reconnecting" && g.view.connection.attempt == 1) { g.view.connection.toString() }
    check(g.view.robotMode) { "robot mode holds while reconnecting" }
    delay(1_700)
    check(AudioClient.latest !== before) { "Live Talk reopens the session" }
    g.client = AudioClient.latest; g.client.listener.connected()
    check(g.ready().params.getString("video") == "camera") { "the user's camera choice is restored" }
    g.talk.close()
    check(g.client.sent("audio.live.robot").single().params.getString("reason") == "live_closed")
    println("PASS gemini-live with the table: robot mode opens with video=camera, setVideo and E-Stop work; no standby (UNSUPPORTED_PROFILE), no engine reconnect, no silent context")
  } finally { g.close() }

  // The same table with robot mode off: video is there, the default stays the engine's.
  val plain = Talk("gemini-live") { settings("gemini-live", robot = false) }
  try {
    check(!plain.open().params.has("video"))
    check(!plain.view.robotMode && plain.view.videoSources == listOf("screen", "camera"))
    plain.talk.setVideo("camera")
    check(plain.client.sent("audio.live.video").single().params.getString("source") == "camera")
    plain.talk.close()
    check(plain.client.sent("audio.live.robot").isEmpty())
    println("PASS gemini-live with the table, robot off: video on request, the engine's default video, no robot IPC")
  } finally { plain.close() }

  // Gemini Live without the table (an older Taku Audio): as before the table existed.
  val legacy = Talk("gemini-live") { settings("gemini-live", providers = null) }
  try {
    check(!legacy.open().params.has("video"))
    check(!legacy.view.robotMode && legacy.view.videoSources.isEmpty() && legacy.view.json().getJSONArray("videoSources").length() == 0)
    for (source in listOf("screen", "camera", "none")) check(code { legacy.talk.setVideo(source) } == "VIDEO_UNSUPPORTED") { source }
    check(code { legacy.talk.setStandby("cold") } == "UNSUPPORTED_PROFILE")
    legacy.stir()
    check(legacy.client.sent("audio.live.video").isEmpty() && legacy.client.sent("audio.live.standby").isEmpty() && legacy.client.sent("audio.live.context").isEmpty())
    legacy.client.closed("NETWORK_FAILED")
    check(legacy.view.lifecycle == "connecting" && legacy.view.connection.attempt == 1)
    legacy.talk.close()
    check(legacy.client.sent("audio.live.robot").isEmpty())
    println("PASS gemini-live without the table: VIDEO_UNSUPPORTED, robot mode off, UNSUPPORTED_PROFILE, own reconnect, no silent context")
  } finally { legacy.close() }

  // Grok via fal: nothing changes, with or without the table.
  for (providers in listOf<Any?>(table(), null)) {
    val grok = Talk("fal-grok") { settings("fal-grok", providers) }
    try {
      check(!grok.open().params.has("video"))
      check(!grok.view.robotMode && grok.view.videoSources.isEmpty())
      for (source in listOf("screen", "camera", "none")) check(code { grok.talk.setVideo(source) } == "VIDEO_UNSUPPORTED") { source }
      check(code { grok.talk.setStandby("hot") } == "UNSUPPORTED_PROFILE")
      grok.stir()
      check(grok.client.sent("audio.live.context").isEmpty() && grok.client.sent("audio.live.video").isEmpty())
      grok.client.closed("NETWORK_FAILED")
      check(grok.view.lifecycle == "connecting" && grok.view.connection.attempt == 1)
      grok.talk.close()
      check(grok.client.sent("audio.live.robot").isEmpty())
    } finally { grok.close() }
  }
  println("PASS fal-grok: no video, robot mode, standby or silent context, and its own reconnect, with and without the table")

  // MOSS-Live: the same with the table, without it, and with no settings read at all.
  val reads = listOf<suspend () -> JSONObject?>({ settings("moss-live") }, { settings("moss-live", providers = null) }, { null })
  for ((index, read) in reads.withIndex()) {
    val moss = Talk("moss-live", read)
    try {
      val request = moss.open()
      if (index < 2) check(request.params.getString("video") == "camera" && moss.view.robotMode) else check(!request.params.has("video") && !moss.view.robotMode)
      check(moss.view.videoSources == listOf("screen", "camera")) { "read $index: ${moss.view.videoSources}" }
      moss.talk.setVideo("screen")
      check(moss.client.sent("audio.live.video").single().params.getString("source") == "screen")
      moss.stir()
      val notes = moss.client.sent("audio.live.context").map { it.params.getString("text") }
      check(notes.any { it.contains("Searching coffee shops") } && notes.any { it.contains("screen sharing is active") } &&
        notes.any { it.contains("now locked") } && notes.any { it.contains("unlocked again") }) { "read $index: $notes" }
      moss.talk.setStandby("hot")
      check(moss.client.sent("audio.live.standby").single().params.getString("mode") == "hot")
      val client = moss.client
      client.closed("NETWORK_FAILED")
      check(moss.view.lifecycle == "disconnected") { "read $index: an engine close is final" }
      delay(1_700)
      check(AudioClient.latest === client) { "read $index: no second retry layer" }
    } finally { moss.close() }
  }
  println("PASS moss-live: video, robot mode, standby, silent context and engine reconnect are the same with the table, without it and with no read")

  // A provider with one video source: only that source (and off) is accepted.
  val single = Talk("camera-live") { settings("camera-live", JSONObject().put("camera-live", row(camera = true, transport = "jpeg_frames"))) }
  try {
    single.open()
    check(single.view.videoSources == listOf("camera"))
    check(code { single.talk.setVideo("screen") } == "VIDEO_UNSUPPORTED")
    single.talk.setVideo("camera"); single.talk.setVideo("none")
    check(single.client.sent("audio.live.video").map { it.params.getString("source") } == listOf("camera", "none"))
    println("PASS one video source: the other is refused with VIDEO_UNSUPPORTED, off is accepted")
  } finally { single.close() }

  // A failed read never breaks the session: the provider gets the rule from before the table.
  val failing = Talk("gemini-live") { throw IllegalStateException("Taku Audio is not installed") }
  try {
    check(!failing.open().params.has("video"))
    check(failing.view.lifecycle == "active" && !failing.view.robotMode && failing.view.videoSources.isEmpty())
    check(code { failing.talk.setVideo("camera") } == "VIDEO_UNSUPPORTED")
    println("PASS settings read failed: the session runs with the rule from before the table")
  } finally { failing.close() }

  // A slow read delays the open by at most 1.5 s; until it answers the old rule holds, then the table applies.
  val gate = CompletableDeferred<JSONObject?>()
  val slow = Talk("gemini-live") { gate.await() }
  try {
    slow.talk.begin(null); slow.bind()
    check(slow.client.sent("audio.session.open").isEmpty())
    delay(1_700)
    check(!slow.ready().params.has("video"))
    check(slow.view.lifecycle == "active" && slow.view.videoSources.isEmpty() && code { slow.talk.setVideo("camera") } == "VIDEO_UNSUPPORTED")
    gate.complete(settings("gemini-live", robot = false))
    check(slow.view.videoSources == listOf("screen", "camera")) { "the answer reaches the snapshot" }
    slow.talk.setVideo("camera")
    check(slow.client.sent("audio.live.video").single().params.getString("source") == "camera")
    println("PASS settings read slow: the open waits at most 1.5 s, the old rule holds meanwhile, the table applies once it answers")
  } finally { slow.close() }

  // The table is kept for the conversation: a later entry whose read fails does not lose it.
  var answer: JSONObject? = settings("gemini-live", robot = false)
  val kept = Talk("gemini-live") { answer }
  try {
    kept.open()
    kept.client.closed("PROVIDER_BILLING")
    check(kept.view.lifecycle == "failed")
    answer = null
    kept.talk.begin(null)
    check(kept.view.provider == null && kept.view.videoSources.isEmpty()) { "no provider, no sources" }
    kept.bind(); kept.ready()
    check(kept.view.videoSources == listOf("screen", "camera"))
    kept.talk.setVideo("screen")
    check(kept.client.sent("audio.live.video").single().params.getString("source") == "screen")
    println("PASS capability table: read once per entry and kept for the conversation when a later read fails")
  } finally { kept.close() }
}
