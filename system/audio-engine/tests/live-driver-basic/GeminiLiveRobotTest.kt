// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import okhttp3.WebSocket
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue

private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
private fun Any.set(name: String, value: Any?) = field(name).set(this, value)
private fun Any.get(name: String): Any? = field(name).get(this)
private fun Any.invoke(name: String, vararg args: Any?): Any? = try {
  javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
} catch(error: java.lang.reflect.InvocationTargetException) { throw error.cause ?: error }
private fun GeminiLiveDriver.drain() {
  @Suppress("UNCHECKED_CAST") val queue = get("work") as ArrayBlockingQueue<Any>
  while(true) invoke("handle", queue.poll() ?: break)
}
private fun GeminiLiveDriver.socket() = get("socket") as WebSocket
private fun GeminiLiveDriver.sent(): List<JSONObject> = socket().messages.map(::JSONObject)
private fun GeminiLiveDriver.message(json: String) { invoke("handleMessage", JSONObject(json)); drain() }
private fun GeminiLiveDriver.bridge() = get("robot") as LiveRobotBridge
private fun GeminiLiveDriver.io() = get("io") as LiveAudioIo
private fun GeminiLiveDriver.setup() = invoke("setup") as JSONObject
private fun GeminiLiveDriver.declarations(): List<JSONObject> = setup().getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").let { all -> List(all.length()) { all.getJSONObject(it) } }
private fun GeminiLiveDriver.instructions() = setup().getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
/** The `toolResponse` the model got for [call], or null. */
private fun GeminiLiveDriver.response(call: String): JSONObject? = sent().mapNotNull { it.optJSONObject("toolResponse") }
  .flatMap { r -> r.getJSONArray("functionResponses").let { all -> List(all.length()) { all.getJSONObject(it) } } }.lastOrNull { it.getString("id") == call }
private fun GeminiLiveDriver.result(call: String): JSONObject? = response(call)?.getJSONObject("response")?.getJSONObject("result")
private fun GeminiLiveDriver.pictures() = sent().mapNotNull { it.optJSONObject("realtimeInput")?.optJSONObject("video") }
/** The complete client turns sent for the robot (a late result, the stall reminder). */
private fun GeminiLiveDriver.turns() = sent().mapNotNull { it.optJSONObject("clientContent") }.filter { it.getBoolean("turnComplete") }
  .map { it.getJSONArray("turns").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text") }
/** Opening context sent without a turn (history, a robot note for a new connection). */
private fun GeminiLiveDriver.seeds() = sent().mapNotNull { it.optJSONObject("clientContent") }.filter { !it.getBoolean("turnComplete") }
  .flatMap { c -> c.getJSONArray("turns").let { all -> List(all.length()) { all.getJSONObject(it).getJSONArray("parts").getJSONObject(0).getString("text") } } }
private fun GeminiLiveDriver.call(id: String, name: String, args: String = "{}") =
  message("""{"toolCall":{"functionCalls":[{"id":"$id","name":"$name","args":$args}]}}""")
private fun GeminiLiveDriver.heard(text: String, final: Boolean = true) =
  message(JSONObject().put("serverContent", JSONObject().put(if(final) "inputTranscription" else "interimInputTranscription", JSONObject().put("text", text))).toString())
/** The microphone's own voice detection reports that the user started to speak. */
private fun GeminiLiveDriver.speechStarts() = (io().get("listener") as LiveAudioIo.Listener).localSpeechStarted()
private fun GeminiLiveDriver.share() = get("video") as LiveVideoShare
private fun failure(block: () -> Unit): String? = try { block(); null } catch(error: AudioFailure) { error.code }

private class Rig(val driver: GeminiLiveDriver, val link: FakeLink, val runner: ManualRunner, val events: MutableList<LiveAudioEvent>) {
  val capture: LiveVideoIo get() = LiveVideoIo.last!!
  /** One camera or screen picture from the running capture, as its callback hands it over. */
  fun picture(bytes: Int = 600, source: String = "camera") {
    capture.listener.frame(capture.captures.last(), source, SystemClock.now * 1000, true, ByteArray(bytes) { 7 }); driver.drain()
  }
  /** Time passes; a running camera keeps delivering pictures meanwhile, and the worker's periodic robot check runs. */
  fun tick(ms: Long, pictures: Boolean = true) {
    var left = ms
    while(left > 0) {
      val step = minOf(left, 500L); SystemClock.now += step; left -= step
      if(pictures && capture.source != "none") picture()
      driver.bridge().turn(SystemClock.now); driver.drain()
    }
  }
  fun videos() = events.filterIsInstance<LiveAudioEvent.Video>()
  fun robots() = events.filterIsInstance<LiveAudioEvent.Robot>()
  /** A robot call, run to its result. */
  fun complete(id: String, name: String, args: String = "{}") { driver.call(id, name, args); runner.run(); driver.drain() }
}
private fun rig(robot: Boolean = true, video: String? = null, fps: Int = 4): Rig {
  KeyguardManager.locked = false
  val link = FakeLink(); val runner = ManualRunner(); val events = mutableListOf<LiveAudioEvent>()
  val driver = GeminiLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "gemini-live", video = video), if(robot) RobotMode(link, fps, runner) else null)
  driver.set("sink", object : AudioDriver.Sink {
    override fun ready() {}; override fun text(text: String, final: Boolean) {}
    override fun completed() {}; override fun failed(code: String) { error(code) }; override fun released(restored: Boolean) {}
    override fun live(event: LiveAudioEvent) { events.add(event) }
  })
  driver.set("socket", WebSocket())
  driver.message("""{"setupComplete":{}}""")
  check(driver.get("connected") == true) { "Gemini fixture did not become ready" }
  return Rig(driver, link, runner, events)
}
private const val WALK = """{"intent":"drive","distance_cm":50}"""

/**
 * GeminiLiveDriver with video and robot mode against a scripted gateway: the session setup with and
 * without robot mode, pictures on the wire, backpressure that only ever drops pictures, the five robot
 * tools through the shared fast path, and every stop the MOSS-Live driver has (voice, emergency, lock,
 * lost picture, mute, a retired connection, close). Android, the socket, the capture and the gateway are
 * fakes; nothing here proves how the real provider reacts.
 */
fun main() {
  AstraSettings.on = true
  try {
    val r = rig()
    val brain = SharedRobotBrain.current
    val setup = r.driver.setup()
    check(brain.config == setup.toString() && setup.getString("model") == "models/gemini-4-live")
    check("custom" !in setup.toString() && "replace" in setup.toString() && "continue_goal" in setup.toString())
    check(r.driver.declarations().map { it.getString("name") } == listOf("taku_agent") + RobotProtocol.SHARED_TOOLS)
    val shared = r.driver.get("shared") as GeminiRobotSession
    fun astra(id: String, name: String, args: String = "{}") {
        brain.post(SharedRobotBrain.Proposal(brain.revision, id, name, args, ""))
        r.driver.drain()
    }
    val state = JSONObject("""{"imu":{"roll_deg":3,"yaw_deg":22},"odom":{"x_cm":4},"joints_19":{"head":2},"truth":"hidden"}""")
    r.driver.bridge().get("fast")!!.set("lastState", state)
    r.picture()
    val sensors = brain.events.single { it.first == "state" }.second
    check("roll_deg" in sensors && "x_cm" in sensors && "head" in sensors && "yaw_deg" !in sensors && "truth" !in sensors)
    check(sensors in r.driver.seeds())
    check(brain.frames.single().contentEquals(ByteArray(600) { 7 }))
    r.driver.heard("go forward and then turn right")
    check(brain.events.contains("user" to "go forward and then turn right"))
    val old = SharedRobotBrain.Proposal(brain.revision, "astra-stale", RobotProtocol.EXECUTE_MOTION, WALK, "")
    r.driver.call("forward", RobotProtocol.EXECUTE_MOTION, WALK)
    r.driver.call("right", RobotProtocol.EXECUTE_MOTION, """{"intent":"turn","angle_deg":45}""")
    brain.post(old); r.driver.drain()
    check(r.runner.tasks.size == 1)
    r.runner.run(); r.driver.drain()
    check(r.link.started.size == 1 && r.driver.result("forward")!!.getInt("queued_steps") == 1)
    r.runner.run(); r.driver.drain()
    check(r.link.started.map { it.second.getString("intent") } == listOf("drive", "turn"))
    check(brain.events.count { it.first == "call" } == 2 && brain.events.count { it.first == "result" } == 2)
    r.picture()
    r.driver.heard("forward")
    astra("astra-current", RobotProtocol.EXECUTE_MOTION, WALK)
    r.runner.run(); r.driver.drain()
    check(r.link.started.size == 3 && r.driver.response("astra-current") == null)
    shared.flush()
    check(r.driver.seeds().any { "astra-current" in it && "motion_done" in it })
    check(r.driver.turns().isEmpty()) { "private calls and receipts must not prompt speech" }
    check(r.driver.response("right")!!.getJSONObject("response").getString("scheduling") == "SILENT")
    r.picture()
    brain.post(SharedRobotBrain.Proposal(brain.revision, "", "", "{}", "private detail"))
    r.driver.drain()
    val progress = """{"message":"Found the entrance","continue_goal":true}"""
    astra("update",RobotProtocol.REPORT,progress)
    r.driver.heard("How is it going?")
    r.picture()
    astra("update-2", RobotProtocol.REPORT, """{"message":"Path blocked","continue_goal":true}""")
    shared.flush()
    check("Path blocked" in r.driver.turns().single())
    check(r.driver.turns().single().let { "Found the entrance" in it && "private detail" !in it && "astra-current" !in it })
    check(brain.waitingForFrame && r.link.started.size == 3)
    r.picture()
    astra("duplicate",RobotProtocol.REPORT,progress)
    shared.flush()
    check(r.driver.turns().size == 1)
    r.picture()
    r.driver.heard("walk twice")
    r.driver.call("a", RobotProtocol.EXECUTE_MOTION, WALK)
    r.driver.call("b", RobotProtocol.EXECUTE_MOTION, WALK)
    r.driver.call("stop-all", RobotProtocol.STOP)
    r.runner.run(); r.driver.drain()
    check(r.link.started.size == 3 && !r.driver.result("b")!!.getBoolean("ok"))
    r.driver.heard("walk")
    r.driver.call("free-text", RobotProtocol.EXECUTE_MOTION, """{"intent":"custom","instruction":"forward"}""")
    check(!r.driver.result("free-text")!!.getBoolean("ok"))
    r.driver.call("halt", RobotProtocol.STOP)
    r.driver.call("still-stopped", RobotProtocol.EXECUTE_MOTION, WALK)
    check(!r.driver.result("still-stopped")!!.getBoolean("ok"))
    r.driver.heard("walk twice")
    r.driver.call("first", RobotProtocol.EXECUTE_MOTION, WALK)
    r.driver.call("second", RobotProtocol.EXECUTE_MOTION, WALK)
    val beforeSpeech = brain.cancellations
    r.driver.speechStarts()
    r.driver.heard("how is it going?")
    check(brain.cancellations == beforeSpeech) { "speech is context, not an executor cancellation" }
    val beforeCorrection = r.link.started.size
    r.driver.heard("change that to turning")
    astra("instead", RobotProtocol.EXECUTE_MOTION, """{"intent":"turn","angle_deg":20,"operation":"replace"}""")
    r.runner.run(); r.driver.drain()
    check(!r.driver.result("second")!!.getBoolean("ok") && r.driver.response("instead") == null)
    check(r.link.started.size == beforeCorrection + 1 && r.link.started.last().second.let {
        it.getString("intent") == "turn" && !it.has("operation")
    }) { "Astra replaced a queued Gemini sequence before the first move reached the gateway" }
    r.picture()
    astra("background", RobotProtocol.EXECUTE_MOTION, WALK)
    r.driver.call("foreground", RobotProtocol.EXECUTE_MOTION, """{"intent":"turn","angle_deg":35}""")
    r.runner.run(); r.driver.drain()
    r.runner.run(); r.driver.drain()
    check(r.link.started.takeLast(2).map { it.second.getString("intent") } == listOf("drive", "turn"))
    r.picture()
    astra("background-2", RobotProtocol.EXECUTE_MOTION, WALK)
    r.driver.call("revise", RobotProtocol.EXECUTE_MOTION, """{"intent":"turn","angle_deg":40,"operation":"replace"}""")
    r.runner.run(); r.driver.drain()
    check(r.link.started.last().second.getInt("angle_deg") == 40 && r.driver.result("revise")!!.getBoolean("ok"))
    r.picture()
    val beforePause = r.link.stops
    astra("pause", RobotProtocol.STOP, """{"continue_goal":true}""")
    check(r.link.stops == beforePause + 1 && brain.waitingForFrame)
    r.driver.call("too-early", RobotProtocol.EXECUTE_MOTION, WALK)
    check(!r.driver.result("too-early")!!.getBoolean("ok"))
    r.picture()
    astra("after-pause", RobotProtocol.EXECUTE_MOTION, WALK)
    r.runner.run(); r.driver.drain()
    check(r.link.started.last().second.getString("intent") == "drive")
    r.picture()
    astra("clarify", RobotProtocol.ASK_USER, """{"question":"Which destination?"}""")
    shared.flush()
    check(r.driver.turns().last().let { "Which destination?" in it && "robot_ask_user" !in it && "task_id" !in it })
    r.driver.call("before-answer", RobotProtocol.EXECUTE_MOTION, WALK)
    check(!r.driver.result("before-answer")!!.getBoolean("ok") && r.runner.tasks.isEmpty())
    r.driver.heard("the one by the door")
    r.complete("after-answer", RobotProtocol.EXECUTE_MOTION, WALK)
    check(r.driver.result("after-answer")!!.getBoolean("ok"))
    // The fast path may complete a socket stop before the worker has parsed continue_goal.
    r.driver.invoke("incoming", 0L, """{"toolCall":{"functionCalls":[{"id":"early","name":"robot_stop","args":{"continue_goal":true}}]}}""")
    r.driver.drain()
    check(brain.waitingForFrame && r.driver.result("early")!!.getBoolean("ok"))
    r.driver.live(LiveAudioCommand.RobotStop("gui"))
    r.picture()
    r.driver.call("still-latched", RobotProtocol.EXECUTE_MOTION, WALK)
    check(!r.driver.result("still-latched")!!.getBoolean("ok") && r.runner.tasks.isEmpty())
    r.driver.heard("another step")
    val latest = old.copy(callId = "astra-disabled", revision = brain.revision)
    AstraSettings.on = false
    brain.post(latest); r.driver.drain()
    check(r.runner.tasks.isEmpty())
    println("PASS shared Gemini/Astra direct moves, observation, ordered queue, two-way replacement, tactical stop, clarification and emergency fence")
  } finally { AstraSettings.on = false }
  // --- Session setup ---
  rig(robot = false).let { off ->
    val names = off.driver.declarations().map { it.getString("name") }
    check(names == listOf("taku_agent")) { "robot mode off declares no robot tool: $names" }
    check("Robot mode" !in off.driver.instructions() && "robot_" !in off.driver.setup().toString()) { "robot mode off leaves the setup free of robot rules" }
    check(off.driver.setup().getString("model") == GeminiLiveDriver.MODEL && GeminiLiveDriver.MODEL == "models/gemini-3.8-live") { "the default model" }
    check(off.driver.setup().getJSONObject("contextWindowCompression").has("slidingWindow")) { "a session that may carry video compresses its context instead of ending" }
    check(off.runner.beat == null && off.link.heartbeats == 0 && LiveVideoIo.last?.let { it.captures.isEmpty() || off.driver.get("video") != null } != false) { "no heartbeat without robot mode" }
    check(off.videos().isEmpty()) { "a plain conversation opens without video" }
  }
  rig().let { on ->
    val tools = on.driver.declarations()
    check(tools.map { it.getString("name") } == listOf("taku_agent") + RobotProtocol.TOOLS) { "robot mode declares the five tools after taku_agent" }
    val byName = tools.associateBy { it.getString("name") }
    check(RobotProtocol.TASK_TOOLS.all { byName.getValue(it).getString("behavior") == "NON_BLOCKING" }) { "a motion runs while the model keeps talking" }
    check(listOf(RobotProtocol.GESTURE, RobotProtocol.STOP).all { byName.getValue(it).getString("behavior") == "BLOCKING" }) { "a gesture and a stop are answered before the model goes on" }
    val walk = byName.getValue(RobotProtocol.EXECUTE_MOTION).getJSONObject("parameters")
    check(walk.getString("type") == "OBJECT" && walk.getJSONObject("properties").getJSONObject("distance_cm").getString("type") == "NUMBER" &&
      walk.getJSONObject("properties").getJSONObject("speed").getString("type") == "INTEGER" && walk.getJSONObject("properties").getJSONObject("intent").getString("type") == "STRING" &&
      byName.getValue(RobotProtocol.PLAY_MOTION).getJSONObject("parameters").getJSONObject("properties").getJSONObject("loop").getString("type") == "BOOLEAN") { "Gemini schema types are upper case" }
    check(!byName.getValue(RobotProtocol.STOP).has("parameters") && !byName.getValue(RobotProtocol.RECOVER).has("parameters")) { "a tool without arguments declares no parameters" }
    val rules = on.driver.instructions()
    check(rules.endsWith(RobotProtocol.INSTRUCTIONS) && "fallen: true" in rules && "viewing angle" in rules) { "the shared robot rules, with the fall rule from the phone test" }
    val other = GeminiLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "gemini-live"), null, "models/gemini-robotics-er-2-streaming-preview")
    check(other.setup().getString("model") == "models/gemini-robotics-er-2-streaming-preview") { "another Gemini Live model is one constructor argument" }
  }
  println("PASS Gemini setup: robot mode off leaves the setup free of robot tools and rules; on, the five tools follow taku_agent (motions NON_BLOCKING, gesture and stop BLOCKING, upper-case schema types) with the shared rules; the model id is one configuration point")

  // --- Video: source, form, rate, wire ---
  rig().let { on ->
    check(on.capture.source == "camera" && on.capture.output == LiveVideoIo.Output.JPEG) { "robot mode opens with the camera, as JPEG pictures" }
    check(on.capture.fps == 1 && on.driver.cameraFps == 1) { "the robot's 4 fps setting stays within the 1 picture per second Gemini takes in: ${on.capture.fps}" }
    check(on.videos().map { it.phase } == listOf("switching", "active") && on.videos().last().let { it.source == "camera" && it.active }) { "the camera is reported switching, then active: ${on.videos()}" }
    on.picture(bytes = 300)
    val video = on.driver.sent().last().getJSONObject("realtimeInput")
    check(video.keySet() == setOf("video") && video.getJSONObject("video").keySet() == setOf("mimeType", "data") &&
      video.getJSONObject("video").getString("mimeType") == "image/jpeg" &&
      java.util.Base64.getDecoder().decode(video.getJSONObject("video").getString("data")).let { it.size == 300 && it.all { b -> b == 7.toByte() } }) { "one picture is realtimeInput.video with a JPEG blob: $video" }
    check(on.driver.sent().none { it.toString().contains("mediaChunks") }) { "the deprecated mediaChunks field is never used" }
    // The user switches to the screen and off again.
    on.driver.live(LiveAudioCommand.SetVideo("screen")); on.driver.drain()
    check(on.capture.source == "screen" && on.videos().last().let { it.source == "screen" && it.active }) { "the screen replaces the camera" }
    on.picture(source = "camera")
    check(on.driver.pictures().size == 1) { "a picture of the capture that was replaced is never sent" }
    on.picture(source = "screen")
    check(on.driver.pictures().size == 2) { "the screen's pictures go out the same way" }
    on.driver.live(LiveAudioCommand.SetVideo("none")); on.driver.drain()
    check(on.videos().last().let { it.source == "none" && !it.active && it.phase == "off" }) { "video off" }
    on.driver.live(LiveAudioCommand.RequestKeyframe("test")); on.driver.drain()
    KeyguardManager.locked = true
    check(failure { on.driver.live(LiveAudioCommand.SetVideo("camera")) } == "DEVICE_LOCKED") { "no video starts on a locked phone" }
    KeyguardManager.locked = false
    check(failure { on.driver.live(LiveAudioCommand.SetStandby("hot")) } == "UNSUPPORTED_PROFILE") { "standby stays unsupported, as the capability table says" }
  }
  rig(robot = false).let { plain ->
    check(failure { plain.driver.live(LiveAudioCommand.RobotStop("gui")) } == RobotCodes.DISABLED) { "an emergency stop without robot mode is refused as off" }
    plain.driver.live(LiveAudioCommand.SetVideo("camera")); plain.driver.drain()
    check(plain.capture.source == "camera" && plain.capture.fps == 1 && plain.videos().last().active) { "a plain Gemini conversation can share the camera too" }
    plain.picture()
    check(plain.driver.pictures().size == 1) { "and its pictures go out" }
  }
  rig(video = "screen").let { restored ->
    check(restored.capture.source == "screen") { "a source chosen earlier in the conversation is restored, also in robot mode" }
  }
  rig(video = "none").let { none ->
    check(none.videos().isEmpty()) { "video switched off earlier stays off, also in robot mode" }
    none.driver.call("w-none", RobotProtocol.EXECUTE_MOTION, WALK)
    check(none.link.started.isEmpty() && none.driver.result("w-none")!!.let { it.getString("code") == "CAMERA_UNAVAILABLE" && it.getString("error") == "camera_not_active" }) { "MOZI does not walk unseen" }
  }
  println("PASS Gemini video: robot mode opens with the camera as JPEG at 1 picture per second; a picture is realtimeInput.video {mimeType: image/jpeg, data}; camera, screen and none switch; a locked phone, a replaced capture and robot mode off are handled; standby stays unsupported")

  // --- Backpressure: a picture is sized to what the connection sends, and only pictures are ever dropped ---
  rig().let { busy ->
    val socket = busy.driver.socket()
    fun audio() = failure { busy.driver.invoke("send", JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject().put("data", "AAAA")))) }
    val first = LiveFrameBackpressure.fileBytes(LiveFrameBackpressure.HOLD_MAX.toInt())
    check(busy.capture.pictureBudget == first && busy.driver.share().budget == first) { "a new connection's first pictures are small: the capture is told ${busy.capture.pictureBudget}" }
    socket.queuedBytes = 20_000
    busy.picture()
    check(busy.driver.pictures().isEmpty() && audio() == null) { "a congested connection drops the picture and still takes the microphone" }
    socket.queuedBytes = 0
    busy.picture(bytes = 30_000)
    check(busy.driver.pictures().isEmpty() && audio() == null) { "a picture larger than an unmeasured connection may carry is dropped, not queued in front of the microphone" }
    busy.picture(bytes = 12_000)
    val small = socket.messages.last { "\"video\"" in it }.length.toLong()
    check(busy.driver.pictures().size == 1 && small <= LiveFrameBackpressure.HOLD_MAX) { "a picture within the budget goes ($small bytes)" }
    socket.queuedBytes = small
    busy.picture()
    check(busy.driver.pictures().size == 1 && audio() == null) { "no second picture while the first is still in the queue" }
    // The picture left within 20 ms: the connection is fast, and the capture may send full pictures.
    SystemClock.now += 20; socket.queuedBytes = 0
    check(audio() == null && busy.capture.pictureBudget == LiveFrameBackpressure.fileBytes(LiveFrameBackpressure.frameLimit())) { "a fast connection earns full-size pictures: ${busy.capture.pictureBudget}" }
    busy.picture(bytes = 80_000)
    check(busy.driver.pictures().size == 1) { "a picture larger than the audio that may wait behind it never goes, however fast the connection" }
    busy.picture(bytes = 50_000)
    val size = socket.messages.last { "\"video\"" in it }.length.toLong()
    check(busy.driver.pictures().size == 2 && size > LiveFrameBackpressure.AUDIO_MAX) { "one full picture alone is larger than the microphone's whole allowance ($size bytes)" }
    socket.queuedBytes = size
    check(audio() == null) { "the picture on its way out is not the microphone's backlog: the session goes on" }
    socket.queuedBytes = size + LiveFrameBackpressure.AUDIO_MAX
    check(audio() == null) { "the microphone keeps its full allowance beside the picture" }
    // A tool answer is a control message on the same socket: it goes out too.
    busy.driver.call("g-busy", RobotProtocol.GESTURE, """{"gesture":"wave"}"""); busy.runner.run(); busy.driver.drain()
    check(busy.driver.result("g-busy")?.optBoolean("ok") == true) { "a robot answer is sent while a picture is queued" }
    socket.queuedBytes = size + LiveFrameBackpressure.AUDIO_MAX + LiveFrameBackpressure.EXTRA_MAX + 1
    check(audio() == "QUEUE_BACKLOG") { "a backlog beyond the limit and everything a picture can be forgiven still ends the session" }
    // This picture took four seconds to leave: the connection is slow, and the next pictures shrink to what it carries.
    SystemClock.now += 4_000; socket.queuedBytes = 0
    check(audio() == null && busy.capture.pictureBudget < LiveFrameBackpressure.fileBytes(size.toInt()) && busy.capture.pictureBudget >= first) {
      "a slow connection gets smaller pictures again: ${busy.capture.pictureBudget}" }
    busy.picture(bytes = 50_000)
    check(busy.driver.pictures().size == 2) { "a full picture is not put in front of the microphone on a slow connection" }
    busy.picture(bytes = 12_000)
    check(busy.driver.pictures().size == 3) { "a small one still goes" }
  }
  EngineConfig.credential = "test-fixture"
  try {
    rig().let { renewed ->
      renewed.picture(bytes = 12_000); SystemClock.now += 20; renewed.driver.invoke("send", JSONObject().put("realtimeInput", JSONObject()))
      check(renewed.capture.pictureBudget > LiveFrameBackpressure.HOLD_MAX) { "measured" }
      renewed.driver.invoke("reconnect"); renewed.driver.message("""{"setupComplete":{}}""")
      check(renewed.capture.pictureBudget == LiveFrameBackpressure.fileBytes(LiveFrameBackpressure.HOLD_MAX.toInt())) { "a new connection is measured afresh: ${renewed.capture.pictureBudget}" }
    }
  } finally { EngineConfig.credential = null }
  rig(robot = false).let { plain ->
    plain.driver.socket().queuedBytes = LiveFrameBackpressure.AUDIO_MAX
    check(failure { plain.driver.invoke("send", JSONObject().put("realtimeInput", JSONObject())) } == null) { "48000 queued bytes are allowed, as before" }
    plain.driver.socket().queuedBytes = LiveFrameBackpressure.AUDIO_MAX + 1
    check(failure { plain.driver.invoke("send", JSONObject().put("realtimeInput", JSONObject())) } == "QUEUE_BACKLOG") { "48001 are not, as before" }
  }
  println("PASS Gemini backpressure: a new or slow connection gets small pictures and a fast one full pictures; a picture over the budget or on a congested connection is dropped, never queued; a picture in the queue is not counted as microphone backlog; the microphone's own 48000-byte limit ends the session as before")

  // --- The five robot tools through the shared fast path ---
  rig().let { robot ->
    robot.picture()
    robot.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    check(robot.driver.response("w-1") == null && robot.runner.tasks.size == 1) { "a motion is not answered before it has run" }
    robot.runner.run(); robot.driver.drain()
    check(robot.link.started.single().let { it.first == "execute_motion" && it.second.getString("intent") == "drive" && it.second.getLong("expected_stop_epoch") == 3L }) { "the walk reaches the gateway fenced by its stop epoch: ${robot.link.started}" }
    val walk = robot.driver.response("w-1")!!
    check(walk.getString("name") == RobotProtocol.EXECUTE_MOTION && walk.getJSONObject("response").getString("scheduling") == "WHEN_IDLE" &&
      robot.driver.result("w-1")!!.let { it.getBoolean("ok") && it.getString("outcome") == RobotProtocol.MOTION_DONE && it.getString("next") == RobotProtocol.NEXT_MOVE }) { "the result returns as a toolResponse the model acts on when idle: $walk" }
    check(robot.link.nav == "arrived" && robot.driver.result("w-1")!!.getJSONObject("state").getString("nav_status") == RobotProtocol.MOTION_DONE &&
      robot.driver.sent().none { saysNavArrived(it.toString()) }) { "CON-635: the gateway's nav_status arrived reaches Gemini as motion_done: $walk" }
    robot.complete("r-1", RobotProtocol.RECOVER)
    check(robot.link.started.last().first == "recover" && robot.driver.result("r-1")!!.getString("outcome") == "recovered") { "robot_recover" }
    robot.complete("p-1", RobotProtocol.PLAY_MOTION, """{"motion_name":"tiktok"}""")
    check(robot.link.started.last().let { it.first == "play_motion" && it.second.getString("motion_name") == "tiktok" } && robot.driver.result("p-1")!!.getBoolean("ok")) { "robot_play_motion" }
    robot.complete("g-1", RobotProtocol.GESTURE, """{"gesture":"wave","duration_s":2}""")
    check(robot.link.gestures.single().getString("gesture") == "wave" && robot.driver.result("g-1")!!.getBoolean("ok") &&
      !robot.driver.response("g-1")!!.getJSONObject("response").has("scheduling")) { "robot_gesture is answered at once, with no scheduling (the model waits for it)" }
    val before = robot.link.stops
    robot.driver.call("s-1", RobotProtocol.STOP)
    check(robot.link.stops == before + 1 && robot.driver.result("s-1")!!.let { it.getBoolean("ok") && it.getString("action") == "stop" } &&
      !robot.driver.response("s-1")!!.getJSONObject("response").has("scheduling")) { "robot_stop stops on receipt and is answered with the gateway's outcome" }
    robot.driver.call("s-1", RobotProtocol.STOP)
    check(robot.link.stops == before + 1 && robot.driver.sent().count { it.optJSONObject("toolResponse")?.toString()?.contains("\"s-1\"") == true } == 1) { "a repeated call is neither run nor answered twice" }
    robot.driver.call("x-1", "robot_fly")
    check(robot.driver.result("x-1")!!.let { !it.getBoolean("ok") && it.getString("code") == RobotCodes.REJECTED && it.getString("error") == "unknown_tool" }) { "an unknown robot tool is refused and the conversation goes on" }
    robot.driver.call("b-1", RobotProtocol.EXECUTE_MOTION, """{"intent":"drive"}""")
    check(robot.driver.result("b-1")!!.let { it.getString("code") == RobotCodes.REJECTED && it.getString("error") == "invalid_argument:distance_cm" }) { "arguments are checked on the phone before anything is sent" }
    check(robot.events.none { it is LiveAudioEvent.Tool }) { "a robot call never becomes a Live Talk tool event" }
    check(failure { robot.driver.message("""{"toolCall":{"functionCalls":[{"id":"","name":"robot_stop","args":{}}]}}""") } == "PROVIDER_PROTOCOL_ERROR") { "a robot call without an id is a protocol error" }
  }
  rig().let { mixed ->
    // taku_agent is untouched beside the robot tools.
    mixed.driver.heard("查一下天气")
    mixed.driver.message("""{"toolCall":{"functionCalls":[{"id":"t-1","name":"taku_agent","args":{"action":"submit","text":"查天气"}}]}}""")
    check(mixed.events.filterIsInstance<LiveAudioEvent.Tool>().single().let { it.callId == "t-1" && it.action == "submit" } && mixed.link.started.isEmpty()) { "taku_agent still goes to Live Talk" }
    check(failure { mixed.driver.message("""{"toolCall":{"functionCalls":[{"id":"u-1","name":"other_tool","args":{}}]}}""") } == "PROVIDER_PROTOCOL_ERROR") { "any other tool is still a protocol error" }
  }
  rig(robot = false).let { off ->
    off.driver.call("w-off", RobotProtocol.EXECUTE_MOTION, WALK)
    check(off.link.started.isEmpty() && off.driver.result("w-off")!!.getString("code") == RobotCodes.DISABLED) { "robot mode off: a robot call is answered ROBOT_DISABLED and nothing is sent to a robot" }
  }
  println("PASS Gemini robot tools: robot_execute_motion, robot_recover, robot_play_motion, robot_gesture and robot_stop run through the shared fast path and are answered as toolResponse (WHEN_IDLE for a motion, none for a tool the model waits for); repeats, unknown tools, bad arguments and robot mode off are handled; taku_agent is untouched")

  // --- The socket thread: robot_stop acts before the worker gets to the frame ---
  rig().let { early ->
    early.picture()
    early.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    val generation = early.driver.get("connectionGeneration") as Long
    val stop = """{"toolCall":{"functionCalls":[{"id":"s-9","name":"robot_stop","args":{}}]}}"""
    early.driver.bridge().peek(generation, stop)
    check(early.link.stops == 1) { "robot_stop stops MOZI on the socket thread, before the frame waits in the worker's queue" }
    early.driver.message(stop)
    check(early.link.stops == 1 && early.driver.result("s-9")!!.getBoolean("ok")) { "the worker recognises the same call and answers it once" }
    early.runner.run(); early.driver.drain()
    check(early.link.started.isEmpty() && early.driver.result("w-1")!!.getString("code") == RobotCodes.STOPPED) { "the walk accepted before the stop never starts after it: ${early.driver.result("w-1")}" }
    early.driver.bridge().peek(generation, """{"serverContent":{"outputTranscription":{"text":"I will call robot_stop"}}}""")
    early.driver.bridge().peek(generation, "not json robot_stop")
    check(early.link.stops == 1) { "talk about robot_stop and an unreadable frame stop nothing" }
  }
  // CON608-R1-M1: the provider's JSON may arrive as a text or as a binary frame. Both go through the driver's real socket
  // listener here, with the worker not running: the stop must not wait for it either way.
  EngineConfig.credential = "test-fixture"
  try {
    for(binary in listOf(false, true)) rig().let { frames ->
      val kind = if(binary) "binary" else "text"
      frames.driver.invoke("reconnect")
      val client = frames.driver.get("client") as okhttp3.OkHttpClient
      val listener = client.listeners.last()
      val socket = frames.driver.socket()
      fun deliver(json: String) { if(binary) listener.onMessage(socket, okio.ByteString(json.toByteArray())) else listener.onMessage(socket, json) }
      deliver("""{"setupComplete":{}}"""); frames.driver.drain(); frames.picture()
      val stops = frames.link.stops
      deliver("""{"toolCall":{"functionCalls":[{"id":"w-1","name":"robot_execute_motion","args":$WALK}]}}""")
      deliver("""{"toolCall":{"functionCalls":[{"id":"s-1","name":"robot_stop","args":{}}]}}""")
      check(frames.link.stops == stops + 1) { "$kind frame: robot_stop stops MOZI on the socket thread, with the worker not running" }
      deliver("""{"toolCall":{"functionCalls":[{"id":"s-1","name":"robot_stop","args":{}}]}}""")
      check(frames.link.stops == stops + 1) { "$kind frame: a repeated robot_stop does not stop twice" }
      frames.driver.drain(); frames.runner.run(); frames.driver.drain()
      check(frames.link.started.isEmpty() && frames.driver.result("w-1")!!.getString("code") == RobotCodes.STOPPED && frames.driver.result("s-1")!!.getBoolean("ok")) {
        "$kind frame: the walk that arrived before the stop and was not yet handled never starts: ${frames.driver.result("w-1")}" }
      // A frame of a connection that has been replaced does nothing at all.
      frames.driver.heard("继续")
      frames.driver.invoke("reconnect")
      val newer = client.listeners.last()
      if(binary) newer.onMessage(frames.driver.socket(), okio.ByteString("""{"setupComplete":{}}""".toByteArray())) else newer.onMessage(frames.driver.socket(), """{"setupComplete":{}}""")
      frames.driver.drain(); frames.picture()
      val before = frames.link.stops
      deliver("""{"toolCall":{"functionCalls":[{"id":"s-old","name":"robot_stop","args":{}}]}}""")
      deliver("""{"toolCall":{"functionCalls":[{"id":"w-old","name":"robot_execute_motion","args":$WALK}]}}""")
      frames.driver.drain(); frames.runner.run(); frames.driver.drain()
      check(frames.link.stops == before && frames.link.started.isEmpty() && frames.driver.response("w-old") == null && frames.driver.response("s-old") == null) {
        "$kind frame: a retired connection's frames neither stop nor move the robot and are not answered" }
    }
  } finally { EngineConfig.credential = null }
  println("PASS Gemini socket thread: a robot_stop call stops the robot before the worker handles its frame, is answered once, and a walk accepted before it never starts; text and binary frames take the same way in (CON608-R1-M1), and a retired connection's frames do nothing")

  // --- Voice stop and the stop latch ---
  rig().let { voice ->
    voice.picture()
    voice.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    voice.driver.heard("停", final = false)
    check(voice.link.stops == 1) { "\"停\" said to a moving robot stops it from the first partial transcript, before the model answers" }
    voice.driver.heard("停", final = false)
    check(voice.link.stops == 1) { "the repeated partial transcript does not stop twice" }
    voice.driver.heard("停")
    voice.runner.run(); voice.driver.drain()
    check(voice.link.started.isEmpty() && voice.driver.result("w-1")!!.let { it.getString("code") == RobotCodes.STOPPED }) { "the walk never starts" }
    voice.driver.call("w-2", RobotProtocol.EXECUTE_MOTION, WALK)
    check(voice.driver.result("w-2")!!.let { it.getString("code") == RobotCodes.STOPPED && it.getString("error") == RobotProtocol.STOPPED_BY_USER && it.getString("next") == RobotProtocol.NEXT_USER_STOPPED }) {
      "after the user's stop every robot command is refused until the user says something new: ${voice.driver.result("w-2")}" }
    voice.driver.heard("好了，继续往前走")
    voice.picture()
    voice.complete("w-3", RobotProtocol.EXECUTE_MOTION, WALK)
    check(voice.link.started.size == 1 && voice.driver.result("w-3")!!.getBoolean("ok")) { "a new instruction opens the latch" }
    voice.driver.heard("don't stop, keep going", final = false)
    check(voice.link.stops == 1) { "a negated stop is not a stop" }
  }
  rig().let { typed ->
    typed.picture()
    typed.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    typed.driver.live(LiveAudioCommand.Text("stop")); typed.driver.drain()
    check(typed.link.stops == 1) { "a typed stop stops a moving robot too" }
  }
  rig().let { button ->
    button.picture()
    button.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    button.driver.live(LiveAudioCommand.RobotStop("gui"))
    check(button.link.stops == 1) { "the emergency stop leaves at once, ahead of the worker's queue" }
    button.runner.run(); button.driver.drain()
    button.driver.call("w-2", RobotProtocol.EXECUTE_MOTION, WALK)
    check(button.link.started.isEmpty() && button.driver.result("w-2")!!.getString("error") == RobotProtocol.STOPPED_BY_USER) { "and latches" }
    // The note about the stop has no silent channel on an open Gemini connection: it rides the next robot answer.
    check(button.driver.response("w-1")!!.getJSONObject("response").getJSONObject("result").getJSONArray("robot_notes").let { it.length() == 1 && it.getString(0) == RobotProtocol.NOTE_USER_STOPPED }) {
      "the stop note reaches the model with the next robot answer: ${button.driver.response("w-1")}" }
    check(!button.driver.result("w-2")!!.has("robot_notes")) { "once" }
    check(button.driver.seeds().isEmpty() && button.driver.turns().isEmpty()) { "and no client turn is sent for it" }
  }
  // CON608-R1-B1: the emergency stop while the user is already speaking. The words that were under way when the stop
  // was made are not a new instruction, whether or not any transcript of them had arrived yet.
  for(interim in listOf(false, true)) rig().let { same ->
    val case = if(interim) "an interim transcript before the stop" else "no transcript before the stop"
    same.picture()
    same.driver.speechStarts()
    if(interim) same.driver.heard("往前", final = false)
    same.driver.live(LiveAudioCommand.RobotStop("gui"))
    // The microphone's voice detection may report the same speech again; it is still the same utterance.
    same.driver.speechStarts()
    same.driver.heard("往前走五十公分")
    check(same.driver.bridge().let { LiveRobotBridge::class.java.getDeclaredField("fast").apply { isAccessible = true }.get(it) as RobotFastPath }.stoppedByUser) {
      "$case: the sentence that was being spoken when the stop was pressed does not lift it" }
    same.complete("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    check(same.link.started.isEmpty() && same.driver.result("w-1")!!.getString("error") == RobotProtocol.STOPPED_BY_USER) { "$case: the model's next motion is refused: ${same.driver.result("w-1")}" }
    // A sentence that begins after the stop is a new instruction.
    same.driver.speechStarts()
    same.driver.heard("好，继续往前走")
    same.picture()
    same.complete("w-2", RobotProtocol.EXECUTE_MOTION, WALK)
    check(same.link.started.size == 1 && same.driver.result("w-2")!!.getBoolean("ok")) { "$case: a sentence begun after the stop lifts it: ${same.driver.result("w-2")}" }
  }
  rig().let { quiet ->
    // Voice detection that fired on a noise and was never followed by words does not stand in the way of the next sentence.
    quiet.picture()
    quiet.driver.speechStarts(); quiet.driver.io().setSpeech(false)
    quiet.driver.live(LiveAudioCommand.RobotStop("gui"))
    quiet.driver.speechStarts()
    quiet.driver.heard("往前走")
    quiet.complete("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    check(quiet.link.started.size == 1) { "a sentence begun after the stop lifts it, also after a noise before the stop" }
  }
  println("PASS Gemini stops: a spoken or typed stop and the emergency stop act at once, before the model; the stop latch refuses robot commands until the user says something new, and words already being spoken when the stop was made are not new (CON608-R1-B1); the stop note rides the next robot answer")

  // --- Sight: MOZI moves only while the camera's picture reaches the provider ---
  rig().let { sight ->
    sight.picture()
    sight.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    sight.tick(2_500)
    check(sight.link.stops == 0) { "pictures are leaving: nothing stops" }
    sight.tick(3_500, pictures = false)
    check(sight.link.stops == 1) { "no picture left the phone for over 3 s while MOZI moves: it stops, once" }
    sight.runner.run(); sight.driver.drain()
    sight.driver.heard("继续")
    sight.driver.call("w-2", RobotProtocol.EXECUTE_MOTION, WALK)
    check(sight.driver.result("w-2")!!.let { it.getString("code") == "CAMERA_UNAVAILABLE" && it.getString("error") == "camera_stalled" }) { "and no new walk starts unseen: ${sight.driver.result("w-2")}" }
  }
  rig().let { congested ->
    congested.picture()
    congested.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    congested.driver.socket().queuedBytes = 30_000
    congested.tick(3_500)
    check(congested.link.stops == 1 && congested.driver.get("failure").let { (it as java.util.concurrent.atomic.AtomicReference<*>).get() } == null) {
      "pictures dropped by a congested connection are a lost picture for the robot, and no failure for the session" }
  }
  rig().let { switched ->
    switched.picture()
    switched.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    switched.driver.live(LiveAudioCommand.SetVideo("none")); switched.driver.drain()
    check(switched.link.stops == 1) { "switching the camera off stops a moving robot" }
  }
  rig().let { locked ->
    locked.picture()
    locked.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    KeyguardManager.locked = true
    locked.tick(200)
    (locked.driver.get("video") as LiveVideoShare).privacy(SystemClock.now + 200); locked.driver.drain()
    check(locked.link.stops >= 1 && locked.videos().last().let { it.masked && it.reason == "DEVICE_LOCKED" }) { "locking the phone stops the robot and withholds the camera" }
    locked.runner.run(); locked.driver.drain()
    locked.driver.call("w-2", RobotProtocol.EXECUTE_MOTION, WALK)
    check(locked.driver.result("w-2")!!.let { it.getString("code") == "CAMERA_UNAVAILABLE" && it.getString("error") == "device_locked" }) { "nothing walks while the phone is locked: ${locked.driver.result("w-2")}" }
    KeyguardManager.locked = false
    (locked.driver.get("video") as LiveVideoShare).privacy(SystemClock.now + 400); locked.driver.drain()
    check(locked.videos().last().let { it.source == "camera" && it.active }) { "the camera comes back by itself once the phone is unlocked" }
    locked.picture()
    locked.driver.call("w-3", RobotProtocol.EXECUTE_MOTION, WALK)
    check(locked.link.started.isEmpty() && locked.driver.result("w-3")!!.getString("error") == RobotProtocol.STOPPED_BY_USER) { "the lock's stop latches like the user's: unlocking alone moves nothing" }
  }
  println("PASS Gemini sight: a stalled camera, pictures dropped by congestion, the camera switched off and a locked phone each stop a moving robot; no walk starts unseen; the camera returns after the unlock")

  // --- The stall reminder and a cancelled call ---
  rig().let { quiet ->
    quiet.picture()
    quiet.complete("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    quiet.tick(RobotStallGuard.MOVE_SILENCE_MS - 1_000)
    check(quiet.driver.turns().isEmpty()) { "the model has time to take its next step" }
    // The model only talks about moving on. While it is audible a client turn would cut it off, so none is sent.
    quiet.driver.message(JSONObject().put("serverContent", JSONObject().put("outputTranscription", JSONObject().put("text", "我继续往前走"))).toString())
    quiet.tick(RobotStallGuard.MOVE_SILENCE_MS + 2_000)
    check(quiet.driver.turns().isEmpty()) { "no robot turn while a reply is audible" }
    quiet.driver.message("""{"serverContent":{"turnComplete":true}}"""); quiet.driver.io().outputs.clear()
    quiet.tick(RobotStallGuard.TALK_DELAY_MS + 500)
    check(quiet.driver.turns() == listOf(RobotProtocol.NUDGE_MOVE)) { "a reply that moved nothing gets one reminder as a complete client turn once nobody speaks: ${quiet.driver.turns()}" }
    check(quiet.driver.sent().last { it.has("clientContent") }.getJSONObject("clientContent").getJSONArray("turns").getJSONObject(0).getString("role") == "user") { "the turn is a user-role client turn" }
    quiet.driver.heard("算了")
    quiet.tick(20_000)
    check(quiet.driver.turns().size == 1) { "the user's next words end the reminders" }
  }
  rig().let { cancelled ->
    cancelled.picture()
    cancelled.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    cancelled.driver.message("""{"toolCallCancellation":{"ids":["w-1"]}}""")
    cancelled.runner.run(); cancelled.driver.drain()
    check(cancelled.driver.response("w-1") == null && cancelled.events.none { it is LiveAudioEvent.ToolCancelled }) { "a robot call the provider gave up on is not answered, and Live Talk never hears of it" }
    check(cancelled.link.started.isEmpty() || cancelled.link.stops >= 1) { "and it leaves no motion behind" }
  }
  println("PASS Gemini stall guard: a goal left standing is reminded with one complete client turn, only while nobody speaks, and not after the user's next words; a cancelled robot call is not answered and leaves no motion")

  // --- A retired connection (goAway), a pause and the end of the session all stop the robot first ---
  EngineConfig.credential = "test-fixture"
  try {
    rig().let { retired ->
      retired.picture()
      retired.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
      check(!(retired.driver.invoke("quietForReconnect") as Boolean)) { "a robot command under way is not a quiet moment to change connection" }
      val old = retired.driver.socket()
      val captures = retired.capture.captures.size
      retired.driver.message("""{"goAway":{"timeLeft":"0s"}}""")
      retired.driver.invoke("reconnect")
      check(retired.link.stops == 1 && retired.runner.beat != null) { "the robot is stopped before the retiring connection is let go" }
      check(retired.videos().last().let { it.masked && it.reason == "RECONNECTING" && it.source == "camera" }) { "the camera pauses and stays wanted: ${retired.videos().last()}" }
      retired.runner.run(); retired.driver.drain()
      check(old.messages.none { "\"w-1\"" in it && "toolResponse" in it } && retired.driver.socket() !== old) { "the cut-off call is not answered on either connection" }
      retired.picture()
      check(retired.driver.pictures().isEmpty()) { "no picture goes out before the new connection is ready" }
      retired.driver.message("""{"setupComplete":{}}""")
      check(retired.driver.seeds().last() == RobotProtocol.NOTE_LINK_DROPPED && retired.driver.turns().isEmpty()) { "the new connection opens with the note that the command was cut off, without a turn: ${retired.driver.seeds()}" }
      check(retired.capture.captures.size == captures + 1 && retired.videos().last().let { it.source == "camera" && it.active }) { "the camera resumes as a new capture" }
      retired.picture()
      check(retired.driver.pictures().size == 1) { "and its pictures go out again" }
      retired.driver.heard("继续往前走")
      retired.complete("w-2", RobotProtocol.EXECUTE_MOTION, WALK)
      check(retired.link.started.size == 1 && retired.driver.result("w-2")!!.getBoolean("ok")) { "the robot is driven again on the new connection" }
    }
    rig().let { idle ->
      idle.picture()
      idle.driver.invoke("reconnect"); idle.driver.message("""{"setupComplete":{}}""")
      check(idle.driver.seeds().none { it == RobotProtocol.NOTE_LINK_DROPPED }) { "a replacement that cut nothing off says nothing about the robot" }
    }
    rig().let { paused ->
      paused.picture()
      paused.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
      paused.driver.live(LiveAudioCommand.Mute(true))
      check(paused.link.stops == 1) { "a pause stops the robot at once, before the worker handles it" }
      paused.driver.drain()
      check(paused.capture.stops >= 1 && failure { paused.driver.live(LiveAudioCommand.SetVideo("camera")) } == "MIC_MUTED") { "and switches video off" }
    }
    rig().let { closed ->
      closed.picture()
      closed.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
      closed.driver.close()
      check(closed.link.stops >= 1 && closed.link.closed) { "closing the session leaves the robot stopped and the gateway link closed" }
      check(failure { closed.driver.live(LiveAudioCommand.RobotStop("gui")) } == "INPUT_CLOSED") { "a closed session takes no commands" }
    }
  } finally { EngineConfig.credential = null }
  println("PASS Gemini lifecycle: a goAway replacement stops the robot before the old connection is let go, pauses the camera, tells the model on the new connection and resumes; a pause and the end of the session stop the robot too")

  // --- Robot link state for Live Talk ---
  rig().let { state ->
    check(state.robots().single().state == "connecting") { "the robot link is reported from the moment the connection is ready: ${state.events}" }
    state.runner.beat!!.invoke(); state.driver.drain()
    check(state.link.heartbeats == 1 && state.robots().last().state == "ready") { "the first heartbeat's answer makes it ready: ${state.robots().last()}" }
    state.picture()
    state.driver.call("w-1", RobotProtocol.EXECUTE_MOTION, WALK)
    check(state.robots().last().let { it.state == "moving" && it.motion == RobotProtocol.EXECUTE_MOTION }) { "a running walk is reported moving: ${state.robots().last()}" }
  }
  println("PASS Gemini robot state: the link state reaches Live Talk as it does with MOSS-Live")
}
